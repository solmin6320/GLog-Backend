package com.jandilog.chat.github.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

// 웹훅 주소의 앞부분(서버 공개 주소). 레포 연결 화면에 보여 줄 웹훅 주소를 만든다
@ConfigurationProperties(prefix = "jandilog.github-webhook")
public record GithubWebhookProperties(String publicBaseUrl) {

	public GithubWebhookProperties {
		if (publicBaseUrl == null
				|| !(publicBaseUrl.startsWith("https://") || publicBaseUrl.startsWith("http://"))) {
			throw new IllegalArgumentException("jandilog.github-webhook.public-base-url은 http(s)://로 시작해야 해요");
		}
		publicBaseUrl = publicBaseUrl.strip();
		while (publicBaseUrl.endsWith("/")) {
			publicBaseUrl = publicBaseUrl.substring(0, publicBaseUrl.length() - 1);
		}
	}

	// /webhooks/github/{linkId}
	public String webhookUrl(long linkId) {
		return publicBaseUrl + "/webhooks/github/" + linkId;
	}

}
