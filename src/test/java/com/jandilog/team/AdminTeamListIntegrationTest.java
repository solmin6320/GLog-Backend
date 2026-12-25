package com.jandilog.team;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.team.support.TeamIntegrationTest;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;

// Q-18 (2026-12-10): 관리자 전체 팀 목록(살아 있는 팀, 최근 만든 순 커서 20개)과 팀 현황판의 팀 이름·소개·공개 여부.
// 목록은 DB의 모든 팀을 보므로 이 시험의 팀이 맨 앞에 오도록 시계를 먼 미래로 고정한다
class AdminTeamListIntegrationTest extends TeamIntegrationTest {

	private static final LocalDateTime NOW = LocalDateTime.of(2099, 3, 4, 10, 0);
	private static final String LIST = """
			query($after: String) {
			  adminTeams(after: $after) {
			    nextCursor
			    items { id name leader { id githubLogin } memberCount isPublic createdAt }
			  }
			}
			""";
	private static final String BOARD = """
			query($id: ID!) { teamBoard(teamId: $id) { teamName teamDescription teamIsPublic weekStart } }
			""";

	@BeforeEach
	void fixClock() {
		clock.fixAt(NOW.atZone(ZoneId.of("Asia/Seoul")).toInstant());
	}

	@AfterEach
	void resetClock() {
		clock.reset();
	}

	private JsonNode page(long viewer, String after) {
		Map<String, Object> variables = new java.util.HashMap<>();
		variables.put("after", after);
		GraphQlResponse response = gql(viewer, LIST, variables);
		assertGraphQlOk(response);
		return response.data().path("adminTeams");
	}

	private static List<Long> ids(JsonNode page) {
		List<Long> ids = new ArrayList<>();
		page.path("items").forEach(item -> ids.add(item.path("id").asLong()));
		return ids;
	}

	@Test
	void 관리자는_살아_있는_팀을_최근_만든_순으로_보고_비공개_팀도_실제_이름이다() {
		long admin = adminMember();
		long leaderA = member();
		CreatedTeam older = newTeam(leaderA, "공개팀", "소개", true);
		joinedMember(older);
		clock.fixAt(NOW.plusMinutes(1).atZone(ZoneId.of("Asia/Seoul")).toInstant());
		long leaderB = member();
		CreatedTeam newer = newTeam(leaderB, "비공개팀", null, false);
		long leaderC = member();
		CreatedTeam deleted = newTeam(leaderC, "지울팀", null, true);
		leaveService.delete(leaderC, deleted.id());

		JsonNode first = page(admin, null);

		List<Long> ids = ids(first);
		assertThat(ids).doesNotContain(deleted.id());
		assertThat(ids.subList(0, 2)).containsExactly(newer.id(), older.id());
		JsonNode privateTeam = first.path("items").get(0);
		assertThat(privateTeam.path("name").asString()).isEqualTo("비공개팀");
		assertThat(privateTeam.path("isPublic").asBoolean()).isFalse();
		assertThat(privateTeam.path("leader").path("id").asLong()).isEqualTo(leaderB);
		assertThat(privateTeam.path("memberCount").asInt()).isEqualTo(1);
		assertThat(privateTeam.path("createdAt").asString()).isEqualTo("2099-03-04T10:01:00");
		JsonNode publicTeam = first.path("items").get(1);
		assertThat(publicTeam.path("name").asString()).isEqualTo("공개팀");
		assertThat(publicTeam.path("isPublic").asBoolean()).isTrue();
		assertThat(publicTeam.path("memberCount").asInt()).isEqualTo(2);
		assertThat(publicTeam.path("leader").path("githubLogin").asString()).isEqualTo(loginOf(leaderA));
	}

	@Test
	void 커서로_20개씩_넘기고_같은_시각이면_id_역순이다() {
		long admin = adminMember();
		List<Long> created = new ArrayList<>();
		for (int i = 0; i < 21; i++) {
			created.add(newTeam(member(), "페이지" + i, null, true).id());
		}
		List<Long> expected = new ArrayList<>(created);
		expected.sort(java.util.Comparator.reverseOrder());

		JsonNode first = page(admin, null);
		assertThat(ids(first)).containsExactlyElementsOf(expected.subList(0, 20));
		assertThat(first.path("nextCursor").isNull()).isFalse();

		JsonNode second = page(admin, first.path("nextCursor").asString());
		assertThat(ids(second).get(0)).isEqualTo(expected.get(20));
	}

	@Test
	void 관리자가_아니면_전체_팀_목록을_볼_수_없고_잘못된_커서는_입력_오류다() {
		long leader = member();
		newTeam(leader);

		assertGraphQlError(gql(leader, LIST), ErrorCode.FORBIDDEN);
		assertGraphQlError(gql(adminMember(), LIST, Map.of("after", "깨진커서")), ErrorCode.INVALID_INPUT);
	}

	@Test
	void 팀_현황판에_팀_이름_소개_공개_여부가_담기고_팀원이_아닌_관리자도_같은_값을_본다() {
		long leader = member();
		CreatedTeam team = newTeam(leader, "현황팀", "우리 팀 소개", false);
		long admin = adminMember();

		for (long viewer : new long[] { leader, admin }) {
			GraphQlResponse board = gql(viewer, BOARD, Map.of("id", Long.toString(team.id())));
			assertGraphQlOk(board);
			JsonNode data = board.data().path("teamBoard");
			assertThat(data.path("teamName").asString()).isEqualTo("현황팀");
			assertThat(data.path("teamDescription").asString()).isEqualTo("우리 팀 소개");
			assertThat(data.path("teamIsPublic").asBoolean()).isFalse();
		}

		CreatedTeam noDescription = newTeam(member(), "소개없음", null, true);
		GraphQlResponse board = gql(admin, BOARD, Map.of("id", Long.toString(noDescription.id())));
		assertGraphQlOk(board);
		assertThat(board.data().path("teamBoard").path("teamDescription").isNull()).isTrue();
		assertThat(board.data().path("teamBoard").path("teamIsPublic").asBoolean()).isTrue();
	}

}
