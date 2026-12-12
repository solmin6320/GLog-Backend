package com.jandilog.chat.attachment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import com.jandilog.chat.attachment.config.ChatAttachmentProperties;
import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;

// 하루 업로드 총량: 키 날짜(KST), 넘으면 다음 자정까지 초, Redis 장애는 거부 (보안 검토 M-2)
class ChatUploadQuotaTest {

	private static final ZoneId KST = ZoneId.of("Asia/Seoul");

	private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
	private final ChatAttachmentProperties properties = new ChatAttachmentProperties("b", null, 1000L);

	@Test
	void 키는_KST_날짜로_나눈다() {
		// UTC 12-12 15:30 = KST 12-13 00:30
		ChatUploadQuota quota = quota(Instant.parse("2026-12-12T15:30:00Z"));
		when(redis.execute(any(RedisScript.class), anyList(), anyString(), anyString(), anyString())).thenReturn(10L);

		ChatUploadQuota.Reservation reservation = quota.reserve(7, 10);

		assertThat(reservation.key()).isEqualTo("chatupload:7:20261213");
		assertThat(reservation.size()).isEqualTo(10);
		verify(redis).execute(any(RedisScript.class), eq(List.of("chatupload:7:20261213")), eq("10"), eq("1000"),
				eq(Long.toString(ChatUploadQuota.KEY_TTL.toSeconds())));
	}

	@Test
	void 넘으면_DAILY_LIMIT이고_다음_자정까지_초를_준다() {
		// KST 23:59:00 → 60초
		ChatUploadQuota quota = quota(Instant.parse("2026-12-12T14:59:00Z"));
		when(redis.execute(any(RedisScript.class), anyList(), anyString(), anyString(), anyString())).thenReturn(-1L);

		assertThatThrownBy(() -> quota.reserve(7, 10)).isInstanceOf(ApiException.class).satisfies(e -> {
			ApiException api = (ApiException) e;
			assertThat(api.getErrorCode()).isEqualTo(ErrorCode.CHAT_ATTACHMENT_DAILY_LIMIT_EXCEEDED);
			assertThat(api.getExtensions()).containsEntry("retryAfterSeconds", 60L);
		});
		assertThat(ErrorCode.CHAT_ATTACHMENT_DAILY_LIMIT_EXCEEDED.httpStatus()).isEqualTo(429);
	}

	@Test
	void Redis가_응답하지_않으면_발급을_거부한다() {
		ChatUploadQuota quota = quota(Instant.parse("2026-12-12T03:00:00Z"));
		when(redis.execute(any(RedisScript.class), anyList(), anyString(), anyString(), anyString()))
				.thenThrow(new RedisConnectionFailureException("down"));

		assertThatThrownBy(() -> quota.reserve(7, 10)).isInstanceOf(ApiException.class)
				.satisfies(e -> assertThat(((ApiException) e).getErrorCode())
						.isEqualTo(ErrorCode.CHAT_ATTACHMENT_UNAVAILABLE));
	}

	@Test
	void 되돌리기가_실패해도_예외를_내지_않는다() {
		@SuppressWarnings("unchecked")
		ValueOperations<String, String> values = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(values);
		when(values.decrement(anyString(), anyLong())).thenThrow(new RedisConnectionFailureException("down"));

		assertThatCode(() -> quota(Instant.now()).release(new ChatUploadQuota.Reservation("chatupload:7:20261212", 5)))
				.doesNotThrowAnyException();
	}

	@Test
	void 자정까지_초는_자정_직전에도_1초_이상이다() {
		ZonedDateTime noon = LocalDate.of(2026, 12, 12).atTime(12, 0).atZone(KST);
		assertThat(ChatUploadQuota.secondsUntilMidnight(noon)).isEqualTo(12 * 3600);
		ZonedDateTime almost = LocalDate.of(2026, 12, 12).atTime(23, 59, 59, 900_000_000).atZone(KST);
		assertThat(ChatUploadQuota.secondsUntilMidnight(almost)).isEqualTo(1);
	}

	private ChatUploadQuota quota(Instant now) {
		return new ChatUploadQuota(redis, properties, Clock.fixed(now, ZoneId.of("UTC")));
	}

}
