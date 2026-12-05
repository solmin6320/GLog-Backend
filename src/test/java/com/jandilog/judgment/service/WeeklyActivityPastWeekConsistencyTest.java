package com.jandilog.judgment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.jandilog.judgment.domain.DayResult;
import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.domain.JudgmentDay;
import com.jandilog.judgment.domain.JudgmentResult;
import com.jandilog.judgment.domain.SkipReason;
import com.jandilog.judgment.domain.WeeklyJudgment;
import com.jandilog.judgment.dto.ActivityDayResponse;
import com.jandilog.judgment.dto.GrassDay;
import com.jandilog.judgment.dto.GrassSnapshot;
import com.jandilog.judgment.dto.WeeklyActivityResponse;
import com.jandilog.judgment.repository.JudgmentDayRepository;
import com.jandilog.judgment.repository.JudgmentSourceRepository;
import com.jandilog.judgment.repository.WeeklyJudgmentRepository;
import com.jandilog.member.domain.Member;
import com.jandilog.member.repository.MemberRepository;

// 프론트 QA B3 재현 시도: 지난 주 응답의 인증일(verifiedDays)이 같은 응답의 날짜별 값(hasGrass || hasRecord)과 늘 같은지.
// 판정 전 지난 주, 월요일 판정 전 새벽(어제 캐시), 제외·면제·보류 주, 통과·미달 저장값을 모두 본다
class WeeklyActivityPastWeekConsistencyTest {

	private static final ZoneId KST = ZoneId.of("Asia/Seoul");
	private static final LocalDate LAST_WEEK = LocalDate.of(2026, 10, 5);
	private static final long MEMBER_ID = 7L;
	private static final long JUDGMENT_ID = 10L;
	private static final LocalDateTime JUDGED_AT = LocalDateTime.of(2026, 10, 12, 7, 0);

	private final MemberRepository memberRepository = mock(MemberRepository.class);
	private final WeeklyJudgmentRepository judgmentRepository = mock(WeeklyJudgmentRepository.class);
	private final JudgmentDayRepository dayRepository = mock(JudgmentDayRepository.class);
	private final JudgmentSourceRepository sourceRepository = mock(JudgmentSourceRepository.class);
	private final GrassCacheService grassCacheService = mock(GrassCacheService.class);

	private WeeklyActivityService serviceAt(LocalDateTime kstNow) {
		Member member = Member.createActive(1000L, "octocat", "옥토캣", LocalDateTime.of(2026, 1, 1, 0, 0));
		ReflectionTestUtils.setField(member, "id", MEMBER_ID);
		when(memberRepository.findById(MEMBER_ID)).thenReturn(Optional.of(member));
		// 지난 주 월·수·금 잔디, 화요일 기록글 1개
		when(sourceRepository.countRecordPostsByDay(MEMBER_ID, LAST_WEEK, LAST_WEEK.plusDays(6)))
				.thenReturn(Map.of(LAST_WEEK.plusDays(1), 1));
		return new WeeklyActivityService(memberRepository, judgmentRepository, dayRepository, sourceRepository,
				grassCacheService, Clock.fixed(kstNow.atZone(KST).toInstant(), KST));
	}

	// 지난 주 월요일 전 주부터 to까지. 지난 주 월·수·금만 기여 2
	private void cacheUntil(LocalDate from, LocalDate to) {
		List<GrassDay> days = from.datesUntil(to.plusDays(1))
				.map(d -> new GrassDay(d, d.equals(LAST_WEEK) || d.equals(LAST_WEEK.plusDays(2))
						|| d.equals(LAST_WEEK.plusDays(4)) ? 2 : 0))
				.toList();
		when(grassCacheService.findLatest(MEMBER_ID))
				.thenReturn(Optional.of(new GrassSnapshot(MEMBER_ID, from, to, to.atTime(6, 0), days)));
	}

	private void judged(JudgmentResult result) {
		WeeklyJudgment judgment = WeeklyJudgment.of(MEMBER_ID, LAST_WEEK, result);
		ReflectionTestUtils.setField(judgment, "id", JUDGMENT_ID);
		when(judgmentRepository.findByMemberIdAndWeekStart(MEMBER_ID, LAST_WEEK)).thenReturn(Optional.of(judgment));
	}

	private static long countedFromDays(WeeklyActivityResponse response) {
		return response.days().stream()
				.filter(d -> Boolean.TRUE.equals(d.hasGrass()) || d.hasRecord())
				.count();
	}

	private static void assertConsistent(WeeklyActivityResponse response, int expected) {
		assertThat(response.days()).extracting(ActivityDayResponse::hasGrass).doesNotContainNull();
		assertThat(response.verifiedDays()).isEqualTo(expected);
		assertThat((long) response.verifiedDays()).isEqualTo(countedFromDays(response));
	}

	@Test
	void 판정_전_지난_주의_인증일은_날짜별_값과_같다() {
		WeeklyActivityService service = serviceAt(LocalDateTime.of(2026, 10, 14, 12, 0));
		cacheUntil(LAST_WEEK, LocalDate.of(2026, 10, 14));

		WeeklyActivityResponse response = service.weeklyActivity(MEMBER_ID, LAST_WEEK.toString());

		assertThat(response.judgment()).isNull();
		assertConsistent(response, 4);
	}

	@Test
	void 월요일_판정_전_새벽에_어제_캐시로_본_지난_주도_날짜별_값과_같다() {
		// 10-12(월) 05:00 KST: 오늘 캐시 전이라 어제(10-11) 캐시를 쓴다. 어제 캐시의 시작은 09-28
		WeeklyActivityService service = serviceAt(LocalDateTime.of(2026, 10, 12, 5, 0));
		cacheUntil(LocalDate.of(2026, 9, 28), LocalDate.of(2026, 10, 11));

		WeeklyActivityResponse response = service.weeklyActivity(MEMBER_ID, LAST_WEEK.toString());

		assertThat(response.judgment()).isNull();
		assertConsistent(response, 4);
	}

	@Test
	void 제외_면제_보류_주도_날짜별_값과_같다() {
		List<JudgmentResult> results = List.of(JudgmentResult.skipped(SkipReason.FIRST_WEEK, JUDGED_AT),
				JudgmentResult.skipped(SkipReason.NO_TEAM, JUDGED_AT),
				JudgmentResult.skipped(SkipReason.EXEMPTION_PERIOD, JUDGED_AT),
				JudgmentResult.skipped(SkipReason.PERSONAL_EXEMPTION, JUDGED_AT),
				JudgmentResult.hold(HoldReason.API_ERROR), JudgmentResult.hold(HoldReason.IDENTITY_MISMATCH));
		for (JudgmentResult result : results) {
			WeeklyActivityService service = serviceAt(LocalDateTime.of(2026, 10, 14, 12, 0));
			cacheUntil(LAST_WEEK, LocalDate.of(2026, 10, 14));
			judged(result);

			WeeklyActivityResponse response = service.weeklyActivity(MEMBER_ID, LAST_WEEK.toString());

			assertThat(response.judgment().status()).isEqualTo(result.status());
			assertConsistent(response, 4);
		}
	}

	@Test
	void 통과_미달_주의_저장값도_날짜별_값과_같다() {
		List<DayResult> days = IntStream.range(0, 7)
				.mapToObj(i -> new DayResult(LAST_WEEK.plusDays(i), i == 0 || i == 2 || i == 4, i == 1)).toList();
		for (boolean pass : new boolean[] {true, false}) {
			WeeklyActivityService service = serviceAt(LocalDateTime.of(2026, 10, 14, 12, 0));
			judged(JudgmentResult.judged(pass, 4, 1, days, JUDGED_AT));
			when(dayRepository.findByJudgmentIdOrderByDay(JUDGMENT_ID))
					.thenReturn(days.stream().map(d -> JudgmentDay.of(JUDGMENT_ID, d)).toList());

			WeeklyActivityResponse response = service.weeklyActivity(MEMBER_ID, LAST_WEEK.toString());

			assertConsistent(response, 4);
		}
	}

}
