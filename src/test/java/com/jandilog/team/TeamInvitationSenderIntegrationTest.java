package com.jandilog.team;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import com.jandilog.team.dto.SentInvitationResponse;
import com.jandilog.team.support.TeamIntegrationTest;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;

// Q-20 (2026-12-10): 아이디 초대에 보낸 사람(invited_by)을 저장하고 invitedBy로 보여준다.
// 기존 inviter(그 팀의 현재 팀장)는 프론트가 옮길 때까지 그대로 두고, 보낸 사람이 없는 예전 초대는 현재 팀장으로 보여준다
class TeamInvitationSenderIntegrationTest extends TeamIntegrationTest {

	private static final String RECEIVED = "query { receivedTeamInvitations { items { id inviter { id } invitedBy { id nickname githubLogin } } } }";
	private static final String SENT = "query($id: ID!) { sentTeamInvitations(teamId: $id) { items { id invitedBy { id } } } }";
	private static final String INVITE = "mutation($id: ID!, $login: String!) { inviteToTeam(teamId: $id, githubLogin: $login) { id invitedBy { id } } }";

	private Long invitedByColumn(long invitationId) {
		return jdbc.queryForObject("select invited_by from team_invitation where id = ?", Long.class, invitationId);
	}

	private SentInvitationResponse invite(long actor, CreatedTeam team, long invitee) {
		return invitationService.invite(actor, team.id(), loginOf(invitee));
	}

	@Test
	void 팀장이_보낸_초대는_보낸_사람이_팀장으로_저장되고_받은_초대와_보낸_초대에_보인다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long invitee = member();

		SentInvitationResponse sent = invite(leader, team, invitee);

		assertThat(invitedByColumn(sent.id())).isEqualTo(leader);
		assertThat(sent.invitedBy().id()).isEqualTo(leader);
		assertThat(allSent(leader, team.id())).extracting(s -> s.invitedBy().id()).containsExactly(leader);
		assertThat(allReceived(invitee)).singleElement().satisfies(r -> {
			assertThat(r.inviter().id()).isEqualTo(leader);
			assertThat(r.invitedBy().id()).isEqualTo(leader);
		});
	}

	@Test
	void 시스템_관리자가_보낸_초대는_보낸_사람이_관리자이고_inviter는_지금의_팀장이다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long admin = adminMember();
		long invitee = member();

		SentInvitationResponse sent = invite(admin, team, invitee);

		assertThat(invitedByColumn(sent.id())).isEqualTo(admin);
		assertThat(sent.invitedBy().id()).isEqualTo(admin);
		// 팀장이 보는 보낸 초대 목록에도 실제로 보낸 관리자가 보인다
		assertThat(allSent(leader, team.id())).extracting(s -> s.invitedBy().id()).containsExactly(admin);
		assertThat(allReceived(invitee)).singleElement().satisfies(r -> {
			assertThat(r.inviter().id()).isEqualTo(leader);
			assertThat(r.invitedBy().id()).isEqualTo(admin);
		});
	}

	@Test
	void 보낸_사람이_없는_예전_초대는_지금의_팀장으로_보이고_팀장이_바뀌면_새_팀장을_따른다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long successor = joinedMember(team);
		long invitee = member();
		SentInvitationResponse sent = invite(leader, team, invitee);
		jdbc.update("update team_invitation set invited_by = null where id = ?", sent.id());

		assertThat(allReceived(invitee)).extracting(r -> r.invitedBy().id()).containsExactly(leader);
		assertThat(allSent(leader, team.id())).extracting(s -> s.invitedBy().id()).containsExactly(leader);

		leaveService.transferLeadership(leader, team.id(), successor);

		assertThat(allReceived(invitee)).extracting(r -> r.invitedBy().id()).containsExactly(successor);
		assertThat(allSent(successor, team.id())).extracting(s -> s.invitedBy().id()).containsExactly(successor);
	}

	@Test
	void 팀장을_넘겨도_저장된_보낸_사람은_바뀌지_않고_inviter만_새_팀장이_된다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long successor = joinedMember(team);
		long invitee = member();
		invite(leader, team, invitee);

		leaveService.transferLeadership(leader, team.id(), successor);

		assertThat(allReceived(invitee)).singleElement().satisfies(r -> {
			assertThat(r.inviter().id()).isEqualTo(successor);
			assertThat(r.invitedBy().id()).isEqualTo(leader);
		});
	}

	@Test
	void GraphQL_응답에_invitedBy가_담긴다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long admin = adminMember();
		long invitee = member();

		GraphQlResponse invited = gql(admin, INVITE, Map.of("id", Long.toString(team.id()), "login", loginOf(invitee)));
		assertGraphQlOk(invited);
		assertThat(invited.data().path("inviteToTeam").path("invitedBy").path("id").asString())
				.isEqualTo(Long.toString(admin));

		GraphQlResponse received = gql(invitee, RECEIVED);
		assertGraphQlOk(received);
		JsonNode item = received.data().path("receivedTeamInvitations").path("items").get(0);
		assertThat(item.path("inviter").path("id").asString()).isEqualTo(Long.toString(leader));
		assertThat(item.path("invitedBy").path("id").asString()).isEqualTo(Long.toString(admin));
		assertThat(item.path("invitedBy").path("githubLogin").asString()).isEqualTo(loginOf(admin));

		GraphQlResponse sent = gql(leader, SENT, Map.of("id", Long.toString(team.id())));
		assertGraphQlOk(sent);
		assertThat(sent.data().path("sentTeamInvitations").path("items").get(0).path("invitedBy").path("id").asString())
				.isEqualTo(Long.toString(admin));
	}

}
