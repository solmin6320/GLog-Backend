package com.jandilog.testsupport.judgment;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import org.springframework.test.util.ReflectionTestUtils;

import com.jandilog.judgment.service.GrassAutoRefreshService;
import com.jandilog.judgment.service.GrassRequestRefreshService;

// GraphQL 응답 뒤 다른 스레드에서 도는 잔디 확인과 자동 갱신이 끝나기를 기다린다.
// 끝나기 전에 시계나 캐시를 바꾸면 밀린 확인이 GitHub를 한 번 더 부른다
public final class GrassRefreshAwait {

	private static final Duration LIMIT = Duration.ofSeconds(10);

	private GrassRefreshAwait() {
	}

	public static void awaitIdle(GrassRequestRefreshService requestRefresh, GrassAutoRefreshService autoRefresh,
			long memberId) {
		awaitChecks(requestRefresh);
		// 확인이 맡긴 갱신은 확인이 끝날 때 이미 대기 중으로 표시돼 있다
		long deadline = System.nanoTime() + LIMIT.toNanos();
		while (autoRefresh.isPending(memberId) && System.nanoTime() < deadline) {
			pause();
		}
		assertThat(autoRefresh.isPending(memberId)).as("잔디 자동 갱신이 끝나지 않았어요").isFalse();
	}

	// 확인은 응답 전에 대기열에 들어가고 스레드 하나가 순서대로 처리한다. 빈 작업이 끝나면 앞선 확인도 끝났다
	private static void awaitChecks(GrassRequestRefreshService requestRefresh) {
		ExecutorService checks = (ExecutorService) ReflectionTestUtils.getField(requestRefresh, "executor");
		try {
			checks.submit(() -> { }).get(LIMIT.toSeconds(), TimeUnit.SECONDS);
		}
		catch (Exception e) {
			throw new AssertionError("요청 때 잔디 확인이 끝나지 않았어요", e);
		}
	}

	private static void pause() {
		try {
			Thread.sleep(10);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new AssertionError("기다리는 중에 중단됐어요", e);
		}
	}

}
