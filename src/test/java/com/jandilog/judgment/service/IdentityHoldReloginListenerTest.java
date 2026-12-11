package com.jandilog.judgment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.jandilog.member.service.MemberLoggedInEvent;

// 재로그인 재판정을 맡기는 리스너: 같은 회원은 도는 동안 다시 맡기지 않고, 끝나면 다시 받는다 (Q-S06)
class IdentityHoldReloginListenerTest {

	private final IdentityHoldRejudgeService rejudgeService = mock(IdentityHoldRejudgeService.class);
	private final IdentityHoldReloginListener listener = new IdentityHoldReloginListener(rejudgeService);

	@AfterEach
	void tearDown() {
		listener.stop();
	}

	@Test
	@DisplayName("같은 회원의 재판정이 도는 동안 동시에 들어온 로그인은 건너뛴다")
	void skipsConcurrentLoginsOfSameMember() throws Exception {
		CountDownLatch running = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		when(rejudgeService.rejudge(1L)).thenAnswer(invocation -> {
			running.countDown();
			release.await(10, TimeUnit.SECONDS);
			return new IdentityHoldRejudgeService.Result(1, 1, false);
		});

		assertThat(listener.submit(1L)).isTrue();
		assertThat(running.await(10, TimeUnit.SECONDS)).isTrue();
		ExecutorService pool = Executors.newFixedThreadPool(8);
		List<Future<Boolean>> results = new ArrayList<>();
		try {
			for (int i = 0; i < 8; i++) {
				Callable<Boolean> login = () -> listener.submit(1L);
				results.add(pool.submit(login));
			}
			for (Future<Boolean> result : results) {
				assertThat(result.get(10, TimeUnit.SECONDS)).isFalse();
			}
		}
		finally {
			release.countDown();
			pool.shutdown();
		}

		verify(rejudgeService, timeout(5000).times(1)).rejudge(1L);
	}

	@Test
	@DisplayName("앞 재판정이 끝나면 다음 로그인은 다시 맡기고, 다른 회원은 따로 맡긴다")
	void acceptsAgainAfterFinishAndOtherMembers() {
		when(rejudgeService.rejudge(1L)).thenReturn(new IdentityHoldRejudgeService.Result(0, 0, false));
		when(rejudgeService.rejudge(2L)).thenReturn(new IdentityHoldRejudgeService.Result(0, 0, false));

		listener.onLogin(new MemberLoggedInEvent(1L));
		verify(rejudgeService, timeout(5000).times(1)).rejudge(1L);
		awaitAccepted(1L);
		listener.onLogin(new MemberLoggedInEvent(2L));

		verify(rejudgeService, timeout(5000).times(2)).rejudge(1L);
		verify(rejudgeService, timeout(5000).times(1)).rejudge(2L);
	}

	@Test
	@DisplayName("재판정이 예외로 끝나도 다음 로그인은 다시 맡긴다")
	void acceptsAgainAfterFailure() {
		when(rejudgeService.rejudge(3L)).thenThrow(new IllegalStateException("시험용 실패"));

		assertThat(listener.submit(3L)).isTrue();
		verify(rejudgeService, timeout(5000).times(1)).rejudge(3L);
		awaitAccepted(3L);

		verify(rejudgeService, timeout(5000).times(2)).rejudge(3L);
	}

	@Test
	@DisplayName("종료된 뒤에는 맡기지 않는다")
	void rejectsAfterStop() {
		listener.stop();

		assertThat(listener.submit(4L)).isFalse();
		verify(rejudgeService, times(0)).rejudge(4L);
	}

	// 앞 실행이 끝나 다시 맡겨질 때까지 시도한다
	private void awaitAccepted(long memberId) {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (!listener.submit(memberId)) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("앞 재판정이 끝나지 않았어요");
			}
			Thread.onSpinWait();
		}
	}

}
