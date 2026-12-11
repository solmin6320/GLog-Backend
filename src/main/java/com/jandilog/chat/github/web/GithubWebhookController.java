package com.jandilog.chat.github.web;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.jandilog.chat.github.service.GithubWebhookService;

// GitHub 웹훅 받는 곳. 토큰 없이 받고 서명으로 검증한다. 본문 1MB 상한은 앞단 필터(WebFilterConfig)
@RestController
public class GithubWebhookController {

	private final GithubWebhookService webhookService;

	public GithubWebhookController(GithubWebhookService webhookService) {
		this.webhookService = webhookService;
	}

	@PostMapping("/webhooks/github/{linkId}")
	public ResponseEntity<Void> receive(@PathVariable String linkId,
			@RequestHeader(value = "X-GitHub-Event", required = false) String event,
			@RequestHeader(value = "X-Hub-Signature-256", required = false) String signature,
			@RequestHeader(value = "X-GitHub-Delivery", required = false) String deliveryId,
			@RequestBody(required = false) byte[] body) {
		return ResponseEntity.status(
				webhookService.receive(linkId, event, signature, deliveryId, body == null ? new byte[0] : body))
				.build();
	}

}
