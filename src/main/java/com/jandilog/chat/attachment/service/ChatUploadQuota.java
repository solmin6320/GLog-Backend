package com.jandilog.chat.attachment.service;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import com.jandilog.chat.attachment.config.ChatAttachmentProperties;
import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.time.TimeZones;

// 회원당 하루(KST 자정 기준) 업로드 총량. 발급할 때 신고 크기만큼 Redis 키 chatupload:{memberId}:{yyyyMMdd}에
// 한 번에 더하고 넘으면 되돌린다(Lua 하나라 동시 요청에도 넘지 않는다). 안 올리고 버린 발급도 그날 총량에 든다.
// Redis가 응답하지 않으면 발급을 거부한다
@Component
public class ChatUploadQuota {

	static final String KEY_PREFIX = "chatupload:";
	// 날짜가 키에 들어 있어 이틀 뒤 지운다
	static final Duration KEY_TTL = Duration.ofDays(2);
	private static final DateTimeFormatter DAY = DateTimeFormatter.BASIC_ISO_DATE;
	// 더한 값이 한도를 넘으면 되돌리고 -1
	private static final DefaultRedisScript<Long> RESERVE = new DefaultRedisScript<>("""
			local total = redis.call('INCRBY', KEYS[1], ARGV[1])
			redis.call('EXPIRE', KEYS[1], ARGV[3])
			if total > tonumber(ARGV[2]) then
			  redis.call('DECRBY', KEYS[1], ARGV[1])
			  return -1
			end
			return total
			""", Long.class);

	private static final Logger log = LoggerFactory.getLogger(ChatUploadQuota.class);

	private final StringRedisTemplate redis;
	private final ChatAttachmentProperties properties;
	private final Clock clock;

	public ChatUploadQuota(StringRedisTemplate redis, ChatAttachmentProperties properties, Clock clock) {
		this.redis = redis;
		this.properties = properties;
		this.clock = clock;
	}

	// 오늘 총량에 size를 잡는다. 넘으면 CHAT_ATTACHMENT_DAILY_LIMIT_EXCEEDED(다음 자정까지 초), Redis 장애는 CHAT_ATTACHMENT_UNAVAILABLE
	public Reservation reserve(long memberId, long size) {
		ZonedDateTime now = ZonedDateTime.now(clock.withZone(TimeZones.KST));
		String key = key(memberId, now.toLocalDate());
		Long total;
		try {
			total = redis.execute(RESERVE, List.of(key), Long.toString(size),
					Long.toString(properties.dailyBytesPerMember()), Long.toString(KEY_TTL.toSeconds()));
		} catch (RuntimeException e) {
			log.warn("채팅 첨부 하루 총량을 확인하지 못해 발급을 거부합니다. (memberId={})", memberId, e);
			throw new ApiException(ErrorCode.CHAT_ATTACHMENT_UNAVAILABLE);
		}
		if (total == null) {
			throw new ApiException(ErrorCode.CHAT_ATTACHMENT_UNAVAILABLE);
		}
		if (total < 0) {
			throw new ApiException(ErrorCode.CHAT_ATTACHMENT_DAILY_LIMIT_EXCEEDED,
					Map.of("retryAfterSeconds", secondsUntilMidnight(now)));
		}
		return new Reservation(key, size);
	}

	// 주소를 주지 못한 발급은 잡은 양을 돌려준다. 실패하면 그날 총량에 남는다(안전한 쪽)
	public void release(Reservation reservation) {
		try {
			redis.opsForValue().decrement(reservation.key(), reservation.size());
		} catch (RuntimeException e) {
			log.warn("채팅 첨부 하루 총량을 되돌리지 못했어요. (key={})", reservation.key(), e);
		}
	}

	static String key(long memberId, LocalDate day) {
		return KEY_PREFIX + memberId + ":" + DAY.format(day);
	}

	static long secondsUntilMidnight(ZonedDateTime now) {
		ZonedDateTime midnight = now.toLocalDate().plusDays(1).atStartOfDay(now.getZone());
		return Math.max(1, Duration.between(now, midnight).toSeconds());
	}

	public record Reservation(String key, long size) {
	}

}
