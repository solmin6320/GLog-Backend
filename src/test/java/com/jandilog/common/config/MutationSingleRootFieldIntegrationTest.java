package com.jandilog.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;

import com.jandilog.chat.domain.ChatMessage;
import com.jandilog.chat.support.ChatIntegrationTest;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;

// Mutation은 요청 하나에 루트 필드 하나만 받는다. 별칭·조각으로 묶으면 하나도 실행하지 않고 INVALID_INPUT.
// Query는 지금처럼 묶을 수 있다 (2026-12-12 사용자 결정, A-01)
class MutationSingleRootFieldIntegrationTest extends ChatIntegrationTest {

	private long leader;
	private CreatedTeam team;
	private long channelId;
	private Map<String, Object> variables;

	@BeforeEach
	void setUpTeam() {
		leader = member();
		team = chatTeam(leader);
		channelId = defaultChannel(leader, team);
		variables = Map.of("ch", Long.toString(channelId), "c", "변수 재사용 본문");
	}

	private long messagesInChannel() {
		return mongo.count(Query.query(Criteria.where("channelId").is(channelId)), ChatMessage.class);
	}

	private void assertRejected(GraphQlResponse response) {
		assertGraphQlError(response, ErrorCode.INVALID_INPUT);
		assertThat(response.dataIsNull()).isTrue();
	}

	@Test
	void 같은_변수를_쓰는_별칭_두_개는_하나도_실행하지_않는다() {
		GraphQlResponse response = gql(leader, """
				mutation($ch: ID!, $c: String!) {
				  a1: sendChatMessage(channelId: $ch, content: $c) { id }
				  a2: sendChatMessage(channelId: $ch, content: $c) { id }
				}""", variables);

		assertRejected(response);
		assertThat(messagesInChannel()).isZero();
	}

	@Test
	void 서로_다른_Mutation을_묶어도_막는다() {
		GraphQlResponse response = gql(leader, """
				mutation($ch: ID!, $c: String!) {
				  sendChatMessage(channelId: $ch, content: $c) { id }
				  createTeam(input: { name: "묶음팀" }) { inviteCode }
				}""", variables);

		assertRejected(response);
		assertThat(messagesInChannel()).isZero();
		assertThat(count("select count(*) from team where leader_id = ?", leader)).isEqualTo(1);
	}

	@Test
	void 조각으로_숨겨_묶어도_막는다() {
		GraphQlResponse response = gql(leader, """
				mutation($ch: ID!, $c: String!) { ...Two }
				fragment Two on Mutation {
				  a1: sendChatMessage(channelId: $ch, content: $c) { id }
				  ... on Mutation { a2: sendChatMessage(channelId: $ch, content: $c) { id } }
				}""", variables);

		assertRejected(response);
		assertThat(messagesInChannel()).isZero();
	}

	@Test
	void 루트에_타입_이름을_붙여도_두_개로_센다() {
		GraphQlResponse response = gql(leader, """
				mutation($ch: ID!, $c: String!) {
				  __typename
				  sendChatMessage(channelId: $ch, content: $c) { id }
				}""", variables);

		assertRejected(response);
		assertThat(messagesInChannel()).isZero();
	}

	@Test
	void 별칭_하나는_그대로_실행한다() {
		GraphQlResponse response = gql(leader, """
				mutation($ch: ID!, $c: String!) { only: sendChatMessage(channelId: $ch, content: $c) { id } }""",
				variables);

		assertGraphQlOk(response);
		assertThat(response.data().path("only").path("id").asString()).isNotBlank();
		assertThat(messagesInChannel()).isEqualTo(1);
	}

	@Test
	void skip으로_하나만_남으면_실행한다() {
		GraphQlResponse response = gql(leader, """
				mutation($ch: ID!, $c: String!) {
				  a1: sendChatMessage(channelId: $ch, content: $c) { id }
				  a2: sendChatMessage(channelId: $ch, content: $c) @skip(if: true) { id }
				}""", variables);

		assertGraphQlOk(response);
		assertThat(messagesInChannel()).isEqualTo(1);
	}

	@Test
	void Query는_별칭으로_묶어도_된다() {
		GraphQlResponse response = gql(leader, """
				query($team: ID!) {
				  a: me { id }
				  b: me { id }
				  channels: teamChannels(teamId: $team) { id }
				  unread: unreadNotificationCount
				}""", Map.of("team", Long.toString(team.id())));

		assertGraphQlOk(response);
		assertThat(response.data().path("a").path("id").asLong()).isEqualTo(leader);
		assertThat(response.data().path("b").path("id").asLong()).isEqualTo(leader);
		assertThat(response.data().path("channels")).hasSize(1);
	}

}
