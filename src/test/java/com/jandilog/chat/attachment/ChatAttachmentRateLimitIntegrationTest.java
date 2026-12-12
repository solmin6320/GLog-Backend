package com.jandilog.chat.attachment;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import com.fasterxml.jackson.databind.JsonNode;
import com.jandilog.chat.attachment.support.ChatAttachmentIntegrationTest;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.ratelimit.WriteKind;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;

// 채팅 이미지 업로드 주소 발급은 회원별 1분 20번까지 (2026-12-12 사용자 결정).
// 쓰기 제한은 리졸버보다 먼저 돌아서 보내지 않은 업로드 20개 상한보다 먼저 걸린다
@TestPropertySource(properties = "jandilog.write-limit.chat-attachment-upload=20")
class ChatAttachmentRateLimitIntegrationTest extends ChatAttachmentIntegrationTest {

	private static final String CREATE_UPLOAD = """
			mutation($channelId: ID!) {
			  createChatAttachmentUpload(channelId: $channelId, contentType: "image/png", size: 10) { attachmentId }
			}""";

	@Test
	void 업로드_주소는_20번째까지_받고_21번째는_RATE_LIMITED() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		Map<String, Object> variables = Map.of("channelId", Long.toString(defaultChannel(leader, team)));
		for (int i = 1; i <= 20; i++) {
			assertGraphQlOk(gql(leader, CREATE_UPLOAD, variables));
		}

		GraphQlResponse limited = gql(leader, CREATE_UPLOAD, variables);

		assertGraphQlError(limited, ErrorCode.RATE_LIMITED);
		assertThat(limited.dataIsNull()).isTrue();
		JsonNode retryAfter = limited.body().path("errors").path(0).path("extensions").path("retryAfterSeconds");
		assertThat(retryAfter.asLong()).isBetween(1L, 60L);
		// 막힌 요청은 하루 총량에 잡히지 않는다
		assertThat(quotaUsed(leader)).isEqualTo(20 * 10);

		// 창이 끝나면 쓰기 제한은 풀리고, 그다음은 보내지 않은 업로드 상한이 막는다
		redis.delete("ratelimit:write:" + WriteKind.CHAT_ATTACHMENT_UPLOAD.keyName() + ":" + leader);
		assertGraphQlError(gql(leader, CREATE_UPLOAD, variables), ErrorCode.CHAT_ATTACHMENT_PENDING_LIMIT_EXCEEDED);
	}

	@Test
	void 업로드_주소_제한은_채팅_보내기_제한과_따로_센다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long channelId = defaultChannel(leader, team);
		for (int i = 1; i <= 20; i++) {
			assertGraphQlOk(gql(leader, CREATE_UPLOAD, Map.of("channelId", Long.toString(channelId))));
		}

		assertGraphQlOk(gql(leader, """
				mutation($channelId: ID!) { sendChatMessage(channelId: $channelId, content: "글은 돼요") { id } }""",
				Map.of("channelId", Long.toString(channelId))));
	}

}
