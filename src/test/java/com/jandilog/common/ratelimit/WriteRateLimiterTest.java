package com.jandilog.common.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;

// 회원별 1분 쓰기 상한: N번째까지 통과, N+1번째 RATE_LIMITED + retryAfterSeconds, Redis 장애는 통과 (2026-12-12 사용자 결정)
class WriteRateLimiterTest {

	private static final long MEMBER = 7L;

	private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
	private final WriteLimitProperties defaults = new WriteLimitProperties(30, 5, 20, 3, 20);
	private final WriteRateLimiter limiter = new WriteRateLimiter(redis, defaults, Clock.systemUTC());

	@SuppressWarnings({"unchecked", "rawtypes"})
	private void redisReturns(WriteKind kind, long count, long ttl) {
		when(redis.execute(any(RedisScript.class), eq(List.of(WriteRateLimiter.key(MEMBER, kind))), eq("60")))
				.thenReturn((List) List.of(count, ttl));
	}

	@Test
	void 기본_상한은_채팅30_글5_댓글20_팀3_첨부20() {
		assertThat(defaults.limitOf(WriteKind.CHAT_MESSAGE)).isEqualTo(30);
		assertThat(defaults.limitOf(WriteKind.POST_CREATE)).isEqualTo(5);
		assertThat(defaults.limitOf(WriteKind.COMMENT_CREATE)).isEqualTo(20);
		assertThat(defaults.limitOf(WriteKind.TEAM_CREATE)).isEqualTo(3);
		assertThat(defaults.limitOf(WriteKind.CHAT_ATTACHMENT_UPLOAD)).isEqualTo(20);
	}

	@Test
	void 상한_번째까지는_통과한다() {
		for (WriteKind kind : WriteKind.values()) {
			redisReturns(kind, defaults.limitOf(kind), 42);
			assertThatCode(() -> limiter.check(MEMBER, kind)).as(kind.name()).doesNotThrowAnyException();
		}
	}

	@Test
	void 상한을_넘으면_RATE_LIMITED와_남은_초를_준다() {
		for (WriteKind kind : WriteKind.values()) {
			redisReturns(kind, defaults.limitOf(kind) + 1, 42);
			assertThatThrownBy(() -> limiter.check(MEMBER, kind)).as(kind.name())
					.isInstanceOfSatisfying(ApiException.class, e -> {
						assertThat(e.getErrorCode()).isEqualTo(ErrorCode.RATE_LIMITED);
						assertThat(e.getExtensions()).containsEntry("retryAfterSeconds", 42L);
					});
		}
	}

	@Test
	void 남은_초는_1에서_60_사이로_맞춘다() {
		redisReturns(WriteKind.TEAM_CREATE, 4, 0);
		assertThatThrownBy(() -> limiter.check(MEMBER, WriteKind.TEAM_CREATE))
				.isInstanceOfSatisfying(ApiException.class,
						e -> assertThat(e.getExtensions()).containsEntry("retryAfterSeconds", 1L));
	}

	@Test
	@SuppressWarnings("unchecked")
	void Redis를_못_읽으면_막지_않는다() {
		when(redis.execute(any(RedisScript.class), any(List.class), eq("60")))
				.thenThrow(new RedisConnectionFailureException("down"));

		for (int i = 0; i < 100; i++) {
			assertThatCode(() -> limiter.check(MEMBER, WriteKind.POST_CREATE)).doesNotThrowAnyException();
		}
	}

	@Test
	@SuppressWarnings("unchecked")
	void Redis가_빈_결과를_주면_막지_않는다() {
		when(redis.execute(any(RedisScript.class), any(List.class), eq("60"))).thenReturn(null);

		assertThatCode(() -> limiter.check(MEMBER, WriteKind.CHAT_MESSAGE)).doesNotThrowAnyException();
	}

	@Test
	void 키는_종류와_회원별로_나뉜다() {
		assertThat(WriteRateLimiter.key(1, WriteKind.CHAT_MESSAGE)).isEqualTo("ratelimit:write:chat-message:1");
		assertThat(WriteRateLimiter.key(1, WriteKind.POST_CREATE)).isEqualTo("ratelimit:write:post:1");
		assertThat(WriteRateLimiter.key(2, WriteKind.POST_CREATE)).isEqualTo("ratelimit:write:post:2");
	}

	@Test
	void 제한_대상_루트_필드_이름() {
		assertThat(WriteKind.ofField("sendChatMessage")).isEqualTo(WriteKind.CHAT_MESSAGE);
		assertThat(WriteKind.ofField("createPost")).isEqualTo(WriteKind.POST_CREATE);
		assertThat(WriteKind.ofField("createComment")).isEqualTo(WriteKind.COMMENT_CREATE);
		assertThat(WriteKind.ofField("createTeam")).isEqualTo(WriteKind.TEAM_CREATE);
		assertThat(WriteKind.ofField("createChatAttachmentUpload")).isEqualTo(WriteKind.CHAT_ATTACHMENT_UPLOAD);
		assertThat(WriteKind.ofField("editChatMessage")).isNull();
		assertThat(WriteKind.ofField("updatePost")).isNull();
	}

	@Test
	void 상한은_1_이상이어야_한다() {
		assertThatIllegalArgumentException().isThrownBy(() -> new WriteLimitProperties(0, 5, 20, 3, 20));
		assertThatIllegalArgumentException().isThrownBy(() -> new WriteLimitProperties(30, 5, 20, -1, 20));
	}

}
