package com.jandilog.post.service;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

// 태그 줄과 글 목록 건수를 서버 메모리에 저장해 두는 시간 (2026-12-26 사용자 결정). 0이면 저장하지 않는다
@ConfigurationProperties(prefix = "jandilog.post-read-cache")
public record PostReadCacheProperties(@DefaultValue("60s") Duration ttl) {

	public PostReadCacheProperties {
		if (ttl == null || ttl.isNegative()) {
			throw new IllegalArgumentException("jandilog.post-read-cache.ttl은 0 이상이어야 해요");
		}
	}

}
