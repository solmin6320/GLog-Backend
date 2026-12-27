package com.jandilog.common.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import com.jandilog.chat.attachment.support.ChatAttachmentTestConfig;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.team.support.TeamIntegrationTest;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;

// 팀 이미지 업로드 주소 회원별 1분 10번 · 하루 30번 (2026-12-27 사용자 결정)
@TestPropertySource(properties = {
		"jandilog.write-limit.team-image-upload=10",
		"jandilog.write-limit.daily.team-image-upload=30" })
@Import(ChatAttachmentTestConfig.class)
class TeamImageUploadRateLimitIntegrationTest extends TeamIntegrationTest {

	private static final String CREATE = """
			mutation($id: ID!) { createTeamImageUpload(teamId: $id, contentType: "image/png", size: 10) { uploadId } }""";

	@Test
	void 일분에_10번_하루에_30번까지_발급한다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		Map<String, Object> variables = Map.of("id", Long.toString(team.id()));
		String minuteKey = WriteRateLimiter.key(leader, WriteKind.TEAM_IMAGE_UPLOAD);
		try {
			for (int round = 0; round < 3; round++) {
				for (int i = 0; i < 10; i++) {
					assertGraphQlOk(gql(leader, CREATE, variables));
				}
				if (round == 0) {
					assertRateLimited(gql(leader, CREATE, variables), 60);
				}
				redis.delete(minuteKey);
			}
			assertRateLimited(gql(leader, CREATE, variables), 86_400);
			assertThat(jdbc.queryForObject("select count(*) from team_image_upload where team_id = ?", Integer.class,
					team.id())).isEqualTo(30);
		}
		finally {
			Set<String> keys = redis.keys(WriteRateLimiter.KEY_PREFIX + "*" + WriteKind.TEAM_IMAGE_UPLOAD.keyName()
					+ ":*" + leader);
			redis.delete(keys);
		}
	}

	private static void assertRateLimited(GraphQlResponse response, long max) {
		assertThat(response.errorCode()).as(response.rawBody()).isEqualTo(ErrorCode.RATE_LIMITED.name());
		assertThat(response.body().path("errors").path(0).path("extensions").path("retryAfterSeconds").asLong())
				.isBetween(1L, max);
	}

}
