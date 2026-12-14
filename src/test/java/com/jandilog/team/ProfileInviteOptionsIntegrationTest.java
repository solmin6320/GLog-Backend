package com.jandilog.team;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.jandilog.team.support.TeamIntegrationTest;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;

// 남의 프로필 [팀에 초대] · [초대 취소] (기능명세서 8장, 2026-12-14 사용자 결정).
// 내 팀마다 하나, 이미 팀원인 팀은 빼고, 추방 1년 안이면 내가 팀장인 팀만. invited는 누가 보냈든, myInvitationId는 내가 보냈을 때만
class ProfileInviteOptionsIntegrationTest extends TeamIntegrationTest {

	private static final String OPTIONS = """
			query($id: ID!) { profile(memberId: $id) { isMine inviteOptions { teamId teamName invited myInvitationId } } }""";

	private record Option(long teamId, String teamName, boolean invited, Long myInvitationId) {
	}

	private GraphQlResponse optionsResponse(long viewer, long target) {
		GraphQlResponse response = gql(viewer, OPTIONS, Map.of("id", Long.toString(target)));
		assertGraphQlOk(response);
		return response;
	}

	private List<Option> options(long viewer, long target) {
		JsonNode nodes = optionsResponse(viewer, target).data().path("profile").path("inviteOptions");
		assertThat(nodes.isArray()).as(nodes.toString()).isTrue();
		List<Option> result = new ArrayList<>();
		for (JsonNode node : nodes) {
			JsonNode mine = node.path("myInvitationId");
			result.add(new Option(node.path("teamId").asLong(), node.path("teamName").asText(),
					node.path("invited").asBoolean(), mine.isNull() ? null : mine.asLong()));
		}
		return result;
	}

	@Test
	void 내_프로필이면_null이다() {
		long me = member();
		newTeam(me);

		JsonNode profile = optionsResponse(me, me).data().path("profile");

		assertThat(profile.path("isMine").asBoolean()).isTrue();
		assertThat(profile.path("inviteOptions").isNull()).isTrue();
	}

	@Test
	void 팀이_없으면_빈_목록이다() {
		long viewer = member();
		long target = member();

		assertThat(options(viewer, target)).isEmpty();
	}

	@Test
	void 내_팀을_참가한_순서로_주고_그_회원이_이미_팀원인_팀은_뺀다() {
		long viewer = member();
		long target = member();
		CreatedTeam led = newTeam(viewer);
		CreatedTeam privateTeam = newTeam(member(), "비공개" + members.tag(), null, false);
		joinService.joinByCode(viewer, privateTeam.inviteCode());
		CreatedTeam shared = newTeam(member());
		joinService.joinByCode(viewer, shared.inviteCode());
		joinService.joinByCode(target, shared.inviteCode());
		// 내가 나간 팀과 삭제된 팀은 내 팀이 아니다
		CreatedTeam left = newTeam(member());
		joinService.joinByCode(viewer, left.inviteCode());
		leaveService.leave(viewer, left.id());
		long deletedLeader = member();
		CreatedTeam deleted = newTeam(deletedLeader);
		joinService.joinByCode(viewer, deleted.inviteCode());
		leaveService.delete(deletedLeader, deleted.id());

		assertThat(options(viewer, target)).extracting(Option::teamId).containsExactly(led.id(), privateTeam.id());
		// 비공개 팀도 실제 이름
		assertThat(options(viewer, target).get(1).teamName()).isEqualTo("비공개" + members.tag());
		assertThat(options(viewer, target)).allSatisfy(o -> {
			assertThat(o.invited()).isFalse();
			assertThat(o.myInvitationId()).isNull();
		});
	}

	@Test
	void 대기_초대가_있으면_invited이고_내가_보냈을_때만_초대_id를_준다() {
		long viewer = member();
		long target = member();
		CreatedTeam led = newTeam(viewer);
		long otherLeader = member();
		CreatedTeam joined = newTeam(otherLeader);
		joinService.joinByCode(viewer, joined.inviteCode());
		CreatedTeam byMe = newTeam(member());
		joinService.joinByCode(viewer, byMe.inviteCode());

		long mine = invitationService.invite(viewer, led.id(), loginOf(target)).id();
		invitationService.invite(otherLeader, joined.id(), loginOf(target));
		long mineAsMember = invitationService.invite(viewer, byMe.id(), loginOf(target)).id();

		assertThat(options(viewer, target)).containsExactly(
				new Option(led.id(), nameOf(led), true, mine),
				new Option(joined.id(), nameOf(joined), true, null),
				new Option(byMe.id(), nameOf(byMe), true, mineAsMember));
	}

	@Test
	void 응답한_초대는_invited가_아니다() {
		long viewer = member();
		long target = member();
		CreatedTeam led = newTeam(viewer);
		long invitationId = invitationService.invite(viewer, led.id(), loginOf(target)).id();
		invitationService.decline(target, invitationId);

		assertThat(options(viewer, target)).containsExactly(new Option(led.id(), nameOf(led), false, null));
	}

	@Test
	void 보낸_사람이_저장되지_않은_예전_초대는_현재_팀장이_보낸_것으로_본다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long mate = joinedMember(team);
		long target = member();
		long invitationId = invitationService.invite(mate, team.id(), loginOf(target)).id();
		jdbc.update("update team_invitation set invited_by = null where id = ?", invitationId);

		assertThat(options(leader, target)).containsExactly(new Option(team.id(), nameOf(team), true, invitationId));
		assertThat(options(mate, target)).containsExactly(new Option(team.id(), nameOf(team), true, null));
	}

	@Test
	void 추방한_지_1년_안이면_내가_그_팀_팀장일_때만_넣는다() {
		long viewer = member();
		long target = member();
		CreatedTeam led = newTeam(viewer);
		joinService.joinByCode(target, led.inviteCode());
		leaveService.kick(viewer, led.id(), target);
		long otherLeader = member();
		CreatedTeam joined = newTeam(otherLeader);
		joinService.joinByCode(viewer, joined.inviteCode());
		joinService.joinByCode(target, joined.inviteCode());
		leaveService.kick(otherLeader, joined.id(), target);
		long admin = adminMember();
		joinService.joinByCode(admin, joined.inviteCode());

		assertThat(options(viewer, target)).extracting(Option::teamId).containsExactly(led.id());
		// 시스템 관리자도 자기 팀에서는 팀장일 때만
		assertThat(options(admin, target)).isEmpty();
		assertThat(options(otherLeader, target)).extracting(Option::teamId).containsExactly(joined.id());

		// 차단 키가 만료되면 팀원에게도 나온다
		redis.delete(banKey(joined.id(), target));
		assertThat(options(viewer, target)).extracting(Option::teamId).containsExactly(led.id(), joined.id());
	}

	@Test
	void 팀원이_아닌_관리자에게는_소속_팀만_나온다() {
		long leader = member();
		newTeam(leader);
		long admin = adminMember();
		long target = member();

		assertThat(options(admin, target)).isEmpty();
	}

	private String nameOf(CreatedTeam team) {
		return (String) teamRow(team.id()).get("name");
	}

}
