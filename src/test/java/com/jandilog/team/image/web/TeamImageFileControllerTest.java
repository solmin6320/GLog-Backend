package com.jandilog.team.image.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.team.image.service.TeamImageService;
import com.jandilog.team.image.service.TeamImageService.TeamImageFile;

// 이미지 읽기 자리: 16개가 응답을 다 쓸 때까지 쥐고, 기다리는 것까지 64개, 어떻게 끝나도 돌려준다 (보안 점검 H-1)
class TeamImageFileControllerTest {

	private static final String TOKEN = "a".repeat(32);
	private static final String KEY = "key";
	private static final TeamImageFile FILE = new TeamImageFile("image/png", new byte[] {1, 2, 3});

	private final TeamImageService service = mock(TeamImageService.class);
	private final TeamImageFileController controller = new TeamImageFileController(service);

	@BeforeEach
	void stub() {
		when(service.findKey(anyString())).thenReturn(Optional.empty());
		when(service.findKey(TOKEN)).thenReturn(Optional.of(KEY));
		when(service.read(TOKEN, KEY)).thenReturn(Optional.of(FILE));
	}

	private int status(String token) {
		MockHttpServletResponse response = new MockHttpServletResponse();
		controller.image(token, response);
		return response.getStatus();
	}

	// 마지막 바이트를 내보내기 전에 할 일을 끼워 넣은 응답
	private static MockHttpServletResponse slowResponse(Runnable beforeFlush) {
		return new MockHttpServletResponse() {
			@Override
			public void flushBuffer() {
				beforeFlush.run();
			}
		};
	}

	private static void await(CountDownLatch latch) {
		try {
			assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
		}
		catch (InterruptedException e) {
			throw new IllegalStateException(e);
		}
	}

	private Future<Integer> submit(ExecutorService pool, MockHttpServletResponse response) {
		return pool.submit(() -> {
			controller.image(TOKEN, response);
			return response.getStatus();
		});
	}

	@Test
	void 마흔_개를_한꺼번에_불러도_모두_200이고_동시에_쓰는_수는_16을_넘지_않는다() throws Exception {
		AtomicInteger writing = new AtomicInteger();
		AtomicInteger most = new AtomicInteger();
		try (ExecutorService pool = Executors.newFixedThreadPool(40)) {
			List<Future<Integer>> results = new ArrayList<>();
			for (int i = 0; i < 40; i++) {
				results.add(submit(pool, slowResponse(() -> {
					most.accumulateAndGet(writing.incrementAndGet(), Math::max);
					LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(100));
					writing.decrementAndGet();
				})));
			}
			for (Future<Integer> result : results) {
				assertThat(result.get(10, TimeUnit.SECONDS)).isEqualTo(200);
			}
		}
		assertThat(most.get()).isEqualTo(TeamImageFileController.MAX_CONCURRENT);
	}

	@Test
	void 예순네_개를_넘으면_바로_503이고_2초를_기다린_요청도_503이며_자리가_모두_돌아온다() throws Exception {
		int writers = TeamImageFileController.MAX_CONCURRENT;
		int all = TeamImageFileController.MAX_ADMITTED;
		// 두 번째에도 똑같이 64개가 들어가야 첫 번째 자리가 모두 돌아온 것이다
		for (int round = 1; round <= 2; round++) {
			CountDownLatch writing = new CountDownLatch(writers);
			CountDownLatch finish = new CountDownLatch(1);
			try (ExecutorService pool = Executors.newFixedThreadPool(all)) {
				List<Future<Integer>> writes = new ArrayList<>();
				List<Future<Integer>> waits = new ArrayList<>();
				try {
					for (int i = 0; i < writers; i++) {
						writes.add(submit(pool, slowResponse(() -> {
							writing.countDown();
							await(finish);
						})));
					}
					await(writing);
					long waitStart = System.nanoTime();
					for (int i = writers; i < all; i++) {
						waits.add(submit(pool, new MockHttpServletResponse()));
					}
					// 자리를 센 다음 주소를 찾으므로, 64번 찾았으면 64개가 모두 들어와 있다
					verify(service, timeout(1500).times(all * round)).findKey(TOKEN);

					long start = System.nanoTime();
					assertThat(status(TOKEN)).isEqualTo(503);
					assertThat(millisSince(start)).isLessThan(500);
					verify(service, times(all * round)).findKey(TOKEN);
					// 형식이 틀린 토큰은 자리와 상관없이 404다
					assertThat(status("bad")).isEqualTo(404);
					verify(service, never()).findKey("bad");

					for (Future<Integer> wait : waits) {
						assertThat(wait.get(10, TimeUnit.SECONDS)).isEqualTo(503);
					}
					assertThat(millisSince(waitStart)).isBetween(1900L, 4000L);
					verify(service, times(writers * round)).read(TOKEN, KEY);
				}
				finally {
					finish.countDown();
				}
				for (Future<Integer> write : writes) {
					assertThat(write.get(10, TimeUnit.SECONDS)).isEqualTo(200);
				}
			}
		}
	}

	@Test
	void 기다리다_인터럽트되면_503이고_인터럽트_표시와_자리를_남긴다() {
		for (int i = 0; i < TeamImageFileController.MAX_ADMITTED + 1; i++) {
			Thread.currentThread().interrupt();
			assertThat(status(TOKEN)).isEqualTo(503);
			assertThat(Thread.interrupted()).isTrue();
		}
		verify(service, never()).read(TOKEN, KEY);
		assertThat(status(TOKEN)).isEqualTo(200);
	}

	@Test
	void 없는_토큰은_404이고_자리를_돌려준다() {
		for (int i = 0; i < TeamImageFileController.MAX_ADMITTED + 1; i++) {
			assertThat(status("b".repeat(32))).isEqualTo(404);
		}
		assertThat(status(TOKEN)).isEqualTo(200);
	}

	private static long millisSince(long start) {
		return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
	}

	@Test
	void 연결이_끊기거나_저장소가_실패하거나_파일이_사라져도_자리를_돌려준다() {
		int more = TeamImageFileController.MAX_ADMITTED + 1;
		for (int i = 0; i < more; i++) {
			controller.image(TOKEN, slowResponse(() -> sneaky(new IOException("Broken pipe"))));
		}
		when(service.read(TOKEN, KEY)).thenThrow(new ApiException(ErrorCode.TEAM_IMAGE_UNAVAILABLE));
		for (int i = 0; i < more; i++) {
			assertThat(status(TOKEN)).isEqualTo(503);
		}
		verify(service, times(more * 2)).read(TOKEN, KEY);
		doThrow(new IllegalStateException("뜻밖의 오류")).when(service).read(TOKEN, KEY);
		for (int i = 0; i < more; i++) {
			assertThatThrownBy(() -> status(TOKEN)).isInstanceOf(IllegalStateException.class);
		}
		doReturn(Optional.empty()).when(service).read(TOKEN, KEY);
		for (int i = 0; i < more; i++) {
			assertThat(status(TOKEN)).isEqualTo(404);
		}
	}

	// Runnable은 IOException을 선언하지 않는다
	@SuppressWarnings("unchecked")
	private static <E extends Throwable> void sneaky(Throwable e) throws E {
		throw (E) e;
	}

}
