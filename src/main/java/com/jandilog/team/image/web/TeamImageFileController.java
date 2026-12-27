package com.jandilog.team.image.web;

import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.Semaphore;

import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import com.jandilog.common.exception.ApiException;
import com.jandilog.team.image.service.TeamImageService;
import com.jandilog.team.image.service.TeamImageService.TeamImageFile;

// 팀 이미지 읽기. 로그인 없이 열고(SecurityConfig) 주소의 무작위 값만 확인한다 (기능명세서 2장 '팀 이미지').
// 저장소 읽기부터 응답을 다 쓸 때까지 자리 하나를 쥔다. 값을 돌려주면 쓰기가 자리 밖에서 일어나 여기서 직접 쓴다 (보안 점검 H-1).
// 404 · 503에는 캐시 헤더를 붙이지 않는다(Spring Security가 no-store를 넣는다)
@RestController
public class TeamImageFileController {

	// 앱 요청 스레드 200개 중 이미지가 쓸 수 있는 몫
	static final int MAX_CONCURRENT = 16;
	private static final String CACHE_CONTROL = "public, max-age=86400, immutable";

	private final TeamImageService imageService;
	private final Semaphore slots = new Semaphore(MAX_CONCURRENT);

	public TeamImageFileController(TeamImageService imageService) {
		this.imageService = imageService;
	}

	@GetMapping("/team-images/{token}")
	public void image(@PathVariable String token, HttpServletResponse response) {
		Optional<String> key = imageService.findKey(token);
		if (key.isEmpty()) {
			response.setStatus(HttpServletResponse.SC_NOT_FOUND);
			return;
		}
		// 기다리면 스레드가 묶이므로 자리가 없으면 바로 끝낸다
		if (!slots.tryAcquire()) {
			response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
			return;
		}
		try {
			Optional<TeamImageFile> file = imageService.read(token, key.get());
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
		finally {
			slots.release();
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
