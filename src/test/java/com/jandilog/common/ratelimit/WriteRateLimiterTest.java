package com.jandilog.common.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.ratelimit.WriteLimitProperties.Daily;
import com.jandilog.common.time.TimeZones;

// 회원별 쓰기 상한: 1분 창 N번째까지 통과, N+1번째 RATE_LIMITED + retryAfterSeconds, Redis 장애는 통과 (2026-12-12 사용자 결정).
// 하루(KST) 창·수정·삭제·웹훅 연결별 상한 (2026-12-13 사용자 결정, P-01·P-02·P-03)
class WriteRateLimiterTest {

	private static final long MEMBER = 7L;
	private static final String DAY_TTL = Long.toString(WriteRateLimiter.DAY_KEY_TTL_SECONDS);
	// 2026-12-13 23:59:00 KST. 다음 자정까지 60초
	private static final ZonedDateTime NOW = ZonedDateTime.of(2026, 12, 13, 23, 59, 0, 0, TimeZones.KST);
	private static final LocalDate TODAY = NOW.toLocalDate();

	private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
	private final WriteLimitProperties defaults = defaults();
	private final WriteRateLimiter limiter = new WriteRateLimiter(redis, defaults,
			Clock.fixed(NOW.toInstant(), TimeZones.KST));

	static WriteLimitProperties defaults() {
		return new WriteLimitProperties(30, 5, 20, 3, 20, 30, 30, 30, 30, 30, 30, 10, 10, 60, new Daily(1000, 50, 300, 50, 30), 60);
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	private void redisReturns(WriteKind kind, long count, long ttl) {
		when(redis.execute(any(RedisScript.class), eq(List.of(WriteRateLimiter.key(MEMBER, kind))), eq("60")))
				.thenReturn((List) List.of(count, ttl));
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	private void dayReturns(WriteKind kind, LocalDate day, long count) {
		when(redis.execute(any(RedisScript.class), eq(List.of(WriteRateLimiter.dayKey(MEMBER, kind, day))),
				eq(DAY_TTL))).thenReturn((List) List.of(count, 100_000L));
	}

	@SuppressWarnings("unchecked")
	private void verifyDayNotCounted(WriteKind kind) {
		verify(redis, never()).execute(any(RedisScript.class),
				eq(List.of(WriteRateLimiter.dayKey(MEMBER, kind, TODAY))), anyString());
	}

	private static void assertRateLimited(Runnable call, long retryAfter) {
		assertThatThrownBy(call::run).isInstanceOfSatisfying(ApiException.class, e -> {
			assertThat(e.getErrorCode()).isEqualTo(ErrorCode.RATE_LIMITED);
			assertThat(e.getExtensions()).containsEntry("retryAfterSeconds", retryAfter);
		});
	}

	// ----- 1분 창 -----

	@Test
	void 기본_상한은_채팅30_글5_댓글20_팀3_첨부20_수정삭제30_검색60_웹훅60() {
		assertThat(defaults.limitOf(WriteKind.CHAT_MESSAGE)).isEqualTo(30);
		assertThat(defaults.limitOf(WriteKind.POST_CREATE)).isEqualTo(5);
		assertThat(defaults.limitOf(WriteKind.COMMENT_CREATE)).isEqualTo(20);
		assertThat(defaults.limitOf(WriteKind.TEAM_CREATE)).isEqualTo(3);
		assertThat(defaults.limitOf(WriteKind.CHAT_ATTACHMENT_UPLOAD)).isEqualTo(20);
		for (WriteKind kind : List.of(WriteKind.CHAT_MESSAGE_EDIT, WriteKind.CHAT_MESSAGE_DELETE, WriteKind.POST_UPDATE,
				WriteKind.POST_DELETE, WriteKind.COMMENT_UPDATE, WriteKind.COMMENT_DELETE)) {
			assertThat(defaults.limitOf(kind)).as(kind.name()).isEqualTo(30);
		}
		assertThat(defaults.limitOf(WriteKind.TEAM_INVITE)).isEqualTo(10);
		assertThat(defaults.limitOf(WriteKind.TEAM_IMAGE_UPLOAD)).isEqualTo(10);
		assertThat(defaults.limitOf(WriteKind.POST_SEARCH)).isEqualTo(60);
		assertThat(defaults.githubWebhook()).isEqualTo(60);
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
			assertRateLimited(() -> limiter.check(MEMBER, kind), 42L);
		}
	}

	@Test
	void 수정과_삭제는_30번째까지_통과하고_31번째는_막는다() {
		for (WriteKind kind : List.of(WriteKind.CHAT_MESSAGE_EDIT, WriteKind.CHAT_MESSAGE_DELETE, WriteKind.POST_UPDATE,
				WriteKind.POST_DELETE, WriteKind.COMMENT_UPDATE, WriteKind.COMMENT_DELETE)) {
			redisReturns(kind, 30, 10);
			assertThatCode(() -> limiter.check(MEMBER, kind)).as(kind.name()).doesNotThrowAnyException();
			redisReturns(kind, 31, 10);
			assertRateLimited(() -> limiter.check(MEMBER, kind), 10L);
		}
	}

	@Test
	void 남은_초는_1에서_60_사이로_맞춘다() {
		redisReturns(WriteKind.TEAM_CREATE, 4, 0);
		assertRateLimited(() -> limiter.check(MEMBER, WriteKind.TEAM_CREATE), 1L);
	}

	@Test
	@SuppressWarnings("unchecked")
	void Redis를_못_읽으면_막지_않는다() {
		when(redis.execute(any(RedisScript.class), any(List.class), anyString()))
				.thenThrow(new RedisConnectionFailureException("down"));

		for (int i = 0; i < 100; i++) {
			assertThatCode(() -> limiter.check(MEMBER, WriteKind.POST_CREATE)).doesNotThrowAnyException();
		}
		assertThat(limiter.tryAcceptWebhook(1L)).isTrue();
	}

	@Test
	@SuppressWarnings("unchecked")
	void Redis가_빈_결과를_주면_막지_않는다() {
		when(redis.execute(any(RedisScript.class), any(List.class), anyString())).thenReturn(null);

		assertThatCode(() -> limiter.check(MEMBER, WriteKind.CHAT_MESSAGE)).doesNotThrowAnyException();
		assertThat(limiter.tryAcceptWebhook(1L)).isTrue();
	}

	@Test
	void 키는_종류와_회원별로_나뉜다() {
		assertThat(WriteRateLimiter.key(1, WriteKind.CHAT_MESSAGE)).isEqualTo("ratelimit:write:chat-message:1");
		assertThat(WriteRateLimiter.key(1, WriteKind.POST_CREATE)).isEqualTo("ratelimit:write:post:1");
		assertThat(WriteRateLimiter.key(2, WriteKind.POST_CREATE)).isEqualTo("ratelimit:write:post:2");
		assertThat(WriteRateLimiter.key(1, WriteKind.POST_UPDATE)).isEqualTo("ratelimit:write:post-update:1");
		assertThat(WriteRateLimiter.key(1, WriteKind.CHAT_MESSAGE_DELETE))
				.isEqualTo("ratelimit:write:chat-message-delete:1");
	}

	@Test
	void 제한_대상_루트_필드_이름() {
		assertThat(WriteKind.ofField("sendChatMessage")).isEqualTo(WriteKind.CHAT_MESSAGE);
		assertThat(WriteKind.ofField("createPost")).isEqualTo(WriteKind.POST_CREATE);
		assertThat(WriteKind.ofField("createComment")).isEqualTo(WriteKind.COMMENT_CREATE);
		assertThat(WriteKind.ofField("createTeam")).isEqualTo(WriteKind.TEAM_CREATE);
		assertThat(WriteKind.ofField("createChatAttachmentUpload")).isEqualTo(WriteKind.CHAT_ATTACHMENT_UPLOAD);
		assertThat(WriteKind.ofField("editChatMessage")).isEqualTo(WriteKind.CHAT_MESSAGE_EDIT);
		assertThat(WriteKind.ofField("deleteChatMessage")).isEqualTo(WriteKind.CHAT_MESSAGE_DELETE);
		assertThat(WriteKind.ofField("updatePost")).isEqualTo(WriteKind.POST_UPDATE);
		assertThat(WriteKind.ofField("deletePost")).isEqualTo(WriteKind.POST_DELETE);
		assertThat(WriteKind.ofField("updateComment")).isEqualTo(WriteKind.COMMENT_UPDATE);
		assertThat(WriteKind.ofField("deleteComment")).isEqualTo(WriteKind.COMMENT_DELETE);
		assertThat(WriteKind.ofField("inviteToTeam")).isEqualTo(WriteKind.TEAM_INVITE);
		// 공지는 관리자만 써서 넣지 않았다
		assertThat(WriteKind.ofField("updateNotice")).isNull();
		assertThat(WriteKind.ofField("markNotificationsRead")).isNull();
		// 글 검색은 Query라 Mutation 이름으로 찾지 않는다
		assertThat(WriteKind.ofField("posts")).isNull();
	}

	@Test
	void 상한은_1_이상이어야_한다() {
		assertThatIllegalArgumentException().isThrownBy(
				() -> new WriteLimitProperties(0, 5, 20, 3, 20, 30, 30, 30, 30, 30, 30, 10, 10, 60, new Daily(1000, 50, 300, 50, 30), 60));
		assertThatIllegalArgumentException().isThrownBy(
				() -> new WriteLimitProperties(30, 5, 20, -1, 20, 30, 30, 30, 30, 30, 30, 10, 10, 60, new Daily(1000, 50, 300, 50, 30), 60));
		assertThatIllegalArgumentException().isThrownBy(
				() -> new WriteLimitProperties(30, 5, 20, 3, 20, 30, 30, 0, 30, 30, 30, 10, 10, 60, new Daily(1000, 50, 300, 50, 30), 60));
		assertThatIllegalArgumentException().isThrownBy(
				() -> new WriteLimitProperties(30, 5, 20, 3, 20, 30, 30, 30, 30, 30, 30, 10, 10, 60, new Daily(1000, 50, 300, 50, 30), 0));
		assertThatIllegalArgumentException().isThrownBy(
				() -> new WriteLimitProperties(30, 5, 20, 3, 20, 30, 30, 30, 30, 30, 30, 10, 10, 60, null, 60));
		assertThatIllegalArgumentException().isThrownBy(() -> new Daily(1000, 0, 300, 50, 30));
		assertThatIllegalArgumentException().isThrownBy(() -> new Daily(1000, 50, 300, 0, 30));
		assertThatIllegalArgumentException().isThrownBy(
				() -> new WriteLimitProperties(30, 5, 20, 3, 20, 30, 30, 30, 30, 30, 30, 0, 10, 60, new Daily(1000, 50, 300, 50, 30), 60));
		assertThatIllegalArgumentException().isThrownBy(
				() -> new WriteLimitProperties(30, 5, 20, 3, 20, 30, 30, 30, 30, 30, 30, 10, 10, 0, new Daily(1000, 50, 300, 50, 30), 60));
	}

	// ----- 하루 창 -----

	@Test
	void 하루_기본_상한은_채팅1000_글50_댓글300_초대50_팀이미지30이고_나머지는_없다() {
		assertThat(defaults.dailyLimitOf(WriteKind.CHAT_MESSAGE)).isEqualTo(1000);
		assertThat(defaults.dailyLimitOf(WriteKind.POST_CREATE)).isEqualTo(50);
		assertThat(defaults.dailyLimitOf(WriteKind.COMMENT_CREATE)).isEqualTo(300);
		assertThat(defaults.dailyLimitOf(WriteKind.TEAM_INVITE)).isEqualTo(50);
		assertThat(defaults.dailyLimitOf(WriteKind.TEAM_IMAGE_UPLOAD)).isEqualTo(30);
		List<WriteKind> daily = List.of(WriteKind.CHAT_MESSAGE, WriteKind.POST_CREATE, WriteKind.COMMENT_CREATE,
				WriteKind.TEAM_INVITE, WriteKind.TEAM_IMAGE_UPLOAD);
		for (WriteKind kind : WriteKind.values()) {
			if (!daily.contains(kind)) {
				assertThat(defaults.dailyLimitOf(kind)).as(kind.name()).isZero();
			}
		}
	}

	@Test
	void 하루_상한_번째까지는_통과하고_다음은_자정까지_남은_초로_막는다() {
		for (WriteKind kind : List.of(WriteKind.CHAT_MESSAGE, WriteKind.POST_CREATE, WriteKind.COMMENT_CREATE,
				WriteKind.TEAM_INVITE, WriteKind.TEAM_IMAGE_UPLOAD)) {
			int dailyLimit = defaults.dailyLimitOf(kind);
			redisReturns(kind, 1, 59);
			dayReturns(kind, TODAY, dailyLimit);
			assertThatCode(() -> limiter.check(MEMBER, kind)).as(kind.name()).doesNotThrowAnyException();

			dayReturns(kind, TODAY, dailyLimit + 1);
			assertRateLimited(() -> limiter.check(MEMBER, kind), 60L);
		}
	}

	@Test
	void 자정까지_남은_초는_KST_기준이다() {
		// 10:00 KST면 14시간
		ZonedDateTime morning = ZonedDateTime.of(2026, 12, 13, 10, 0, 0, 0, TimeZones.KST);
		assertThat(WriteRateLimiter.secondsUntilMidnight(morning)).isEqualTo(14 * 3600L);
		// 자정 직전 1초
		assertThat(WriteRateLimiter.secondsUntilMidnight(morning.withHour(23).withMinute(59).withSecond(59)))
				.isEqualTo(1L);
		// 정확히 자정이면 하루
		assertThat(WriteRateLimiter.secondsUntilMidnight(morning.withHour(0))).isEqualTo(86_400L);
	}

	@Test
	@SuppressWarnings({"unchecked", "rawtypes"})
	void 하루_키의_날짜는_KST_날짜다() {
		// 2026-12-13 15:00 UTC = 2026-12-14 00:00 KST
		ZonedDateTime kstMidnight = ZonedDateTime.of(2026, 12, 14, 0, 0, 0, 0, TimeZones.KST);
		WriteRateLimiter atMidnight = new WriteRateLimiter(redis, defaults,
				Clock.fixed(kstMidnight.toInstant(), java.time.ZoneOffset.UTC));
		redisReturns(WriteKind.POST_CREATE, 1, 60);
		when(redis.execute(any(RedisScript.class), eq(List.of(WriteRateLimiter.dayKey(MEMBER, WriteKind.POST_CREATE,
				LocalDate.of(2026, 12, 14)))), eq(DAY_TTL))).thenReturn((List) List.of(51L, 100_000L));

		assertRateLimited(() -> atMidnight.check(MEMBER, WriteKind.POST_CREATE), 86_400L);
		assertThat(WriteRateLimiter.dayKey(MEMBER, WriteKind.POST_CREATE, LocalDate.of(2026, 12, 14)))
				.isEqualTo("ratelimit:write:day:post:20261214:7");
	}

	@Test
	void 일분_창에_막히면_하루_창은_세지_않는다() {
		redisReturns(WriteKind.CHAT_MESSAGE, 31, 20);

		assertRateLimited(() -> limiter.check(MEMBER, WriteKind.CHAT_MESSAGE), 20L);
		verifyDayNotCounted(WriteKind.CHAT_MESSAGE);
	}

	@Test
	void 일분_창을_통과해도_하루_창에_막히면_거부한다() {
		redisReturns(WriteKind.COMMENT_CREATE, 1, 60);
		dayReturns(WriteKind.COMMENT_CREATE, TODAY, 301);

		assertRateLimited(() -> limiter.check(MEMBER, WriteKind.COMMENT_CREATE), 60L);
	}

	@Test
	void 하루_상한이_없는_종류는_하루_창을_세지_않는다() {
		for (WriteKind kind : List.of(WriteKind.TEAM_CREATE, WriteKind.POST_UPDATE, WriteKind.CHAT_MESSAGE_EDIT)) {
			redisReturns(kind, 1, 60);
			assertThatCode(() -> limiter.check(MEMBER, kind)).doesNotThrowAnyException();
			verifyDayNotCounted(kind);
		}
	}

	@Test
	@SuppressWarnings({"unchecked", "rawtypes"})
	void 하루_창만_Redis를_못_읽으면_통과한다() {
		redisReturns(WriteKind.POST_CREATE, 1, 60);
		when(redis.execute(any(RedisScript.class),
				eq(List.of(WriteRateLimiter.dayKey(MEMBER, WriteKind.POST_CREATE, TODAY))), eq(DAY_TTL)))
				.thenThrow(new RedisConnectionFailureException("down"));

		assertThatCode(() -> limiter.check(MEMBER, WriteKind.POST_CREATE)).doesNotThrowAnyException();
	}

	// ----- 웹훅 -----

	@Test
	@SuppressWarnings({"unchecked", "rawtypes"})
	void 웹훅은_연결마다_60번째까지_받고_61번째는_거부한다() {
		when(redis.execute(any(RedisScript.class), eq(List.of("ratelimit:webhook:5")), eq("60")))
				.thenReturn((List) List.of(60L, 30L), (List) List.of(61L, 30L));

		assertThat(limiter.tryAcceptWebhook(5L)).isTrue();
		assertThat(limiter.tryAcceptWebhook(5L)).isFalse();
		assertThat(WriteRateLimiter.webhookKey(5L)).isEqualTo("ratelimit:webhook:5");
	}

}
