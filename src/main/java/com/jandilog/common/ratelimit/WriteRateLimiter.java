package com.jandilog.common.ratelimit;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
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
import com.jandilog.common.time.TimeZones;

// 회원별 쓰기·글 검색 빈도 제한. Redis 고정 창 1분 (2026-12-12 사용자 결정, 2026-12-09 결정 4의 '앱 회원별 제한 없음'을 쓰기에 한해 바꿈, 글 검색은 2026-12-26).
// 창은 그 종류의 첫 요청 때 시작한다. 상한을 넘으면 RATE_LIMITED + retryAfterSeconds.
// 채팅·글·댓글 쓰기와 아이디 초대, 팀 이미지 업로드 주소는 하루(KST) 상한도 둘 다 통과해야 한다(2026-12-13 P-01). 1분 창에 막힌 요청은 하루 횟수에 넣지 않고,
// 하루 창에 막힌 요청은 1분 횟수에 든다. GitHub 웹훅은 레포 연결 하나당 1분 상한(P-02).
// Redis를 못 읽으면 막지 않고 통과시킨다(2차 방어, fail-open)
@Component
@EnableConfigurationProperties(WriteLimitProperties.class)
public class WriteRateLimiter {

	private static final Logger log = LoggerFactory.getLogger(WriteRateLimiter.class);

	static final long WINDOW_SECONDS = 60;
	static final String KEY_PREFIX = "ratelimit:write:";
	static final String DAY_KEY_PREFIX = "ratelimit:write:day:";
	static final String WEBHOOK_KEY_PREFIX = "ratelimit:webhook:";
	// 날짜가 키에 들어 있어 이틀 뒤 지운다
	static final long DAY_KEY_TTL_SECONDS = Duration.ofDays(2).toSeconds();
	private static final DateTimeFormatter DAY = DateTimeFormatter.BASIC_ISO_DATE;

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

	// 한 번을 센다. 1분 창이나 하루 창의 상한을 넘었으면 RATE_LIMITED
	public void check(long memberId, WriteKind kind) {
		long[] minute = increment(key(memberId, kind), WINDOW_SECONDS, kind.name());
		if (minute != null && minute[0] > properties.limitOf(kind)) {
			long retryAfter = Math.min(Math.max(minute[1], 1), WINDOW_SECONDS);
			throw new ApiException(ErrorCode.RATE_LIMITED, Map.of("retryAfterSeconds", retryAfter));
		}
		int dailyLimit = properties.dailyLimitOf(kind);
		if (dailyLimit == 0) {
			return;
		}
		ZonedDateTime now = ZonedDateTime.now(clock.withZone(TimeZones.KST));
		long[] day = increment(dayKey(memberId, kind, now.toLocalDate()), DAY_KEY_TTL_SECONDS, kind.name());
		if (day != null && day[0] > dailyLimit) {
			throw new ApiException(ErrorCode.RATE_LIMITED, Map.of("retryAfterSeconds", secondsUntilMidnight(now)));
		}
	}

	// 서명을 확인한 웹훅 한 건을 센다. 이번 1분 창의 상한을 넘었으면 false
	public boolean tryAcceptWebhook(long linkId) {
		long[] minute = increment(webhookKey(linkId), WINDOW_SECONDS, "GITHUB_WEBHOOK");
		return minute == null || minute[0] <= properties.githubWebhook();
	}

	static String key(long memberId, WriteKind kind) {
		return KEY_PREFIX + kind.keyName() + ":" + memberId;
	}

	static String dayKey(long memberId, WriteKind kind, LocalDate day) {
		return DAY_KEY_PREFIX + kind.keyName() + ":" + DAY.format(day) + ":" + memberId;
	}

	static String webhookKey(long linkId) {
		return WEBHOOK_KEY_PREFIX + linkId;
	}

	static long secondsUntilMidnight(ZonedDateTime now) {
		ZonedDateTime midnight = now.toLocalDate().plusDays(1).atStartOfDay(now.getZone());
		return Math.max(1, Duration.between(now, midnight).toSeconds());
	}

	// 늘린 수와 남은 초. Redis를 못 읽으면 null
	private long[] increment(String key, long windowSeconds, String label) {
		List<?> result;
		try {
			result = redis.execute(INCREMENT, List.of(key), Long.toString(windowSeconds));
		}
		catch (RuntimeException e) {
			logFailure(label, e);
			return null;
		}
		if (result == null || result.size() < 2) {
			logFailure(label, null);
			return null;
		}
		return new long[] { ((Number) result.get(0)).longValue(), ((Number) result.get(1)).longValue() };
	}

	private void logFailure(String label, RuntimeException e) {
		Instant now = clock.instant();
		Instant last = lastFailureLog.get();
		if (now.isBefore(last.plusSeconds(FAILURE_LOG_INTERVAL_SECONDS)) || !lastFailureLog.compareAndSet(last, now)) {
			return;
		}
		log.warn("회원별 빈도 제한을 Redis에서 읽지 못해 통과시켰어요 kind={} type={}", label,
				e == null ? "empty-result" : e.getClass().getSimpleName());
	}

}
