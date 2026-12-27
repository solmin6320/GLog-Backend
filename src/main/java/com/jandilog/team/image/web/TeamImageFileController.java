package com.jandilog.team.image.web;

import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import com.jandilog.common.exception.ApiException;
import com.jandilog.team.image.service.TeamImageService;
import com.jandilog.team.image.service.TeamImageService.TeamImageFile;
import com.jandilog.team.image.service.TeamImageTokens;

// 팀 이미지 읽기. 로그인 없이 열고(SecurityConfig) 주소의 무작위 값만 확인한다 (기능명세서 2장 '팀 이미지').
// 저장소 읽기부터 응답을 다 쓸 때까지 자리 하나를 쥔다. 값을 돌려주면 쓰기가 자리 밖에서 일어나 여기서 직접 쓴다 (보안 점검 H-1).
// 404 · 503에는 캐시 헤더를 붙이지 않는다(Spring Security가 no-store를 넣는다)
@RestController
public class TeamImageFileController {

	// 동시에 읽고 쓰는 수
	static final int MAX_CONCURRENT = 16;
	// 처리 중과 기다리는 중을 합한 수. 앱 요청 스레드 200개 중 이 경로가 쓸 수 있는 몫이다
	static final int MAX_ADMITTED = 64;
	// 한 화면이 이미지를 한꺼번에 부르면 16개를 넘으므로 잠깐 기다린다
	static final int MAX_WAIT_SECONDS = 2;
	private static final String CACHE_CONTROL = "public, max-age=86400, immutable";

	private final TeamImageService imageService;
	private final Semaphore admitted = new Semaphore(MAX_ADMITTED);
	// 온 순서대로 자리를 준다
	private final Semaphore slots = new Semaphore(MAX_CONCURRENT, true);

	public TeamImageFileController(TeamImageService imageService) {
		this.imageService = imageService;
	}

	@GetMapping("/team-images/{token}")
	public void image(@PathVariable String token, HttpServletResponse response) {
		if (!TeamImageTokens.isValid(token)) {
			response.setStatus(HttpServletResponse.SC_NOT_FOUND);
			return;
		}
		// DB 조회와 기다리는 시간도 스레드를 쓰므로 가장 먼저 센다
		if (!admitted.tryAcquire()) {
			response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
			return;
		}
		try {
			Optional<String> key = imageService.findKey(token);
			if (key.isEmpty()) {
				response.setStatus(HttpServletResponse.SC_NOT_FOUND);
				return;
			}
			if (!awaitSlot()) {
				response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
				return;
			}
			try {
				readAndWrite(token, key.get(), response);
			}
			finally {
				slots.release();
			}
		}
		finally {
			admitted.release();
		}
	}

	private boolean awaitSlot() {
		try {
			return slots.tryAcquire(MAX_WAIT_SECONDS, TimeUnit.SECONDS);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		}
	}

	private void readAndWrite(String token, String key, HttpServletResponse response) {
		try {
			Optional<TeamImageFile> file = imageService.read(token, key);
			if (file.isEmpty()) {
				response.setStatus(HttpServletResponse.SC_NOT_FOUND);
				return;
			}
			write(file.get(), response);
		}
		catch (ApiException e) {
			response.setStatus(e.getErrorCode().httpStatus());
		}
		catch (IOException e) {
			// 받는 쪽이 끊었다. 이미 보내기 시작해 더 할 일이 없다
		}
	}

	private static void write(TeamImageFile file, HttpServletResponse response) throws IOException {
		response.setContentType(file.contentType());
		response.setContentLength(file.bytes().length);
		response.setHeader("X-Content-Type-Options", "nosniff");
		response.setHeader(HttpHeaders.CACHE_CONTROL, CACHE_CONTROL);
		response.getOutputStream().write(file.bytes());
		response.flushBuffer();
	}

}
