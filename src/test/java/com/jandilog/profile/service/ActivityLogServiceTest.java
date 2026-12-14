package com.jandilog.profile.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.judgment.dto.GrassDay;
import com.jandilog.judgment.dto.GrassSnapshot;
import com.jandilog.judgment.repository.JudgmentSourceRepository;
import com.jandilog.judgment.service.GrassAutoRefreshService;
import com.jandilog.judgment.service.GrassCacheService;
import com.jandilog.judgment.service.GrassCacheState;
import com.jandilog.judgment.service.GrassHistoryCacheService;
import com.jandilog.judgment.service.GrassViewFillService;
import com.jandilog.member.domain.Member;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.profile.dto.ActivityLog;
import com.jandilog.profile.dto.ActivityLogDay;
import com.jandilog.profile.dto.ActivityPeriod;
import com.jandilog.profile.dto.ProfileGrassStatus;
import com.jandilog.profile.repository.ProfileActivityRepository;
import com.jandilog.testsupport.auth.MutableClock;

// 활동 내역 그래프 (기능명세서 8장): 주·달 경계(KST), 오늘 뒤·캐시 밖 null, 두 캐시 병합, 남의 조회는 캐시만
class ActivityLogServiceTest {

	private static final ZoneId KST = ZoneId.of("Asia/Seoul");
	private static final long ME = 7L;
	private static final long OTHER = 8L;

	private final MutableClock clock = new MutableClock();
	private MemberRepository memberRepository;
	private JudgmentSourceRepository sourceRepository;
	private ProfileActivityRepository activityRepository;
	private GrassCacheService grassCacheService;
	private GrassHistoryCacheService historyCacheService;
	private GrassViewFillService fillService;
	private GrassAutoRefreshService autoRefreshService;
	private ProfileService profileService;
	private ActivityLogService service;

	@BeforeEach
	void setUp() {
		memberRepository = mock(MemberRepository.class);
		sourceRepository = mock(JudgmentSourceRepository.class);
		activityRepository = mock(ProfileActivityRepository.class);
		grassCacheService = mock(GrassCacheService.class);
		historyCacheService = mock(GrassHistoryCacheService.class);
		fillService = mock(GrassViewFillService.class);
		autoRefreshService = mock(GrassAutoRefreshService.class);
		profileService = mock(ProfileService.class);
		service = new ActivityLogService(memberRepository, sourceRepository, activityRepository, grassCacheService,
				historyCacheService, fillService, autoRefreshService, profileService, clock);

		member(ME, "me");
		member(OTHER, "other");
		when(historyCacheService.lookup(anyLong())).thenReturn(new GrassHistoryCacheService.Lookup(
				GrassCacheState.ABSENT, null));
		when(profileService.grassState(anyLong(), any(), any(), any()))
				.thenReturn(new ProfileService.GrassState(ProfileGrassStatus.OK, false));
		at(LocalDateTime.of(2026, 12, 16, 12, 0));
	}

	private void member(long id, String login) {
		Member member = Member.createActive(1000L + id, login, login, LocalDateTime.of(2026, 1, 1, 0, 0));
		ReflectionTestUtils.setField(member, "id", id);
		when(memberRepository.findById(id)).thenReturn(Optional.of(member));
	}

	private void at(LocalDateTime kst) {
		clock.fixAt(kst.atZone(KST).toInstant());
	}

	private static GrassSnapshot snapshot(long memberId, LocalDate from, LocalDate to, int count,
			LocalDateTime fetchedAt) {
		List<GrassDay> days = from.datesUntil(to.plusDays(1)).map(date -> new GrassDay(date, count)).toList();
		return new GrassSnapshot(memberId, from, to, fetchedAt, days);
	}

	private static List<String> dates(ActivityLog log) {
		return log.days().stream().map(ActivityLogDay::date).toList();
	}

	private static List<Integer> contributions(ActivityLog log) {
		return log.days().stream().map(ActivityLogDay::contributionCount).toList();
	}

	// ----- 기간 경계 (KST) -----

	@Test
	void 일요일_자정_직전은_그_주이고_직후는_다음_주다() {
		at(LocalDateTime.of(2026, 12, 20, 23, 59, 59));
		ActivityLog before = service.mine(ME, ActivityPeriod.THIS_WEEK);
		assertThat(before.from()).isEqualTo("2026-12-14");
		assertThat(before.to()).isEqualTo("2026-12-20");
		assertThat(before.today()).isEqualTo("2026-12-20");
		assertThat(dates(before)).hasSize(7).startsWith("2026-12-14").endsWith("2026-12-20");

		at(LocalDateTime.of(2026, 12, 21, 0, 0));
		ActivityLog after = service.mine(ME, ActivityPeriod.THIS_WEEK);
		assertThat(after.from()).isEqualTo("2026-12-21");
		assertThat(after.to()).isEqualTo("2026-12-27");
		assertThat(after.today()).isEqualTo("2026-12-21");
	}

	@Test
	void UTC로는_전날이어도_KST_날짜로_정한다() {
		// 2026-12-31T15:00Z = 2027-01-01 00:00 KST
		clock.fixAt(Instant.parse("2026-12-31T15:00:00Z"));
		ActivityLog month = service.mine(ME, ActivityPeriod.THIS_MONTH);
		assertThat(month.from()).isEqualTo("2027-01-01");
		assertThat(month.to()).isEqualTo("2027-01-31");

		clock.fixAt(Instant.parse("2026-12-31T14:59:59Z"));
		ActivityLog december = service.mine(ME, ActivityPeriod.THIS_MONTH);
		assertThat(december.from()).isEqualTo("2026-12-01");
		assertThat(december.to()).isEqualTo("2026-12-31");
		assertThat(december.days()).hasSize(31);
	}

	@Test
	void 달은_1일부터_말일까지이고_윤년_2월은_29일이다() {
		at(LocalDateTime.of(2028, 2, 10, 9, 0));
		ActivityLog leap = service.mine(ME, ActivityPeriod.THIS_MONTH);
		assertThat(leap.from()).isEqualTo("2028-02-01");
		assertThat(leap.to()).isEqualTo("2028-02-29");
		assertThat(leap.days()).hasSize(29);

		at(LocalDateTime.of(2027, 2, 28, 23, 59));
		assertThat(service.mine(ME, ActivityPeriod.THIS_MONTH).days()).hasSize(28);

		at(LocalDateTime.of(2026, 4, 30, 10, 0));
		ActivityLog april = service.mine(ME, ActivityPeriod.THIS_MONTH);
		assertThat(april.to()).isEqualTo("2026-04-30");
		assertThat(april.days()).hasSize(30);
	}

	@Test
	void 주가_달을_넘으면_두_달에_걸친다() {
		// 2026-12-31 목요일. 이번 주는 12-28~01-03
		at(LocalDateTime.of(2026, 12, 31, 10, 0));
		ActivityLog week = service.mine(ME, ActivityPeriod.THIS_WEEK);
		assertThat(week.from()).isEqualTo("2026-12-28");
		assertThat(week.to()).isEqualTo("2027-01-03");
		verify(sourceRepository).countRecordPostsByDay(ME, LocalDate.of(2026, 12, 28), LocalDate.of(2027, 1, 3));
		verify(activityRepository).countCommentsByDay(ME, LocalDate.of(2026, 12, 28), LocalDate.of(2027, 1, 3));
	}

	// ----- 하루 값 -----

	@Test
	void 기여는_두_캐시를_합치고_오늘_뒤와_캐시_밖은_null이다() {
		// 오늘 12-16(수). 2주 캐시 12-07~12-16(12시, 2), 전체 이력 12-03~12-15(6시, 5)
		when(grassCacheService.findLatest(ME)).thenReturn(Optional.of(
				snapshot(ME, LocalDate.of(2026, 12, 7), LocalDate.of(2026, 12, 16), 2,
						LocalDateTime.of(2026, 12, 16, 12, 0))));
		when(historyCacheService.lookup(ME)).thenReturn(new GrassHistoryCacheService.Lookup(GrassCacheState.PRESENT,
				snapshot(ME, LocalDate.of(2026, 12, 3), LocalDate.of(2026, 12, 15), 5,
						LocalDateTime.of(2026, 12, 16, 6, 0))));

		ActivityLog log = service.mine(ME, ActivityPeriod.THIS_MONTH);

		List<Integer> counts = contributions(log);
		assertThat(counts.subList(0, 2)).containsOnlyNulls();
		assertThat(counts.subList(2, 6)).containsOnly(5);
		assertThat(counts.subList(6, 16)).containsOnly(2);
		assertThat(counts.subList(16, 31)).containsOnlyNulls();
		assertThat(log.grassFetchedAt()).isEqualTo("2026-12-16T12:00:00");
		verify(fillService, never()).fillOwn(anyLong());
	}

	@Test
	void 기록글과_댓글은_날짜별로_넣고_없는_날은_0이다() {
		when(sourceRepository.countRecordPostsByDay(ME, LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 20)))
				.thenReturn(Map.of(LocalDate.of(2026, 12, 14), 2));
		when(activityRepository.countCommentsByDay(ME, LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 20)))
				.thenReturn(Map.of(LocalDate.of(2026, 12, 16), 3));

		ActivityLog log = service.mine(ME, ActivityPeriod.THIS_WEEK);

		assertThat(log.days()).extracting(ActivityLogDay::recordCount).containsExactly(2, 0, 0, 0, 0, 0, 0);
		assertThat(log.days()).extracting(ActivityLogDay::commentCount).containsExactly(0, 0, 3, 0, 0, 0, 0);
		assertThat(contributions(log)).containsOnlyNulls();
		assertThat(log.grassFetchedAt()).isNull();
	}

	@Test
	void 잔디_상태는_프로필_규칙을_그대로_쓴다() {
		when(profileService.grassState(anyLong(), any(), any(), any()))
				.thenReturn(new ProfileService.GrassState(ProfileGrassStatus.IDENTITY_MISMATCH, true));

		ActivityLog log = service.of(ME, Long.toString(OTHER), ActivityPeriod.THIS_WEEK);

		assertThat(log.grassStatus()).isEqualTo(ProfileGrassStatus.IDENTITY_MISMATCH);
		assertThat(log.contributionsHidden()).isTrue();
		verify(profileService).grassState(OTHER, "other", Optional.empty(), Optional.empty());
	}

	// ----- 본인 · 남 -----

	@Test
	void 본인은_전체_이력이_없을_때_한_번_채우고_자동_갱신을_맡긴다() {
		service.mine(ME, ActivityPeriod.THIS_WEEK);

		verify(fillService).fillOwn(ME);
		verify(autoRefreshService).offer(ME, Optional.empty());
	}

	@Test
	void 본인이라도_전체_이력을_읽지_못하면_채우지_않는다() {
		when(historyCacheService.lookup(ME))
				.thenReturn(new GrassHistoryCacheService.Lookup(GrassCacheState.UNREADABLE, null));

		service.mine(ME, ActivityPeriod.THIS_WEEK);

		verify(fillService, never()).fillOwn(anyLong());
	}

	@Test
	void 남의_조회는_캐시만_읽고_채움과_자동_갱신을_부르지_않는다() {
		when(historyCacheService.find(OTHER)).thenReturn(Optional.of(
				snapshot(OTHER, LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 16), 4,
						LocalDateTime.of(2026, 12, 16, 6, 0))));

		ActivityLog log = service.of(ME, Long.toString(OTHER), ActivityPeriod.THIS_WEEK);

		assertThat(contributions(log)).containsExactly(4, 4, 4, null, null, null, null);
		verifyNoInteractions(fillService, autoRefreshService);
		verify(historyCacheService, never()).lookup(anyLong());
	}

	@Test
	void 자기_id로_조회하면_본인_조회와_같다() {
		service.of(ME, Long.toString(ME), ActivityPeriod.THIS_WEEK);

		verify(fillService).fillOwn(ME);
	}

	@Test
	void 없는_회원과_잘못된_id는_프로필처럼_NOT_FOUND다() {
		for (String id : new String[] {"999", "abc", "0"}) {
			assertThatThrownBy(() -> service.of(ME, id, ActivityPeriod.THIS_WEEK)).isInstanceOf(ApiException.class)
					.extracting(e -> ((ApiException) e).getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND);
		}
		verifyNoInteractions(fillService, autoRefreshService);
	}

}
