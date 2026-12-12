package com.jandilog.profile.service;

import static org.assertj.core.api.Assertions.assertThat;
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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;

import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.domain.JudgmentStatus;
import com.jandilog.judgment.domain.JudgmentResult;
import com.jandilog.judgment.domain.SkipReason;
import com.jandilog.judgment.domain.WeeklyJudgment;
import com.jandilog.judgment.dto.GrassDay;
import com.jandilog.judgment.dto.GrassSnapshot;
import com.jandilog.judgment.repository.JudgmentSourceRepository;
import com.jandilog.judgment.service.GrassAutoRefreshService;
import com.jandilog.judgment.service.GrassCacheService;
import com.jandilog.judgment.service.GrassCacheState;
import com.jandilog.judgment.service.GrassFetchFailures;
import com.jandilog.judgment.service.GrassHistoryCacheService;
import com.jandilog.judgment.service.GrassViewFillService;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.profile.dto.ProfileGrassStatus;
import com.jandilog.profile.dto.ProfileJudgmentWeek;
import com.jandilog.profile.dto.ProfileView;
import com.jandilog.profile.dto.ProfileWarning;
import com.jandilog.profile.repository.ProfileActivityRepository;
import com.jandilog.team.query.TeamReadModel;
import com.jandilog.warning.domain.WarningRecalcResult;
import com.jandilog.warning.service.WarningRecalculationService;

// 프로필 잔디 상태 우선순위(IDENTITY_MISMATCH > NOT_LOADED > CONTRIBUTIONS_HIDDEN > OK), 판정 이력 사유, 연속 통과 수
class ProfileGrassStatusTest {

	private static final ZoneId KST = ZoneId.of("Asia/Seoul");
	// 2026-10-14 수요일. 이번 주 월요일 10-12, 2주 캐시 구간 10-05~10-14
	private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-14T03:00:00Z"), KST);
	private static final LocalDate TODAY = LocalDate.of(2026, 10, 14);
	private static final LocalDate MONDAY = LocalDate.of(2026, 10, 12);
	private static final long MEMBER_ID = 7L;
	private static final String LOGIN = "octocat";

	private GrassCacheService grass;
	private GrassHistoryCacheService history;
	private GrassFetchFailures failures;
	private JudgmentSourceRepository sources;
	private GrassViewFillService fill;
	private ProfileService service;

	@BeforeEach
	void setUp() {
		grass = mock(GrassCacheService.class);
		history = mock(GrassHistoryCacheService.class);
		failures = new GrassFetchFailures(CLOCK);
		sources = mock(JudgmentSourceRepository.class);
		fill = mock(GrassViewFillService.class);
		service = new ProfileService(mock(MemberRepository.class), mock(ProfileActivityRepository.class), grass,
				history, mock(WarningRecalculationService.class), mock(TeamReadModel.class), fill, failures,
				mock(GrassAutoRefreshService.class), sources, CLOCK);
		when(grass.findLatest(anyLong())).thenReturn(Optional.empty());
		when(history.find(anyLong())).thenReturn(Optional.empty());
		when(history.state(anyLong())).thenReturn(GrassCacheState.ABSENT);
		when(sources.countRecordPostsByDay(MEMBER_ID, MONDAY, MONDAY.plusDays(6))).thenReturn(Map.of());
	}

	private static ProfileView other() {
		return new ProfileView(MEMBER_ID, "옥토캣", LOGIN, null, false);
	}

	private static GrassSnapshot snapshot(LocalDate from, int count) {
		List<GrassDay> days = from.datesUntil(TODAY.plusDays(1)).map(d -> new GrassDay(d, count)).toList();
		return new GrassSnapshot(MEMBER_ID, from, TODAY, TODAY.atTime(6, 0), days);
	}

	private void recordThisWeek() {
		when(sources.countRecordPostsByDay(MEMBER_ID, MONDAY, MONDAY.plusDays(6))).thenReturn(Map.of(TODAY, 1));
	}

	@Test
	void 캐시가_있고_기여가_있으면_OK다() {
		when(grass.findLatest(MEMBER_ID)).thenReturn(Optional.of(snapshot(LocalDate.of(2026, 10, 5), 1)));
		recordThisWeek();

		assertThat(service.grassStatus(other())).isEqualTo(ProfileGrassStatus.OK);
	}

	@Test
	void 두_캐시가_모두_없으면_NOT_LOADED다() {
		assertThat(service.grassStatus(other())).isEqualTo(ProfileGrassStatus.NOT_LOADED);
	}

	@Test
	void 아이디_변경_실패가_남아_있으면_캐시가_있어도_IDENTITY_MISMATCH가_먼저다() {
		when(grass.findLatest(MEMBER_ID)).thenReturn(Optional.of(snapshot(LocalDate.of(2026, 10, 5), 0)));
		recordThisWeek();
		failures.recordFailure(MEMBER_ID, LOGIN, HoldReason.IDENTITY_MISMATCH);

		assertThat(service.grassStatus(other())).isEqualTo(ProfileGrassStatus.IDENTITY_MISMATCH);
	}

	@Test
	void API_오류나_예전_아이디의_실패는_아이디_변경이_아니다() {
		failures.recordFailure(MEMBER_ID, LOGIN, HoldReason.API_ERROR);
		assertThat(service.grassStatus(other())).isEqualTo(ProfileGrassStatus.NOT_LOADED);

		failures.recordFailure(MEMBER_ID, "old-login", HoldReason.IDENTITY_MISMATCH);
		assertThat(service.grassStatus(other())).isEqualTo(ProfileGrassStatus.NOT_LOADED);
	}

	@Test
	void 기여_합이_0이고_이번_주_기록글이_있으면_CONTRIBUTIONS_HIDDEN이다() {
		when(grass.findLatest(MEMBER_ID)).thenReturn(Optional.of(snapshot(LocalDate.of(2026, 10, 5), 0)));
		assertThat(service.grassStatus(other())).isEqualTo(ProfileGrassStatus.OK);

		recordThisWeek();
		assertThat(service.grassStatus(other())).isEqualTo(ProfileGrassStatus.CONTRIBUTIONS_HIDDEN);
	}

	@Test
	void 전체_이력만_있으면_지난_주_월요일부터의_기여로_판단한다() {
		// 10-04까지만 기여가 있고 10-05 이후는 0
		List<GrassDay> days = LocalDate.of(2026, 9, 1).datesUntil(TODAY.plusDays(1))
				.map(d -> new GrassDay(d, d.isBefore(LocalDate.of(2026, 10, 5)) ? 3 : 0)).toList();
		when(history.find(MEMBER_ID)).thenReturn(Optional.of(
				new GrassSnapshot(MEMBER_ID, LocalDate.of(2026, 9, 1), TODAY, TODAY.atTime(6, 0), days)));
		recordThisWeek();

		assertThat(service.grassStatus(other())).isEqualTo(ProfileGrassStatus.CONTRIBUTIONS_HIDDEN);
	}

	@Test
	void 기록글_수를_읽지_못하면_NOT_LOADED로_답하고_오류를_내지_않는다() {
		when(grass.findLatest(MEMBER_ID)).thenReturn(Optional.of(snapshot(LocalDate.of(2026, 10, 5), 0)));
		when(sources.countRecordPostsByDay(MEMBER_ID, MONDAY, MONDAY.plusDays(6)))
				.thenThrow(new RedisConnectionFailureException("시험"));

		assertThat(service.grassStatus(other())).isEqualTo(ProfileGrassStatus.NOT_LOADED);
	}

	@Test
	void 남의_프로필은_채우지_않고_본인_프로필은_전체_이력이_없을_때_채운다() {
		service.grassStatus(other());
		verify(fill, never()).fillOwn(anyLong());

		service.grassStatus(new ProfileView(MEMBER_ID, "옥토캣", LOGIN, null, true));
		verify(fill).fillOwn(MEMBER_ID);
	}

	// ----- 판정 이력 사유 · 연속 통과 수 -----

	@Test
	void 판정_이력_사유는_제외_주만_싣고_면제_주는_null이다() {
		LocalDateTime judgedAt = LocalDateTime.of(2026, 10, 12, 7, 0);
		LocalDate week = LocalDate.of(2026, 10, 5);

		assertThat(ProfileJudgmentWeek.from(WeeklyJudgment.of(MEMBER_ID, week,
				JudgmentResult.skipped(SkipReason.FIRST_WEEK, judgedAt))).skipReason()).isEqualTo(SkipReason.FIRST_WEEK);
		assertThat(ProfileJudgmentWeek.from(WeeklyJudgment.of(MEMBER_ID, week,
				JudgmentResult.skipped(SkipReason.PERSONAL_EXEMPTION, judgedAt))).skipReason()).isNull();
		assertThat(ProfileJudgmentWeek.from(WeeklyJudgment.of(MEMBER_ID, week,
				JudgmentResult.skipped(SkipReason.EXEMPTION_PERIOD, judgedAt))).skipReason()).isNull();
		assertThat(ProfileJudgmentWeek.from(WeeklyJudgment.of(MEMBER_ID, week,
				JudgmentResult.judged(true, 3, 1, List.of(), judgedAt))).skipReason()).isNull();
		assertThat(ProfileJudgmentWeek.from(WeeklyJudgment.of(MEMBER_ID, week,
				JudgmentResult.hold(HoldReason.API_ERROR))).skipReason()).isNull();
		assertThat(JudgmentStatus.EXCLUDED).isEqualTo(SkipReason.FIRST_WEEK.status());
	}

	@Test
	void 경고_카드의_연속_통과_수는_재계산_값이고_보류_중이면_null이다() {
		ProfileWarning calculated = ProfileWarning
				.of(new WarningRecalcResult.Calculated(1, 1, false, List.of(MONDAY), List.of(), List.of()));
		ProfileWarning onHold = ProfileWarning.of(new WarningRecalcResult.OnHold(List.of(MONDAY)));

		assertThat(calculated.streak()).isEqualTo(1);
		assertThat(onHold.onHold()).isTrue();
		assertThat(onHold.streak()).isNull();
	}

}
