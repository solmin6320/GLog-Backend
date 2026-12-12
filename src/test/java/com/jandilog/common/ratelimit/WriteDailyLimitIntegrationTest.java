package com.jandilog.common.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.ZonedDateTime;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.test.context.TestPropertySource;

import com.fasterxml.jackson.databind.JsonNode;
import com.jandilog.chat.domain.ChatMessage;
import com.jandilog.chat.support.ChatIntegrationTest;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.time.TimeZones;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;

// 회원별 하루(KST) 쓰기 상한 (2026-12-13 사용자 결정, P-01). 경계를 보려고 상한을 작게 둔다.
// 하루 상한을 넘으면 RATE_LIMITED + 다음 자정까지 남은 초. 1분 창과 둘 다 통과해야 쓴다
@TestPropertySource(properties = {
		"jandilog.write-limit.chat-message=100",
		"jandilog.write-limit.daily.chat-message=3",
		"jandilog.write-limit.post-create=2",
		"jandilog.write-limit.daily.post-create=3" })
class WriteDailyLimitIntegrationTest extends ChatIntegrationTest {

	private static final String SEND = """
			mutation($channelId: ID!, $content: String!) { sendChatMessage(channelId: $channelId, content: $content) { id } }""";
	private static final String CREATE_POST = "mutation($input: CreatePostInput!) { createPost(input: $input) { id } }";

	private long leader;
	private CreatedTeam team;
	private long channelId;

	@BeforeEach
	void setUpTeam() {
		leader = member();
		team = chatTeam(leader);
		channelId = defaultChannel(leader, team);
	}

	private GraphQlResponse sendGql(String content) {
		return gql(leader, SEND, Map.of("channelId", Long.toString(channelId), "content", content));
	}

	private GraphQlResponse createPost(int n) {
		return gql(leader, CREATE_POST, Map.of("input", Map.of("type", "DEVLOG", "title", "글 " + n, "sections",
				Map.of("did", "한 일", "learned", "배운 점"))));
	}

	private static long untilMidnight() {
		return WriteRateLimiter.secondsUntilMidnight(ZonedDateTime.now(TimeZones.KST));
	}

	private long retryAfter(GraphQlResponse response) {
		assertGraphQlError(response, ErrorCode.RATE_LIMITED);
		assertThat(response.dataIsNull()).isTrue();
		JsonNode retryAfter = response.body().path("errors").path(0).path("extensions").path("retryAfterSeconds");
		assertThat(retryAfter.isNumber()).as(response.rawBody()).isTrue();
		return retryAfter.asLong();
	}

	// 다음 자정까지 남은 초. 요청 앞뒤 시각 사이에 있어야 한다
	private void assertUntilMidnight(java.util.function.Supplier<GraphQlResponse> call) {
		long before = untilMidnight();
		long retryAfter = retryAfter(call.get());
		long after = untilMidnight();
		assertThat(retryAfter).isBetween(after, before);
	}

	private String dayKey(WriteKind kind) {
		return WriteRateLimiter.dayKey(leader, kind, ZonedDateTime.now(TimeZones.KST).toLocalDate());
	}

	private long messagesInChannel() {
		return mongo.count(Query.query(Criteria.where("channelId").is(channelId)), ChatMessage.class);
	}

	@Test
	void 채팅은_하루_3번째까지_보내고_4번째는_자정까지_막는다() {
		for (int i = 1; i <= 3; i++) {
			assertGraphQlOk(sendGql("메시지 " + i));
		}

		assertUntilMidnight(() -> sendGql("4번째"));
		assertThat(messagesInChannel()).isEqualTo(3);
		// 날짜가 키에 들어 있고 이틀 뒤 지운다
		assertThat(redis.getExpire(dayKey(WriteKind.CHAT_MESSAGE))).isBetween(86_400L, 172_800L);
	}

	@Test
	void 일분_창과_하루_창을_둘_다_통과해야_쓴다() {
		assertGraphQlOk(createPost(1));
		assertGraphQlOk(createPost(2));

		// 1분 창에 막히면 1분 안의 남은 초. 하루 횟수에는 넣지 않는다
		long minuteRetry = retryAfter(createPost(3));
		assertThat(minuteRetry).isBetween(1L, 60L);
		assertThat(redis.opsForValue().get(dayKey(WriteKind.POST_CREATE))).isEqualTo("2");

		// 1분 창이 끝난 것과 같다
		redis.delete(WriteRateLimiter.key(leader, WriteKind.POST_CREATE));
		assertGraphQlOk(createPost(3));

		// 1분 창은 남았지만 하루 창에 막힌다. 이 요청은 1분 횟수에 든다
		assertUntilMidnight(() -> createPost(4));
		assertThat(redis.opsForValue().get(WriteRateLimiter.key(leader, WriteKind.POST_CREATE))).isEqualTo("2");
		assertThat(count("select count(*) from post_index where author_id = ?", leader)).isEqualTo(3);

		// 1분 창이 다시 끝나도 그날은 막힌다
		redis.delete(WriteRateLimiter.key(leader, WriteKind.POST_CREATE));
		assertUntilMidnight(() -> createPost(5));
	}

	@Test
	void 하루_창은_회원마다_따로_센다() {
		for (int i = 1; i <= 3; i++) {
			assertGraphQlOk(sendGql("메시지 " + i));
		}
		assertUntilMidnight(() -> sendGql("4번째"));

		long other = joinedMember(team);
		assertGraphQlOk(gql(other, SEND, Map.of("channelId", Long.toString(channelId), "content", "다른 회원")));
	}

}
