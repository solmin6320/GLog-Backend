package com.jandilog.team.image.web;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import com.jandilog.common.exception.ApiException;
import com.jandilog.team.image.service.TeamImageService;

// 팀 이미지 읽기. 로그인 없이 열고(SecurityConfig) 주소의 무작위 값만 확인한다 (기능명세서 2장 '팀 이미지').
// 404 · 503에는 캐시 헤더를 붙이지 않는다(Spring Security가 no-store를 넣는다)
@RestController
public class TeamImageFileController {

	private static final String CACHE_CONTROL = "public, max-age=86400, immutable";

	private final TeamImageService imageService;

	public TeamImageFileController(TeamImageService imageService) {
		this.imageService = imageService;
	}

	@GetMapping("/team-images/{token}")
	public ResponseEntity<byte[]> image(@PathVariable String token) {
		try {
			return imageService.open(token)
					.map(file -> ResponseEntity.ok()
							.header(HttpHeaders.CONTENT_TYPE, file.contentType())
							.header("X-Content-Type-Options", "nosniff")
							.header(HttpHeaders.CACHE_CONTROL, CACHE_CONTROL)
							.body(file.bytes()))
					.orElseGet(() -> ResponseEntity.notFound().build());
		}
		catch (ApiException e) {
			return ResponseEntity.status(e.getErrorCode().httpStatus()).build();
		}
	}

}
