package com.jandilog.chat.github.service;

import java.time.Duration;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

// 같은 X-GitHub-Delivery 재전송을 한 번만 받는다: Redis ghdelivery:{deliveryId}, TTL 24시간
@Component
public class GithubDeliveryGuard {

	static final String KEY_PREFIX = "ghdelivery:";
	static final Duration TTL = Duration.ofHours(24);

	private final StringRedisTemplate redis;

	public GithubDeliveryGuard(StringRedisTemplate redis) {
		this.redis = redis;
	}

	// 처음 온 전달이면 기록하고 true, 이미 받은 전달이면 false
	public boolean claim(String deliveryId) {
		return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(KEY_PREFIX + deliveryId, "1", TTL));
	}

	// 봇 메시지를 올리지 못했으면 기록을 지워 GitHub 재전송을 받게 한다
	public void release(String deliveryId) {
		redis.delete(KEY_PREFIX + deliveryId);
	}

}
