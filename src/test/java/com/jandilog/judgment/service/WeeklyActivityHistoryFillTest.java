package com.jandilog.judgment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.jandilog.judgment.domain.DayResult;
import com.jandilog.judgment.domain.JudgmentDay;
import com.jandilog.judgment.domain.JudgmentResult;
import com.jandilog.judgment.domain.WeeklyJudgment;
import com.jandilog.judgment.dto.ActivityBanner;
import com.jandilog.judgment.dto.ActivityDayResponse;
import com.jandilog.judgment.dto.GrassDay;
import com.jandilog.judgment.dto.GrassSnapshot;
import com.jandilog.judgment.dto.WeeklyActivityResponse;
import com.jandilog.judgment.repository.JudgmentDayRepository;
import com.jandilog.judgment.repository.JudgmentSourceRepository;
import com.jandilog.judgment.repository.WeeklyJudgmentRepository;
import com.jandilog.member.domain.Member;
import com.jandilog.member.repository.MemberRepository;

// 주간 활동: 2주 캐시가 덮지 못하는 판정 전 지난 주를 전체 이력 캐시로 채운다 (2026-12-14 사용자 결정).
// 이번 주와 판정 값이 저장된 주는 그대로다
class WeeklyActivityHistoryFillTest {

	private static final ZoneId KST = ZoneId.of("Asia/Seoul");
	// 2026-10-14 수요일 12:00 KST
	private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-14T03:00:00Z"), KST);
	private static final LocalDate TODAY = LocalDate.of(2026, 10, 14);
	private static final LocalDate THIS_WEEK = LocalDate.of(2026, 10, 12);
	private static final LocalDate LAST_WEEK = LocalDate.of(2026, 10, 5);
	private static final LocalDate TWO_WEEKS_AGO = LocalDate.of(2026, 9, 28);
	private static final LocalDateTime MORNING = LocalDateTime.of(2026, 10, 14, 6, 0);
	private static final LocalDateTime NOON = LocalDateTime.of(2026, 10, 14, 11, 0);
	private static final long MEMBER_ID = 7L;

	private WeeklyJudgmentRepository judgmentRepository;
	private JudgmentDayRepository dayRepository;
	private JudgmentSourceRepository sourceRepository;
	private GrassCacheService grassCacheService;
	private GrassHistoryCacheService historyCacheService;
	private WeeklyActivityService service;

	@BeforeEach
	void setUp() {
		MemberRepository memberRepository = mock(MemberRepository.class);
		judgmentRepository = mock(WeeklyJudgmentRepository.class);
		dayRepository = mock(JudgmentDayRepository.class);
		sourceRepository = mock(JudgmentSourceRepository.class);
		grassCacheService = mock(GrassCacheService.class);
		historyCacheService = mock(GrassHistoryCacheService.class);
		service = new WeeklyActivityService(memberRepository, judgmentRepository, dayRepository, sourceRepository,
				grassCacheService, historyCacheService, mock(GrassAutoRefreshService.class), CLOCK);

		Member member = Member.createActive(1000L, "octocat", "옥토캣", LocalDateTime.of(2026, 1, 1, 0, 0));
		ReflectionTestUtils.setField(member, "id", MEMBER_ID);
		when(memberRepository.findById(MEMBER_ID)).thenReturn(Optional.of(member));
		when(sourceRepository.countRecordPostsByDay(anyLong(), any(),
				any())).thenReturn(Map.of());
	}

	// from~to를 채우고 counts에 없는 날은 0
	private static GrassSnapshot snapshot(LocalDate from, LocalDate to, Map<LocalDate, Integer> counts,
			LocalDateTime fetchedAt) {
		List<GrassDay> days = from.datesUntil(to.plusDays(1))
				.map(date -> new GrassDay(date, counts.getOrDefault(date, 0))).toList();
		return new GrassSnapshot(MEMBER_ID, from, to, fetchedAt, days);
	}

	private void recent(GrassSnapshot snapshot) {
		when(grassCacheService.findLatest(MEMBER_ID)).thenReturn(Optional.of(snapshot));
	}

	private void history(GrassSnapshot snapshot) {
		when(historyCacheService.find(MEMBER_ID)).thenReturn(Optional.of(snapshot));
	}

	private static List<Boolean> hasGrass(WeeklyActivityResponse response) {
		return response.days().stream().map(ActivityDayResponse::hasGrass).toList();
	}

	@Test
	void 두_주_전_미판정_주는_전체_이력_캐시로_채우고_갱신_시각은_더_최근_캐시다() {
		recent(snapshot(LAST_WEEK, TODAY, Map.of(), NOON));
		history(snapshot(LocalDate.of(2026, 1, 1), TODAY,
				Map.of(TWO_WEEKS_AGO, 2, TWO_WEEKS_AGO.plusDays(2), 1, TWO_WEEKS_AGO.plusDays(4), 5), MORNING));

		WeeklyActivityResponse response = service.weeklyActivity(MEMBER_ID, TWO_WEEKS_AGO.toString());

		assertThat(response.grassAvailable()).isTrue();
		assertThat(hasGrass(response)).containsExactly(true, false, true, false, true, false, false);
		assertThat(response.days().get(4).grassCount()).isEqualTo(5);
		assertThat(response.verifiedDays()).isEqualTo(3);
		assertThat(response.grassFetchedAt()).isEqualTo("2026-10-14T11:00:00");
		assertThat(response.banner()).isNull();
	}

	@Test
	void 최근_2주_캐시가_없으면_지난_주도_전체_이력_캐시로_채운다() {
		when(grassCacheService.findLatest(MEMBER_ID)).thenReturn(Optional.empty());
		history(snapshot(LocalDate.of(2026, 1, 1), TODAY, Map.of(LAST_WEEK.plusDays(1), 3), MORNING));

		WeeklyActivityResponse response = service.weeklyActivity(MEMBER_ID, LAST_WEEK.toString());

		assertThat(response.grassAvailable()).isTrue();
		assertThat(response.days().get(1).grassCount()).isEqualTo(3);
		assertThat(response.days().get(0).grassCount()).isZero();
		assertThat(response.verifiedDays()).isEqualTo(1);
		assertThat(response.grassFetchedAt()).isEqualTo("2026-10-14T06:00:00");
	}

	@Test
	void 최근_2주_캐시가_덮는_지난_주는_전체_이력을_읽지_않는다() {
		recent(snapshot(LAST_WEEK, TODAY, Map.of(LAST_WEEK, 1), NOON));

		WeeklyActivityResponse response = service.weeklyActivity(MEMBER_ID, LAST_WEEK.toString());

		assertThat(response.days().get(0).hasGrass()).isTrue();
		verify(historyCacheService, never()).find(anyLong());
	}

	@Test
	void 전체_이력이_그_주_7일을_다_덮지_못하면_알_수_없음이다() {
		recent(snapshot(LAST_WEEK, TODAY, Map.of(), NOON));
		// 가입일이 그 주 수요일이라 월·화가 없다
		history(snapshot(TWO_WEEKS_AGO.plusDays(2), TODAY, Map.of(TWO_WEEKS_AGO.plusDays(2), 1), MORNING));

		WeeklyActivityResponse response = service.weeklyActivity(MEMBER_ID, TWO_WEEKS_AGO.toString());

		assertThat(response.grassAvailable()).isFalse();
		assertThat(response.verifiedDays()).isNull();
		assertThat(response.grassFetchedAt()).isNull();
		assertThat(hasGrass(response)).containsOnlyNulls();
	}

	@Test
	void 두_캐시가_모두_없으면_알_수_없음이다() {
		WeeklyActivityResponse response = service.weeklyActivity(MEMBER_ID, TWO_WEEKS_AGO.toString());

		assertThat(response.grassAvailable()).isFalse();
		assertThat(hasGrass(response)).containsOnlyNulls();
	}

	@Test
	void 이번_주는_전체_이력으로_채우지_않는다() {
		when(grassCacheService.findLatest(MEMBER_ID)).thenReturn(Optional.empty());
		history(snapshot(LocalDate.of(2026, 1, 1), TODAY, Map.of(THIS_WEEK, 1), MORNING));

		WeeklyActivityResponse response = service.weeklyActivity(MEMBER_ID, null);

		assertThat(response.grassAvailable()).isFalse();
		assertThat(response.banner()).isEqualTo(ActivityBanner.GRASS_NOT_LOADED);
		verify(historyCacheService, never()).find(anyLong());
	}

	@Test
	void 판정_값이_저장된_주는_전체_이력이_있어도_저장된_값을_보여준다() {
		List<DayResult> stored = IntStream.range(0, 7)
				.mapToObj(i -> new DayResult(TWO_WEEKS_AGO.plusDays(i), i == 0, false)).toList();
		WeeklyJudgment pass = WeeklyJudgment.of(MEMBER_ID, TWO_WEEKS_AGO,
				JudgmentResult.judged(true, 3, 1, stored, LocalDateTime.of(2026, 10, 5, 7, 0)));
		ReflectionTestUtils.setField(pass, "id", 10L);
		when(judgmentRepository.findByMemberIdAndWeekStart(MEMBER_ID, TWO_WEEKS_AGO)).thenReturn(Optional.of(pass));
		when(dayRepository.findByJudgmentIdOrderByDay(10L))
				.thenReturn(stored.stream().map(day -> JudgmentDay.of(10L, day)).toList());
		history(snapshot(LocalDate.of(2026, 1, 1), TODAY, Map.of(TWO_WEEKS_AGO.plusDays(1), 9), MORNING));

		WeeklyActivityResponse response = service.weeklyActivity(MEMBER_ID, TWO_WEEKS_AGO.toString());

		assertThat(hasGrass(response)).containsExactly(true, false, false, false, false, false, false);
		assertThat(response.verifiedDays()).isEqualTo(3);
		assertThat(response.grassFetchedAt()).isNull();
		verify(historyCacheService, never()).find(anyLong());
		verify(grassCacheService, never()).findLatest(anyLong());
	}

}
