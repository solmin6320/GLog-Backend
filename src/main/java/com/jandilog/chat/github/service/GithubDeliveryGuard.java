package com.jandilog.chat.github.service;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

// 같은 X-GitHub-Delivery 재전송과, 전달 id만 바꾼 같은 본문을 한 번만 받는다: Redis ghdelivery:{deliveryId},
// ghdelivery:body:{linkId}:{본문 SHA-256}, TTL 24시간. 서명은 본문만 덮어 전달 id는 믿을 수 없다 (A-05)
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

	// 그 연결에 처음 온 본문이면 기록하고 true
	public boolean claimBody(long linkId, byte[] body) {
		return claim(bodyId(linkId, body));
	}

	public void releaseBody(long linkId, byte[] body) {
		release(bodyId(linkId, body));
	}

	private static String bodyId(long linkId, byte[] body) {
		try {
			byte[] hash = MessageDigest.getInstance("SHA-256").digest(body);
			return "body:" + linkId + ":" + HexFormat.of().formatHex(hash);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	// 봇 메시지를 올리지 못했으면 기록을 지워 GitHub 재전송을 받게 한다
	public void release(String deliveryId) {
		redis.delete(KEY_PREFIX + deliveryId);
	}

}
