package com.jandilog.team;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.graphql.execution.GraphQlSource;

import com.jandilog.chat.github.service.TeamRepoLinkService;
import com.jandilog.team.support.TeamIntegrationTest;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;

import graphql.schema.GraphQLFieldDefinition;
import graphql.schema.GraphQLNonNull;
import graphql.schema.GraphQLObjectType;
import graphql.schema.GraphQLScalarType;

// 프론트 요청(2026-12-14): Team.repoLinkLimit와 RATE_LIMITED retryAfterSeconds 범위 설명
class TeamRepoLinkLimitSchemaIntegrationTest extends TeamIntegrationTest {

	private static final String TEAM_LIMIT = "query($id: ID!) { team(id: $id) { id repoLinkLimit } }";
	private static final String MY_TEAMS_LIMIT = "{ myTeams { id repoLinkLimit } }";

	@Autowired
	private GraphQlSource graphQlSource;

	private int limitOf(GraphQlResponse response, String path) {
		assertGraphQlOk(response);
		return response.data().path(path).path("repoLinkLimit").asInt(-1);
	}

	@Test
	void repoLinkLimit는_팀장_팀원_시스템_관리자_모두에게_레포_연결_상한과_같다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long teammate = joinedMember(team);
		long admin = adminMember();
		Map<String, Object> vars = Map.of("id", Long.toString(team.id()));

		assertThat(limitOf(gql(leader, TEAM_LIMIT, vars), "team")).isEqualTo(TeamRepoLinkService.LINK_LIMIT);
		assertThat(limitOf(gql(teammate, TEAM_LIMIT, vars), "team")).isEqualTo(TeamRepoLinkService.LINK_LIMIT);
		assertThat(limitOf(gql(admin, TEAM_LIMIT, vars), "team")).isEqualTo(TeamRepoLinkService.LINK_LIMIT);
		assertThat(TeamRepoLinkService.LINK_LIMIT).isEqualTo(20);
	}

	@Test
	void repoLinkLimit는_내_팀_목록에서도_팀마다_같은_값이다() {
		long me = member();
		newTeam(me);
		newTeam(me);

		GraphQlResponse response = gql(me, MY_TEAMS_LIMIT, Map.of());

		assertGraphQlOk(response);
		assertThat(response.data().path("myTeams")).hasSize(2)
				.allSatisfy(t -> assertThat(t.path("repoLinkLimit").asInt()).isEqualTo(TeamRepoLinkService.LINK_LIMIT));
	}

	@Test
	void repoLinkLimit는_스키마에서_Int_필수다() {
		GraphQLObjectType team = graphQlSource.schema().getObjectType("Team");
		GraphQLFieldDefinition field = team.getFieldDefinition("repoLinkLimit");

		assertThat(field).isNotNull();
		assertThat(field.getType()).isInstanceOf(GraphQLNonNull.class);
		assertThat(((GraphQLScalarType) ((GraphQLNonNull) field.getType()).getWrappedType()).getName()).isEqualTo("Int");
	}

	@Test
	void RATE_LIMITED의_retryAfterSeconds_범위가_Mutation_설명에_있다() {
		String description = graphQlSource.schema().getMutationType().getDescription();

		assertThat(description).contains("RATE_LIMITED", "retryAfterSeconds", "1~60", "KST 자정", "86400");
	}

	@Test
	void nextLeader는_스키마에서_선택_값이다() {
		GraphQLFieldDefinition field = graphQlSource.schema().getObjectType("Team").getFieldDefinition("nextLeader");

		assertThat(field).isNotNull();
		assertThat(field.getType()).isNotInstanceOf(GraphQLNonNull.class);
	}

}
