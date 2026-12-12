package com.jandilog.common.ratelimit;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;

// 회원별 쓰기 빈도 제한. Redis 고정 창 1분 (2026-12-12 사용자 결정, 2026-12-09 결정 4의 '앱 회원별 제한 없음'을 쓰기에 한해 바꿈).
// 창은 그 종류의 첫 쓰기 때 시작한다. 상한을 넘으면 RATE_LIMITED + retryAfterSeconds.
// Redis를 못 읽으면 막지 않고 통과시킨다(2차 방어, fail-open)
@Component
@EnableConfigurationProperties(WriteLimitProperties.class)
public class WriteRateLimiter {

	private static final Logger log = LoggerFactory.getLogger(WriteRateLimiter.class);

	static final long WINDOW_SECONDS = 60;
	static final String KEY_PREFIX = "ratelimit:write:";

	// 늘린 수와 남은 초. 만료가 없는 키(직전 EXPIRE 실패 등)도 다시 창을 건다
	private static final RedisScript<List> INCREMENT = new DefaultRedisScript<>("""
			local count = redis.call('INCR', KEYS[1])
			local ttl = redis.call('TTL', KEYS[1])
			if count == 1 or ttl < 0 then
			  redis.call('EXPIRE', KEYS[1], ARGV[1])
			  ttl = tonumber(ARGV[1])
			end
			return {count, ttl}
			""", List.class);

	// Redis 장애 중 warn이 요청마다 쌓이지 않게 1분에 한 번만 남긴다
	private static final long FAILURE_LOG_INTERVAL_SECONDS = 60;

	private final StringRedisTemplate redis;
	private final WriteLimitProperties properties;
	private final Clock clock;
	private final AtomicReference<Instant> lastFailureLog = new AtomicReference<>(Instant.EPOCH);

	public WriteRateLimiter(StringRedisTemplate redis, WriteLimitProperties properties, Clock clock) {
		this.redis = redis;
		this.properties = properties;
		this.clock = clock;
	}

	// 한 번을 센다. 이번 창의 상한을 넘었으면 RATE_LIMITED
	public void check(long memberId, WriteKind kind) {
		List<?> result;
		try {
			result = redis.execute(INCREMENT, List.of(key(memberId, kind)), Long.toString(WINDOW_SECONDS));
		}
		catch (RuntimeException e) {
			logFailure(kind, e);
			return;
		}
		if (result == null || result.size() < 2) {
			logFailure(kind, null);
			return;
		}
		long count = ((Number) result.get(0)).longValue();
		if (count <= properties.limitOf(kind)) {
			return;
		}
		long ttl = ((Number) result.get(1)).longValue();
		long retryAfter = Math.min(Math.max(ttl, 1), WINDOW_SECONDS);
		throw new ApiException(ErrorCode.RATE_LIMITED, Map.of("retryAfterSeconds", retryAfter));
	}

	static String key(long memberId, WriteKind kind) {
		return KEY_PREFIX + kind.keyName() + ":" + memberId;
	}

	private void logFailure(WriteKind kind, RuntimeException e) {
		Instant now = clock.instant();
		Instant last = lastFailureLog.get();
		if (now.isBefore(last.plusSeconds(FAILURE_LOG_INTERVAL_SECONDS)) || !lastFailureLog.compareAndSet(last, now)) {
			return;
		}
		log.warn("쓰기 빈도 제한을 Redis에서 읽지 못해 통과시켰어요 kind={} type={}", kind,
				e == null ? "empty-result" : e.getClass().getSimpleName());
	}

}
