package com.jandilog.profile.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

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
import com.jandilog.profile.dto.ProfileView;
import com.jandilog.profile.repository.ProfileActivityRepository;
import com.jandilog.team.query.TeamReadModel;
import com.jandilog.warning.service.WarningRecalculationService;

// 프로필 grassRefreshing (2026-12-22 사용자 결정): 응답 하나에서 한 번만 정하고 남의 프로필은 늘 false
class ProfileGrassRefreshingTest {

	private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-14T03:00:00Z"), ZoneId.of("Asia/Seoul"));
	private static final LocalDate TODAY = LocalDate.of(2026, 10, 14);
	private static final long MEMBER_ID = 7L;

	private GrassCacheService grass;
	private GrassHistoryCacheService history;
	private GrassAutoRefreshService autoRefresh;
	private ProfileService service;
	private Optional<GrassSnapshot> twoWeeks;

	@BeforeEach
	void setUp() {
		grass = mock(GrassCacheService.class);
		history = mock(GrassHistoryCacheService.class);
		autoRefresh = mock(GrassAutoRefreshService.class);
		service = new ProfileService(mock(MemberRepository.class), mock(ProfileActivityRepository.class), grass,
				history, mock(WarningRecalculationService.class), mock(TeamReadModel.class),
				mock(GrassViewFillService.class), new GrassFetchFailures(CLOCK), autoRefresh,
				mock(JudgmentSourceRepository.class), CLOCK);
		twoWeeks = Optional.of(snapshot(LocalDate.of(2026, 10, 5)));
		when(grass.findLatest(MEMBER_ID)).thenReturn(twoWeeks);
		GrassSnapshot all = snapshot(LocalDate.of(2026, 9, 1));
		when(history.lookup(MEMBER_ID)).thenReturn(new GrassHistoryCacheService.Lookup(GrassCacheState.PRESENT, all));
		when(history.find(MEMBER_ID)).thenReturn(Optional.of(all));
		when(history.state(MEMBER_ID)).thenReturn(GrassCacheState.PRESENT);
	}

	private static GrassSnapshot snapshot(LocalDate from) {
		List<GrassDay> days = from.datesUntil(TODAY.plusDays(1)).map(day -> new GrassDay(day, 1)).toList();
		return new GrassSnapshot(MEMBER_ID, from, TODAY, LocalDateTime.of(2026, 10, 14, 11, 30), days);
	}

	private static ProfileView view(boolean mine) {
		return new ProfileView(MEMBER_ID, "옥토캣", "octocat", null, mine);
	}

	@Test
	void 잔디를_옛_값으로_읽었으면_그_사이_갱신이_끝나도_갱신_중이다() {
		when(autoRefresh.offerOwn(MEMBER_ID, twoWeeks)).thenReturn(true, false);
		ProfileView mine = view(true);

		service.grass(mine);
		service.grassStatus(mine);

		assertThat(service.grassRefreshing(mine)).isTrue();
		verify(autoRefresh, times(1)).offerOwn(anyLong(), any());
		verify(autoRefresh, never()).offer(anyLong(), any(Optional.class));
	}

	@Test
	void 표시만_조회해도_갱신을_맡기고_다음_응답은_새로_정한다() {
		when(autoRefresh.offerOwn(MEMBER_ID, twoWeeks)).thenReturn(true, false);

		assertThat(service.grassRefreshing(view(true))).isTrue();
		assertThat(service.grassRefreshing(view(true))).isFalse();
	}

	@Test
	void 전체_이력은_갱신_여부를_정한_뒤에_읽는다() {
		service.grass(view(true));

		InOrder order = inOrder(grass, autoRefresh, history);
		order.verify(grass).findLatest(MEMBER_ID);
		order.verify(autoRefresh).offerOwn(MEMBER_ID, twoWeeks);
		order.verify(history).lookup(MEMBER_ID);
	}

	@Test
	void 남의_프로필은_늘_false이고_1시간_기준으로_맡긴다() {
		assertThat(service.grassRefreshing(view(false))).isFalse();
		verifyNoInteractions(autoRefresh, grass);

		service.grass(view(false));
		service.grassStatus(view(false));
		verify(autoRefresh, times(2)).offer(MEMBER_ID, twoWeeks);
		verify(autoRefresh, never()).offerOwn(anyLong(), any());
	}

}
