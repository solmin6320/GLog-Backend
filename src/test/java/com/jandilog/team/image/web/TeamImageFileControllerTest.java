package com.jandilog.team.image.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.team.image.service.TeamImageService;
import com.jandilog.team.image.service.TeamImageService.TeamImageFile;

// 이미지 읽기 자리 16개: 응답을 다 쓸 때까지 쥐고, 어떻게 끝나도 돌려준다 (보안 점검 H-1)
class TeamImageFileControllerTest {

	private static final String TOKEN = "good";
	private static final TeamImageFile FILE = new TeamImageFile("image/png", new byte[] {1, 2, 3});

	private final TeamImageService service = mock(TeamImageService.class);
	private final TeamImageFileController controller = new TeamImageFileController(service);

	@BeforeEach
	void stub() {
		when(service.findKey(anyString())).thenReturn(Optional.empty());
		when(service.findKey(TOKEN)).thenReturn(Optional.of("key"));
		when(service.read(TOKEN, "key")).thenReturn(Optional.of(FILE));
	}

	private int status(String token) {
		MockHttpServletResponse response = new MockHttpServletResponse();
		controller.image(token, response);
		return response.getStatus();
	}

	@Test
	void 열여섯_개가_응답을_쓰는_동안_다음은_저장소를_읽지_않고_바로_503이며_끝나면_다시_열린다() throws Exception {
		CountDownLatch writing = new CountDownLatch(TeamImageFileController.MAX_CONCURRENT);
		CountDownLatch finish = new CountDownLatch(1);
		try (ExecutorService pool = Executors.newFixedThreadPool(TeamImageFileController.MAX_CONCURRENT)) {
			List<Future<?>> slow = new ArrayList<>();
			for (int i = 0; i < TeamImageFileController.MAX_CONCURRENT; i++) {
				slow.add(pool.submit(() -> controller.image(TOKEN, new MockHttpServletResponse() {
					// 받는 쪽이 느려 마지막 바이트를 내보내지 못하는 상태
					@Override
					public void flushBuffer() {
						writing.countDown();
						try {
							finish.await(10, TimeUnit.SECONDS);
						}
						catch (InterruptedException e) {
							Thread.currentThread().interrupt();
						}
					}
				})));
			}
			try {
				assertThat(writing.await(10, TimeUnit.SECONDS)).isTrue();

				assertThat(status(TOKEN)).isEqualTo(503);
				verify(service, times(TeamImageFileController.MAX_CONCURRENT)).read(TOKEN, "key");
				// 틀린 토큰은 자리와 상관없이 404다
				assertThat(status("bad")).isEqualTo(404);
				verify(service, never()).read("bad", "key");
			}
			finally {
				finish.countDown();
			}
			for (Future<?> future : slow) {
				future.get(10, TimeUnit.SECONDS);
			}
		}
		assertThat(status(TOKEN)).isEqualTo(200);
	}

	@Test
	void 연결이_끊기거나_저장소가_실패하거나_파일이_사라져도_자리를_돌려준다() {
		int more = TeamImageFileController.MAX_CONCURRENT * 2;
		for (int i = 0; i < more; i++) {
			controller.image(TOKEN, new MockHttpServletResponse() {
				@Override
				public void flushBuffer() {
					sneaky(new IOException("Broken pipe"));
				}
			});
		}
		when(service.read(TOKEN, "key")).thenThrow(new ApiException(ErrorCode.TEAM_IMAGE_UNAVAILABLE));
		for (int i = 0; i < more; i++) {
			assertThat(status(TOKEN)).isEqualTo(503);
		}
		verify(service, times(more * 2)).read(TOKEN, "key");
		doThrow(new IllegalStateException("뜻밖의 오류")).when(service).read(TOKEN, "key");
		for (int i = 0; i < more; i++) {
			assertThatThrownBy(() -> status(TOKEN)).isInstanceOf(IllegalStateException.class);
		}
		doReturn(Optional.empty()).when(service).read(TOKEN, "key");
		for (int i = 0; i < more; i++) {
			assertThat(status(TOKEN)).isEqualTo(404);
		}
	}

	// MockHttpServletResponse.flushBuffer는 IOException을 선언하지 않는다
	@SuppressWarnings("unchecked")
	private static <E extends Throwable> void sneaky(Throwable e) throws E {
		throw (E) e;
	}

}
