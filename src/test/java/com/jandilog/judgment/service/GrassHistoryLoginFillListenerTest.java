package com.jandilog.judgment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.jandilog.common.github.GitHubCallCounter;
import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.dto.GrassDay;
import com.jandilog.judgment.dto.GrassSnapshot;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.member.service.GrassHistoryFillRequestedEvent;
import com.jandilog.testsupport.auth.MutableClock;

// 로그인 때 프로필 잔디 전체 이력 채우기: 캐시가 없을 때만 GitHub를 부르고, 같은 회원은 도는 동안 다시 맡기지 않는다.
// 서버 시간당 GitHub 예산을 함께 쓰고 실패한 회원은 10분 동안 다시 부르지 않는다 (보안 2 A-04)
class GrassHistoryLoginFillListenerTest {

	private static final ZoneId KST = ZoneId.of("Asia/Seoul");
	// 2026-10-14 수요일 12:00 KST
	private static final LocalDateTime NOW = LocalDateTime.of(2026, 10, 14, 12, 0);
	private static final GrassHistoryFillRequestedEvent EVENT = new GrassHistoryFillRequestedEvent(1L, 100L, "octo");

	private final MutableClock clock = new MutableClock();
	private final GrassHistoryCacheService historyCacheService = mock(GrassHistoryCacheService.class);
	private GrassAutoRefreshService budget;
	private GrassHistoryLoginFillListener listener;

	@BeforeEach
	void setUp() {
		clock.fixAt(NOW.atZone(KST).toInstant());
		useHourlyLimit(1500);
	}

	private void useHourlyLimit(int hourlyLimit) {
		tearDown();
		budget = new GrassAutoRefreshService(mock(MemberRepository.class), mock(GrassCacheService.class),
				historyCacheService, new GrassFetchFailures(clock), new GrassMondayFreeze(clock, "0 0 7 * * MON"),
				new GitHubCallCounter(clock), clock, hourlyLimit, GrassAutoRefreshService.newExecutor());
		listener = new GrassHistoryLoginFillListener(historyCacheService, budget, clock);
	}

	@AfterEach
	void tearDown() {
		if (listener != null) {
			listener.stop();
		}
		if (budget != null) {
			budget.stop();
		}
	}

	private static GrassSnapshot historyFrom(LocalDate joined) {
		LocalDate today = NOW.toLocalDate();
		List<GrassDay> days = new ArrayList<>();
		for (LocalDate day = joined; !day.isAfter(today); day = day.plusDays(1)) {
			days.add(new GrassDay(day, 1));
		}
		return new GrassSnapshot(1L, joined, today, NOW, days);
	}

	// 앞서 맡긴 작업이 끝날 때까지(같은 회원을 다시 맡을 수 있을 때까지) 기다린다
	private void submitWhenIdle(GrassHistoryFillRequestedEvent event) {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		boolean accepted = false;
		while (!accepted && System.nanoTime() < deadline) {
			accepted = listener.submit(event);
			if (!accepted) {
				Thread.onSpinWait();
			}
		}
		assertThat(accepted).isTrue();
	}

	@Test
	@DisplayName("전체 이력 캐시가 없으면 로그인한 아이디로 채운다")
	void fillsWhenAbsent() {
		when(historyCacheService.state(1L)).thenReturn(GrassCacheState.ABSENT);
		when(historyCacheService.refresh(1L, 100L, "octo")).thenReturn(historyFrom(LocalDate.of(2024, 3, 1)));

		listener.onLogin(EVENT);

		verify(historyCacheService, timeout(5000)).refresh(1L, 100L, "octo");
	}

	@Test
	@DisplayName("캐시가 있거나 Redis를 읽지 못하면 GitHub를 부르지 않고 예산도 쓰지 않는다")
	void skipsWhenPresentOrUnreadable() {
		useHourlyLimit(1);
		when(historyCacheService.state(1L)).thenReturn(GrassCacheState.PRESENT);
		when(historyCacheService.state(2L)).thenReturn(GrassCacheState.UNREADABLE);

		listener.onLogin(EVENT);
		listener.onLogin(new GrassHistoryFillRequestedEvent(2L, 200L, "other"));

		verify(historyCacheService, timeout(5000)).state(2L);
		verify(historyCacheService, after(200).never()).refresh(anyLong(), any(), any());
		assertThat(budget.reserveCall()).isTrue();
	}

	@Test
	@DisplayName("시간당 예산이 바닥이면 GitHub를 부르지 않고 건너뛴다")
	void skipsWhenBudgetExhausted() {
		useHourlyLimit(1);
		assertThat(budget.reserveCall()).isTrue();
		when(historyCacheService.state(1L)).thenReturn(GrassCacheState.ABSENT);

		listener.onLogin(EVENT);

		verify(historyCacheService, timeout(5000)).state(1L);
		verify(historyCacheService, after(200).never()).refresh(anyLong(), any(), any());
	}

	@Test
	@DisplayName("성공하면 가입일 조회 1번과 가입 연도부터 올해까지 연도마다 1번을 예산에서 센다")
	void chargesYearCallsAfterSuccess() {
		// 2020~2026년 7번 + 가입일 1번 = 8번. 상한 9면 하나만 남는다
		useHourlyLimit(9);
		when(historyCacheService.state(1L)).thenReturn(GrassCacheState.ABSENT, GrassCacheState.PRESENT);
		when(historyCacheService.refresh(1L, 100L, "octo")).thenReturn(historyFrom(LocalDate.of(2020, 3, 1)));

		listener.onLogin(EVENT);
		verify(historyCacheService, timeout(5000)).refresh(1L, 100L, "octo");
		submitWhenIdle(EVENT);
		verify(historyCacheService, timeout(5000).times(2)).state(1L);

		assertThat(budget.reserveCall()).isTrue();
		assertThat(budget.reserveCall()).isFalse();
	}

	@Test
	@DisplayName("연도 호출 수는 가입 연도부터 마지막 연도까지다")
	void yearCalls() {
		assertThat(GrassHistoryLoginFillListener.yearCalls(LocalDate.of(2026, 1, 5), LocalDate.of(2026, 10, 14)))
				.isEqualTo(1);
		assertThat(GrassHistoryLoginFillListener.yearCalls(LocalDate.of(2008, 4, 1), LocalDate.of(2026, 10, 14)))
				.isEqualTo(19);
	}

	@Test
	@DisplayName("같은 회원이 도는 동안 들어온 로그인은 건너뛰고, 실패하면 10분 동안 다시 부르지 않는다")
	void skipsWhileRunningAndCoolsDownAfterFailure() throws Exception {
		CountDownLatch running = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		when(historyCacheService.state(1L)).thenReturn(GrassCacheState.ABSENT);
		when(historyCacheService.refresh(1L, 100L, "octo")).thenAnswer(invocation -> {
			running.countDown();
			release.await(10, TimeUnit.SECONDS);
			throw new GrassFetchException(HoldReason.API_ERROR, "테스트 실패");
		});

		assertThat(listener.submit(EVENT)).isTrue();
		assertThat(running.await(10, TimeUnit.SECONDS)).isTrue();
		assertThat(listener.submit(EVENT)).isFalse();
		release.countDown();
		// 첫 작업이 실패를 기록하고 끝날 때까지 기다린다. 바로 다시 맡은 로그인은 GitHub를 부르지 않는다
		submitWhenIdle(EVENT);
		verify(historyCacheService, after(300).times(1)).refresh(1L, 100L, "octo");

		// 9분 59초 뒤 로그인은 맡지만 GitHub를 부르지 않는다
		clock.fixAt(NOW.atZone(KST).toInstant().plus(Duration.ofMinutes(10)).minusSeconds(1));
		submitWhenIdle(EVENT);
		verify(historyCacheService, after(300).times(1)).refresh(1L, 100L, "octo");

		// 10분이 지나면 다시 부른다
		clock.fixAt(NOW.atZone(KST).toInstant().plus(Duration.ofMinutes(10)));
		submitWhenIdle(EVENT);
		verify(historyCacheService, timeout(5000).times(2)).refresh(1L, 100L, "octo");
	}

}
