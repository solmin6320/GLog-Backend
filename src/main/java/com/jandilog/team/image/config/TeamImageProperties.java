package com.jandilog.team.image.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

// 팀 이미지 읽기 주소의 앞부분(서버 공개 주소)
@ConfigurationProperties(prefix = "jandilog.team-image")
public record TeamImageProperties(String publicBaseUrl) {

	public TeamImageProperties {
		publicBaseUrl = publicBaseUrl == null ? "" : publicBaseUrl.strip();
		if (!publicBaseUrl.startsWith("https://") && !publicBaseUrl.startsWith("http://")) {
			throw new IllegalArgumentException("jandilog.team-image.public-base-url은 http(s)://로 시작해야 해요");
		}
		while (publicBaseUrl.endsWith("/")) {
			publicBaseUrl = publicBaseUrl.substring(0, publicBaseUrl.length() - 1);
		}
	}

	// /team-images/{token}. 이미지가 없으면 null
	public String imageUrl(String token) {
		return token == null ? null : publicBaseUrl + "/team-images/" + token;
	}

}
