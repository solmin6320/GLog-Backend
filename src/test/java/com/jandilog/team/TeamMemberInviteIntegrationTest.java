package com.jandilog.team;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.jandilog.common.exception.ErrorCode;
import com.jandilog.team.dto.ReceivedInvitationResponse;
import com.jandilog.team.dto.SentInvitationResponse;
import com.jandilog.team.support.TeamGql;
import com.jandilog.team.support.TeamIntegrationTest;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;

// 팀원 누구나 아이디 초대 (기능명세서 2장, 2026-12-14 사용자 결정).
// 팀원(팀장 포함)·시스템 관리자가 githubLogin이나 memberId로 초대하고, 추방 1년 안 회원은 팀장·관리자만 초대한다.
// 철회는 팀장·관리자·보낸 본인. 보낸 팀원이 떠나면 그 사람이 그 팀으로 보낸 대기 초대는 지워진다
class TeamMemberInviteIntegrationTest extends TeamIntegrationTest {

	private static final String INVITE = """
			mutation($id: ID!, $login: String, $memberId: ID) {
			  inviteToTeam(teamId: $id, githubLogin: $login, memberId: $memberId) { id invitee { id } invitedBy { id } }
			}""";

	private GraphQlResponse inviteById(long actor, CreatedTeam team, String memberId) {
		Map<String, Object> variables = new HashMap<>();
		variables.put("id", Long.toString(team.id()));
		variables.put("memberId", memberId);
		return gql(actor, INVITE, variables);
	}

	private GraphQlResponse inviteById(long actor, CreatedTeam team, long memberId) {
		return inviteById(actor, team, Long.toString(memberId));
	}

	private long invitationIdOf(GraphQlResponse response) {
		assertGraphQlOk(response);
		return response.data().path("inviteToTeam").path("id").asLong();
	}

	private Long invitedByColumn(long invitationId) {
		return jdbc.queryForObject("select invited_by from team_invitation where id = ?", Long.class, invitationId);
	}

	private int invitationCount(long teamId) {
		Integer count = jdbc.queryForObject("select count(*) from team_invitation where team_id = ?", Integer.class,
				teamId);
		return count == null ? 0 : count;
	}

	// ----- 누가 초대하나 -----

	@Test
	void 팀원이_회원_id로_초대하면_보낸_사람이_그_팀원이다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long mate = joinedMember(team);
		long invitee = member();

		GraphQlResponse response = inviteById(mate, team, invitee);

		long invitationId = invitationIdOf(response);
		assertThat(response.data().path("inviteToTeam").path("invitee").path("id").asLong()).isEqualTo(invitee);
		assertThat(response.data().path("inviteToTeam").path("invitedBy").path("id").asLong()).isEqualTo(mate);
		assertThat(invitedByColumn(invitationId)).isEqualTo(mate);
		assertThat(allReceived(invitee)).singleElement().satisfies(r -> {
			assertThat(r.teamId()).isEqualTo(team.id());
			assertThat(r.invitedBy().id()).isEqualTo(mate);
		});
		// 팀장의 보낸 초대 목록에도 팀원이 보낸 초대가 보인다
		assertThat(allSent(leader, team.id())).extracting(SentInvitationResponse::id).containsExactly(invitationId);
	}

	@Test
	void 팀원은_GitHub_아이디로도_초대한다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long mate = joinedMember(team);
		long invitee = member();

		SentInvitationResponse sent = invitationService.invite(mate, team.id(), loginOf(invitee));

		assertThat(sent.invitedBy().id()).isEqualTo(mate);
		assertThat(invitationRows(team.id(), invitee)).extracting(r -> r.get("status")).containsExactly("PENDING");
	}

	@Test
	void 팀원이_아니면_초대할_수_없다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long outsider = member();
		long former = joinedMember(team);
		leaveService.leave(former, team.id());
		long invitee = member();

		assertGraphQlError(inviteById(outsider, team, invitee), ErrorCode.FORBIDDEN);
		assertGraphQlError(inviteById(former, team, invitee), ErrorCode.FORBIDDEN);
		assertApiError(() -> invitationService.invite(outsider, team.id(), loginOf(invitee)), ErrorCode.FORBIDDEN);

		assertThat(invitationCount(team.id())).isZero();
	}

	// ----- 입력 -----

	@Test
	void 아이디와_회원_id는_정확히_하나만_준다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long invitee = member();

		Map<String, Object> both = new HashMap<>();
		both.put("id", Long.toString(team.id()));
		both.put("login", loginOf(invitee));
		both.put("memberId", Long.toString(invitee));
		assertGraphQlError(gql(leader, INVITE, both), ErrorCode.INVALID_INPUT);

		assertGraphQlError(gql(leader, INVITE, Map.of("id", Long.toString(team.id()))), ErrorCode.INVALID_INPUT);

		Map<String, Object> explicitNulls = new HashMap<>();
		explicitNulls.put("id", Long.toString(team.id()));
		explicitNulls.put("login", null);
		explicitNulls.put("memberId", null);
		assertGraphQlError(gql(leader, INVITE, explicitNulls), ErrorCode.INVALID_INPUT);

		assertThat(invitationCount(team.id())).isZero();
	}

	@Test
	void 기존처럼_아이디만_보내는_호출도_된다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long invitee = member();

		GraphQlResponse response = gql(leader, TeamGql.INVITE,
				Map.of("id", Long.toString(team.id()), "login", loginOf(invitee)));

		assertGraphQlOk(response);
		assertThat(invitationRows(team.id(), invitee)).hasSize(1);
	}

	@Test
	void 없거나_ACTIVE가_아닌_회원_id는_초대받을_회원이_없다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long pending = pendingMember();
		long rejected = rejectedMember();

		assertGraphQlError(inviteById(leader, team, "abc"), ErrorCode.INVITEE_NOT_FOUND);
		assertGraphQlError(inviteById(leader, team, "987654321987"), ErrorCode.INVITEE_NOT_FOUND);
		assertGraphQlError(inviteById(leader, team, pending), ErrorCode.INVITEE_NOT_FOUND);
		assertGraphQlError(inviteById(leader, team, rejected), ErrorCode.INVITEE_NOT_FOUND);

		assertThat(invitationCount(team.id())).isZero();
	}

	@Test
	void 회원_id로도_이미_팀원이거나_대기_초대가_있으면_막는다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long mate = joinedMember(team);
		long invitee = member();
		invitationIdOf(inviteById(leader, team, invitee));

		assertGraphQlError(inviteById(leader, team, mate), ErrorCode.INVITEE_ALREADY_MEMBER);
		assertGraphQlError(inviteById(mate, team, leader), ErrorCode.INVITEE_ALREADY_MEMBER);
		assertGraphQlError(inviteById(mate, team, invitee), ErrorCode.INVITATION_DUPLICATE);

		assertThat(invitationRows(team.id(), invitee)).hasSize(1);
	}

	// ----- 추방 1년 안 -----

	@Test
	void 추방한_지_1년_안이면_팀원은_초대할_수_없고_팀장은_초대한다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long mate = joinedMember(team);
		long kicked = joinedMember(team);
		leaveService.kick(leader, team.id(), kicked);

		assertGraphQlError(inviteById(mate, team, kicked), ErrorCode.FORBIDDEN);
		assertApiError(() -> invitationService.invite(mate, team.id(), loginOf(kicked)), ErrorCode.FORBIDDEN);
		assertThat(invitationRows(team.id(), kicked)).isEmpty();

		long invitationId = invitationIdOf(inviteById(leader, team, kicked));
		assertThat(invitedByColumn(invitationId)).isEqualTo(leader);
	}

	@Test
	void 추방한_지_1년_안이어도_시스템_관리자는_초대한다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long kicked = joinedMember(team);
		leaveService.kick(leader, team.id(), kicked);
		long admin = adminMember();

		long invitationId = invitationIdOf(inviteById(admin, team, kicked));

		assertThat(invitedByColumn(invitationId)).isEqualTo(admin);
	}

	@Test
	void 차단_키가_만료되면_팀원도_다시_초대한다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long mate = joinedMember(team);
		long kicked = joinedMember(team);
		leaveService.kick(leader, team.id(), kicked);
		// 1년 TTL이 지난 것과 같다
		redis.delete(banKey(team.id(), kicked));

		invitationIdOf(inviteById(mate, team, kicked));
	}

	@Test
	void 다른_팀에서_추방된_회원은_이_팀_팀원이_초대한다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long mate = joinedMember(team);
		long otherLeader = member();
		CreatedTeam other = newTeam(otherLeader);
		long kicked = joinedMember(other);
		leaveService.kick(otherLeader, other.id(), kicked);

		invitationIdOf(inviteById(mate, team, kicked));
	}

	// ----- 철회 -----

	@Test
	void 팀장_관리자_보낸_본인은_철회하고_다른_팀원과_비소속은_못_한다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long sender = joinedMember(team);
		long bystander = joinedMember(team);
		long outsider = member();
		long admin = adminMember();
		long first = invitationIdOf(inviteById(sender, team, member()));
		long second = invitationIdOf(inviteById(sender, team, member()));
		long third = invitationIdOf(inviteById(sender, team, member()));
		long byLeader = invitationIdOf(inviteById(leader, team, member()));

		assertApiError(() -> invitationService.cancel(bystander, first), ErrorCode.FORBIDDEN);
		assertApiError(() -> invitationService.cancel(outsider, first), ErrorCode.FORBIDDEN);
		// 팀원은 팀장이 보낸 초대도 철회할 수 없다
		assertApiError(() -> invitationService.cancel(sender, byLeader), ErrorCode.FORBIDDEN);
		assertThat(invitationCount(team.id())).isEqualTo(4);

		assertGraphQlOk(gql(sender, TeamGql.CANCEL, Map.of("id", Long.toString(first))));
		invitationService.cancel(leader, second);
		invitationService.cancel(admin, third);

		assertThat(jdbc.queryForList("select id from team_invitation where team_id = ?", Long.class, team.id()))
				.containsExactly(byLeader);
	}

	@Test
	void 보낸_본인도_이미_응답한_초대는_철회할_수_없다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long sender = joinedMember(team);
		long invitee = member();
		long invitationId = invitationIdOf(inviteById(sender, team, invitee));
		invitationService.accept(invitee, invitationId);

		assertApiError(() -> invitationService.cancel(sender, invitationId), ErrorCode.NOT_FOUND);
	}

	// ----- 보낸 사람이 떠나면 -----

	@Test
	void 보낸_팀원이_탈퇴하면_그_팀으로_보낸_대기_초대만_지워진다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long sender = joinedMember(team);
		CreatedTeam other = newTeam(member());
		joinService.joinByCode(sender, other.inviteCode());
		long waiting = member();
		long accepter = member();
		long byLeaderTarget = member();
		long otherTeamTarget = member();
		long waitingInvitation = invitationIdOf(inviteById(sender, team, waiting));
		long acceptedInvitation = invitationIdOf(inviteById(sender, team, accepter));
		invitationService.accept(accepter, acceptedInvitation);
		long byLeader = invitationIdOf(inviteById(leader, team, byLeaderTarget));
		long otherTeamInvitation = invitationIdOf(inviteById(sender, other, otherTeamTarget));

		leaveService.leave(sender, team.id());

		assertThat(invitationRows(team.id(), waiting)).isEmpty();
		assertThat(allReceived(waiting)).isEmpty();
		assertApiError(() -> invitationService.accept(waiting, waitingInvitation), ErrorCode.NOT_FOUND);
		assertThat(invitationRows(team.id(), accepter)).extracting(r -> r.get("status")).containsExactly("ACCEPTED");
		assertThat(allReceived(byLeaderTarget)).extracting(ReceivedInvitationResponse::id).containsExactly(byLeader);
		assertThat(allReceived(otherTeamTarget)).extracting(ReceivedInvitationResponse::id)
				.containsExactly(otherTeamInvitation);
	}

	@Test
	void 보낸_팀원이_추방되면_그_팀으로_보낸_대기_초대가_지워진다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long sender = joinedMember(team);
		long waiting = member();
		long byLeaderTarget = member();
		invitationIdOf(inviteById(sender, team, waiting));
		long byLeader = invitationIdOf(inviteById(leader, team, byLeaderTarget));

		leaveService.kick(leader, team.id(), sender);

		assertThat(invitationRows(team.id(), waiting)).isEmpty();
		assertThat(allReceived(byLeaderTarget)).extracting(ReceivedInvitationResponse::id).containsExactly(byLeader);
	}

	@Test
	void 팀원이_아닌_관리자가_보낸_초대는_팀원이_떠나도_남는다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long mate = joinedMember(team);
		long admin = adminMember();
		long invitee = member();
		long invitationId = invitationIdOf(inviteById(admin, team, invitee));

		leaveService.leave(mate, team.id());

		assertThat(allReceived(invitee)).extracting(ReceivedInvitationResponse::id).containsExactly(invitationId);
	}

}
