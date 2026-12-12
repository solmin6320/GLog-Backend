package com.jandilog.judgment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.member.service.GrassHistoryFillRequestedEvent;

// 로그인 때 프로필 잔디 전체 이력 채우기: 캐시가 없을 때만 GitHub를 부르고, 같은 회원은 도는 동안 다시 맡기지 않는다
class GrassHistoryLoginFillListenerTest {

	private static final GrassHistoryFillRequestedEvent EVENT = new GrassHistoryFillRequestedEvent(1L, 100L, "octo");

	private final GrassHistoryCacheService historyCacheService = mock(GrassHistoryCacheService.class);
	private final GrassHistoryLoginFillListener listener = new GrassHistoryLoginFillListener(historyCacheService);

	@AfterEach
	void tearDown() {
		listener.stop();
	}

	@Test
	@DisplayName("전체 이력 캐시가 없으면 로그인한 아이디로 채운다")
	void fillsWhenAbsent() {
		when(historyCacheService.state(1L)).thenReturn(GrassCacheState.ABSENT);

		listener.onLogin(EVENT);

		verify(historyCacheService, timeout(5000)).refresh(1L, 100L, "octo");
	}

	@Test
	@DisplayName("캐시가 있거나 Redis를 읽지 못하면 GitHub를 부르지 않는다")
	void skipsWhenPresentOrUnreadable() {
		when(historyCacheService.state(1L)).thenReturn(GrassCacheState.PRESENT);
		when(historyCacheService.state(2L)).thenReturn(GrassCacheState.UNREADABLE);

		listener.onLogin(EVENT);
		listener.onLogin(new GrassHistoryFillRequestedEvent(2L, 200L, "other"));

		verify(historyCacheService, timeout(5000)).state(2L);
		verify(historyCacheService, after(200).never()).refresh(anyLong(), any(), any());
	}

	@Test
	@DisplayName("같은 회원이 도는 동안 들어온 로그인은 건너뛰고, 실패해도 다음 로그인은 다시 맡는다")
	void skipsWhileRunningAndRecoversAfterFailure() throws Exception {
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
		verify(historyCacheService, timeout(5000).times(1)).refresh(1L, 100L, "octo");

		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		boolean accepted = false;
		while (!accepted && System.nanoTime() < deadline) {
			accepted = listener.submit(EVENT);
			if (!accepted) {
				Thread.onSpinWait();
			}
		}
		assertThat(accepted).isTrue();
		verify(historyCacheService, timeout(5000).times(2)).refresh(1L, 100L, "octo");
	}

}
