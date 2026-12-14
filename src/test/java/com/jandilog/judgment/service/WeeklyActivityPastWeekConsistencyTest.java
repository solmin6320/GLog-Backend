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
import java.util.Set;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.jandilog.judgment.domain.DayResult;
import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.domain.JudgmentDay;
import com.jandilog.judgment.domain.JudgmentResult;
import com.jandilog.judgment.domain.JudgmentStatus;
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
				grassCacheService, mock(GrassHistoryCacheService.class), mock(GrassAutoRefreshService.class),
				Clock.fixed(kstNow.atZone(KST).toInstant(), KST));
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

	// from~to 캐시. grassDays만 기여 2, 나머지는 0
	private void cacheWithGrass(LocalDate from, LocalDate to, Set<LocalDate> grassDays) {
		List<GrassDay> days = from.datesUntil(to.plusDays(1)).map(d -> new GrassDay(d, grassDays.contains(d) ? 2 : 0))
				.toList();
		when(grassCacheService.findLatest(MEMBER_ID))
				.thenReturn(Optional.of(new GrassSnapshot(MEMBER_ID, from, to, to.atTime(6, 0), days)));
	}

	private static List<DayResult> storedDays() {
		return IntStream.range(0, 7)
				.mapToObj(i -> new DayResult(LAST_WEEK.plusDays(i), i == 0 || i == 2 || i == 4, i == 1)).toList();
	}

	private void stored(WeeklyJudgment judgment, List<DayResult> days) {
		ReflectionTestUtils.setField(judgment, "id", JUDGMENT_ID);
		when(judgmentRepository.findByMemberIdAndWeekStart(MEMBER_ID, LAST_WEEK)).thenReturn(Optional.of(judgment));
		when(dayRepository.findByJudgmentIdOrderByDay(JUDGMENT_ID))
				.thenReturn(days.stream().map(d -> JudgmentDay.of(JUDGMENT_ID, d)).toList());
	}

	@Test
	void 잔디와_기록글이_같은_날이면_하루로_센다() {
		WeeklyActivityService service = serviceAt(LocalDateTime.of(2026, 10, 14, 12, 0));
		// 월·화 잔디, 화요일 기록글: 화요일은 잔디와 기록글이 겹친다
		cacheWithGrass(LAST_WEEK, LocalDate.of(2026, 10, 14), Set.of(LAST_WEEK, LAST_WEEK.plusDays(1)));

		WeeklyActivityResponse response = service.weeklyActivity(MEMBER_ID, LAST_WEEK.toString());

		ActivityDayResponse tuesday = response.days().get(1);
		assertThat(tuesday.hasGrass()).isTrue();
		assertThat(tuesday.hasRecord()).isTrue();
		assertThat(response.recordCount()).isEqualTo(1);
		assertConsistent(response, 2);
	}

	@Test
	void 잔디_기록글_빈_날이_섞인_주도_날짜별_값과_같다() {
		WeeklyActivityService service = serviceAt(LocalDateTime.of(2026, 10, 14, 12, 0));
		// 월 잔디, 화 기록글, 수 잔디+기록글, 목·토·일 빈 날, 금 잔디
		when(sourceRepository.countRecordPostsByDay(MEMBER_ID, LAST_WEEK, LAST_WEEK.plusDays(6)))
				.thenReturn(Map.of(LAST_WEEK.plusDays(1), 1, LAST_WEEK.plusDays(2), 2));
		cacheUntil(LAST_WEEK, LocalDate.of(2026, 10, 14));

		WeeklyActivityResponse response = service.weeklyActivity(MEMBER_ID, LAST_WEEK.toString());

		assertThat(response.days()).extracting(ActivityDayResponse::hasGrass)
				.containsExactly(true, false, true, false, true, false, false);
		assertThat(response.days()).extracting(ActivityDayResponse::hasRecord)
				.containsExactly(false, true, true, false, false, false, false);
		assertThat(response.recordCount()).isEqualTo(3);
		assertConsistent(response, 4);
	}

	@Test
	void 통과에서_미달로_정정된_주는_저장값을_보여주고_날짜별_값과_같다() {
		WeeklyActivityService service = serviceAt(LocalDateTime.of(2026, 10, 14, 12, 0));
		WeeklyJudgment judgment = WeeklyJudgment.of(MEMBER_ID, LAST_WEEK,
				JudgmentResult.judged(true, 4, 1, storedDays(), JUDGED_AT));
		judgment.correctTo(JudgmentStatus.FAIL, null);
		stored(judgment, storedDays());

		WeeklyActivityResponse response = service.weeklyActivity(MEMBER_ID, LAST_WEEK.toString());

		assertThat(response.judgment().status()).isEqualTo(JudgmentStatus.FAIL);
		assertThat(response.judgment().corrected()).isTrue();
		assertConsistent(response, 4);
	}

	@Test
	void 미달에서_면제로_정정된_주는_캐시로_새로_세고_날짜별_값과_같다() {
		WeeklyActivityService service = serviceAt(LocalDateTime.of(2026, 10, 14, 12, 0));
		// 저장된 일자별 값은 남아 있지만 화면은 캐시로 다시 센다. 캐시는 월요일 잔디만 있다
		cacheWithGrass(LAST_WEEK, LocalDate.of(2026, 10, 14), Set.of(LAST_WEEK));
		WeeklyJudgment judgment = WeeklyJudgment.of(MEMBER_ID, LAST_WEEK,
				JudgmentResult.judged(false, 4, 1, storedDays(), JUDGED_AT));
		judgment.correctTo(JudgmentStatus.EXEMPT, SkipReason.PERSONAL_EXEMPTION);
		stored(judgment, storedDays());

		WeeklyActivityResponse response = service.weeklyActivity(MEMBER_ID, LAST_WEEK.toString());

		assertThat(response.judgment().status()).isEqualTo(JudgmentStatus.EXEMPT);
		assertThat(response.judgment().corrected()).isTrue();
		assertConsistent(response, 2);
	}

	@Test
	void 면제에서_통과로_정정된_주는_저장값이_없어_캐시로_세고_날짜별_값과_같다() {
		WeeklyActivityService service = serviceAt(LocalDateTime.of(2026, 10, 14, 12, 0));
		cacheUntil(LAST_WEEK, LocalDate.of(2026, 10, 14));
		WeeklyJudgment judgment = WeeklyJudgment.of(MEMBER_ID, LAST_WEEK,
				JudgmentResult.skipped(SkipReason.EXEMPTION_PERIOD, JUDGED_AT));
		judgment.correctTo(JudgmentStatus.PASS, null);
		stored(judgment, List.of());

		WeeklyActivityResponse response = service.weeklyActivity(MEMBER_ID, LAST_WEEK.toString());

		assertThat(response.judgment().status()).isEqualTo(JudgmentStatus.PASS);
		assertConsistent(response, 4);
	}

	@Test
	void 캐시가_덮지_않는_2주_전_미판정_주는_인증일과_잔디를_모두_모름으로_낸다() {
		LocalDate twoWeeksAgo = LAST_WEEK.minusWeeks(1);
		WeeklyActivityService service = serviceAt(LocalDateTime.of(2026, 10, 14, 12, 0));
		when(sourceRepository.countRecordPostsByDay(MEMBER_ID, twoWeeksAgo, twoWeeksAgo.plusDays(6)))
				.thenReturn(Map.of(twoWeeksAgo.plusDays(3), 1));
		// 캐시는 지난 주 월요일부터라 2주 전 주를 덮지 않는다
		cacheUntil(LAST_WEEK, LocalDate.of(2026, 10, 14));

		WeeklyActivityResponse response = service.weeklyActivity(MEMBER_ID, twoWeeksAgo.toString());

		assertThat(response.judgment()).isNull();
		assertThat(response.grassAvailable()).isFalse();
		// 잔디를 모르면 날짜별 잔디도 인증일도 null. 기록글만으로 센 부분 값을 내지 않는다
		assertThat(response.days()).extracting(ActivityDayResponse::hasGrass).containsOnlyNulls();
		assertThat(response.verifiedDays()).isNull();
		assertThat(response.days()).extracting(ActivityDayResponse::hasRecord)
				.containsExactly(false, false, false, true, false, false, false);
		assertThat(response.recordCount()).isEqualTo(1);
	}

}
