package com.jandilog.team;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.JsonNode;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.team.support.TeamGql;
import com.jandilog.team.support.TeamIntegrationTest;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;

// 팀 이름·설명 수정 (기능명세서 2장, 2026-12-26 사용자 결정). 보낸 값만 바뀌고 글자 규칙은 팀 만들기와 같다
class TeamInfoUpdateIntegrationTest extends TeamIntegrationTest {

	private long leader;
	private long mate;
	private CreatedTeam team;

	@BeforeEach
	void setUpTeam() {
		leader = member();
		mate = member();
		team = newTeam(leader, "원래 이름", "원래 설명", true);
		joinService.joinByCode(mate, team.inviteCode());
	}

	private GraphQlResponse update(long memberId, Map<String, Object> input) {
		return gql(memberId, TeamGql.UPDATE, Map.of("id", Long.toString(team.id()), "input", input));
	}

	private void assertTeam(String name, String description, boolean isPublic) {
		Map<String, Object> row = teamRow(team.id());
		assertThat(row.get("name")).isEqualTo(name);
		assertThat(row.get("description")).isEqualTo(description);
		assertThat(row.get("is_public")).isEqualTo(isPublic);
	}

	@Test
	void 팀장은_이름과_설명을_바꾸고_앞뒤_빈_칸은_빠진다() {
		GraphQlResponse response = update(leader, Map.of("name", "  새 이름 ", "description", " 새 설명 "));

		assertGraphQlOk(response);
		JsonNode updated = response.data().path("updateTeam");
		assertThat(updated.path("name").asString()).isEqualTo("새 이름");
		assertThat(updated.path("description").asString()).isEqualTo("새 설명");
		assertTeam("새 이름", "새 설명", true);
	}

	@Test
	void 보내지_않은_값과_null은_그대로_두고_빈_설명은_지운다() {
		assertGraphQlOk(update(leader, Map.of("isPublic", false)));
		assertTeam("원래 이름", "원래 설명", false);

		assertGraphQlOk(update(leader, Map.of("name", "이름만")));
		assertTeam("이름만", "원래 설명", false);

		Map<String, Object> nulls = new HashMap<>();
		nulls.put("name", null);
		nulls.put("description", null);
		nulls.put("isPublic", null);
		assertGraphQlOk(update(leader, nulls));
		assertTeam("이름만", "원래 설명", false);

		assertGraphQlOk(update(leader, Map.of("description", "")));
		assertTeam("이름만", null, false);
	}

	@ParameterizedTest
	@ValueSource(strings = {"", "   ", "\u200B"})
	void 이름은_비울_수_없다(String name) {
		assertGraphQlError(update(leader, Map.of("name", name, "description", "바뀌면 안 됨")), ErrorCode.TEAM_NAME_REQUIRED);
		assertTeam("원래 이름", "원래 설명", true);
	}

	@Test
	void 길이는_팀_만들기와_같다() {
		assertGraphQlOk(update(leader, Map.of("name", "가".repeat(20), "description", "나".repeat(100))));
		assertGraphQlError(update(leader, Map.of("name", "가".repeat(21))), ErrorCode.INVALID_INPUT);
		assertGraphQlError(update(leader, Map.of("description", "나".repeat(101))), ErrorCode.INVALID_INPUT);
		assertTeam("가".repeat(20), "나".repeat(100), true);
	}

	@Test
	void 팀원과_비소속은_바꿀_수_없고_시스템_관리자는_바꾼다() {
		assertGraphQlError(update(mate, Map.of("name", "팀원이")), ErrorCode.FORBIDDEN);
		assertGraphQlError(update(member(), Map.of("description", "남이")), ErrorCode.FORBIDDEN);
		assertTeam("원래 이름", "원래 설명", true);

		assertGraphQlOk(update(adminMember(), Map.of("name", "관리자가")));
		assertTeam("관리자가", "원래 설명", true);
	}

}
