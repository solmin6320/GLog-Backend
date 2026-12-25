package com.jandilog.team;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.notification.domain.Notification;
import com.jandilog.notification.domain.NotificationType;
import com.jandilog.notification.service.NotificationService;
import com.jandilog.team.dto.SentInvitationResponse;
import com.jandilog.team.support.TeamGql;
import com.jandilog.team.support.TeamIntegrationTest;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;

// 팀장 나가기 자동 넘김, Team.nextLeader, '팀장이 됐어요' 알림 (기능명세서 2장 '팀 나가기'·'팀장 위임', 2026-12-14)
class TeamLeaderLeaveIntegrationTest extends TeamIntegrationTest {

	private static final LocalDate WEEK_1 = LocalDate.of(2026, 9, 7);
	private static final String TEAM_NEXT_LEADER = "query($id: ID!) { team(id: $id) { id isLeader nextLeader { id githubLogin } } }";
	private static final String MY_TEAMS_NEXT_LEADER = "{ myTeams { id nextLeader { id } } }";
	private static final String MY_NOTIFICATIONS = """
			{ myNotifications { items { type accessible teamId teamName channelId channelName messageId parentId
			  actor { id } preview read } } }""";

	// 지금 소속 행의 참가 시각을 바꾼다
	private void setJoinedAt(long teamId, long memberId, LocalDateTime joinedAt) {
		jdbc.update("update team_member set joined_at = ? where team_id = ? and member_id = ? and left_at is null",
				joinedAt, teamId, memberId);
	}

	private long leaderOf(long teamId) {
		return ((Number) teamRow(teamId).get("leader_id")).longValue();
	}

	private List<Notification> notificationsOf(long memberId) {
		return mongo.find(query(where("memberId").is(memberId)), Notification.class);
	}

	private List<Notification> leaderNotificationsOf(long memberId) {
		return notificationsOf(memberId).stream()
				.filter(n -> n.getType() == NotificationType.TEAM_LEADER_ASSIGNED).toList();
	}

	private void assertOneLeaderNotification(long memberId, long teamId) {
		List<Notification> notifications = leaderNotificationsOf(memberId);
		assertThat(notifications).hasSize(1);
		Notification n = notifications.get(0);
		assertThat(n.getTeamId()).isEqualTo(teamId);
		assertThat(n.getChannelId()).isNull();
		assertThat(n.getMessageId()).isNull();
		assertThat(n.getActorId()).isNull();
		assertThat(n.getPreview()).isEqualTo(NotificationService.TEAM_LEADER_ASSIGNED_PREVIEW);
		assertThat(n.getReadAt()).isNull();
	}

	// ----- 자동 넘김 순서 -----

	@Test
	void 팀장이_나가면_참가_시각이_가장_빠른_팀원에게_팀장이_넘어간다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long early = joinedMember(team);
		long earliest = joinedMember(team);
		setJoinedAt(team.id(), early, LocalDateTime.of(2026, 3, 2, 9, 0));
		setJoinedAt(team.id(), earliest, LocalDateTime.of(2026, 3, 1, 9, 0));

		leaveService.leave(leader, team.id());

		assertThat(leaderOf(team.id())).isEqualTo(earliest);
		assertThat(isActiveMember(team.id(), leader)).isFalse();
		assertThat(membershipRows(team.id(), leader).get(0).get("leave_type")).isEqualTo("SELF");
		assertThat(activeMemberCount(team.id())).isEqualTo(2);
		assertThat(teamService.get(earliest, team.id()).isLeader()).isTrue();
	}

	@Test
	void 참가_시각이_같으면_회원_id가_작은_팀원에게_넘어간다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long smaller = joinedMember(team);
		long larger = joinedMember(team);
		assertThat(smaller).isLessThan(larger);
		LocalDateTime same = LocalDateTime.of(2026, 3, 1, 9, 0);
		setJoinedAt(team.id(), larger, same);
		setJoinedAt(team.id(), smaller, same);

		leaveService.leave(leader, team.id());

		assertThat(leaderOf(team.id())).isEqualTo(smaller);
	}

	@Test
	void 나갔다_다시_들어온_팀원은_다시_들어온_시각으로_줄을_선다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long rejoined = joinedMember(team);
		long stayed = joinedMember(team);
		setJoinedAt(team.id(), rejoined, LocalDateTime.of(2026, 1, 1, 9, 0));
		setJoinedAt(team.id(), stayed, LocalDateTime.of(2026, 2, 1, 9, 0));
		leaveService.leave(rejoined, team.id());
		joinService.joinByCode(rejoined, team.inviteCode());
		setJoinedAt(team.id(), rejoined, LocalDateTime.of(2026, 3, 1, 9, 0));

		leaveService.leave(leader, team.id());

		assertThat(leaderOf(team.id())).isEqualTo(stayed);
	}

	@Test
	void 넘겨받은_팀장이_다시_나가면_그다음_팀원에게_넘어간다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long first = joinedMember(team);
		long second = joinedMember(team);
		setJoinedAt(team.id(), first, LocalDateTime.of(2026, 3, 1, 9, 0));
		setJoinedAt(team.id(), second, LocalDateTime.of(2026, 3, 2, 9, 0));

		leaveService.leave(leader, team.id());
		leaveService.leave(first, team.id());

		assertThat(leaderOf(team.id())).isEqualTo(second);
		assertApiError(() -> leaveService.leave(second, team.id()), ErrorCode.LEADER_LAST_MEMBER);
		assertThat(isActiveMember(team.id(), second)).isTrue();
	}

	// ----- 혼자 남은 팀장 -----

	@Test
	void 혼자_남은_팀장은_LEADER_LAST_MEMBER이고_아무것도_바뀌지_않는다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long left = joinedMember(team);
		leaveService.leave(left, team.id());

		assertApiError(() -> leaveService.leave(leader, team.id()), ErrorCode.LEADER_LAST_MEMBER);

		assertThat(leaderOf(team.id())).isEqualTo(leader);
		assertThat(isActiveMember(team.id(), leader)).isTrue();
		assertThat(teamRow(team.id()).get("deleted_at")).isNull();
		assertThat(leaderNotificationsOf(left)).isEmpty();
	}

	// ----- 나가는 처리는 일반 팀원과 같다 -----

	@Test
	void 자동_넘김으로_나간_팀장의_경고는_남고_보낸_대기_초대는_닫힌다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long successor = joinedMember(team);
		long invitee = member();
		long otherInvitee = member();
		SentInvitationResponse byLeader = invitationService.invite(leader, team.id(), loginOf(invitee));
		invitationService.invite(successor, team.id(), loginOf(otherInvitee));
		long warningId = warnings.warning(leader, WEEK_1, team.id());

		leaveService.leave(leader, team.id());

		assertThat(leaderOf(team.id())).isEqualTo(successor);
		// 나간 팀장이 보낸 대기 초대는 지워지고, 남은 팀원이 보낸 초대는 그대로다
		assertThat(invitationRows(team.id(), invitee)).isEmpty();
		assertThat(invitationRows(team.id(), otherInvitee)).hasSize(1);
		assertThat(allSent(successor, team.id())).extracting(SentInvitationResponse::id)
				.doesNotContain(byLeader.id());
		// 자진 탈퇴라 경고와 팀 카테고리는 그대로다
		assertThat(warnings.warning(warningId).alive()).isTrue();
		assertThat(warnings.category(warningId, team.id()).removed()).isFalse();
		// 차단 키도 없다
		assertThat(redis.hasKey(banKey(team.id(), leader))).isFalse();
	}

	@Test
	void leaveTeam은_GraphQL에서도_팀장을_넘기고_true를_돌려준다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long successor = joinedMember(team);

		GraphQlResponse left = gql(leader, TeamGql.LEAVE, Map.of("teamId", Long.toString(team.id())));

		assertGraphQlOk(left);
		assertThat(left.data().path("leaveTeam").asBoolean()).isTrue();
		assertThat(leaderOf(team.id())).isEqualTo(successor);
		assertGraphQlError(gql(successor, TeamGql.LEAVE, Map.of("teamId", Long.toString(team.id()))),
				ErrorCode.LEADER_LAST_MEMBER);
	}

	// ----- nextLeader -----

	@Test
	void nextLeader는_그_팀의_팀장과_시스템_관리자에게만_보인다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long first = joinedMember(team);
		long second = joinedMember(team);
		setJoinedAt(team.id(), first, LocalDateTime.of(2026, 3, 1, 9, 0));
		setJoinedAt(team.id(), second, LocalDateTime.of(2026, 3, 2, 9, 0));
		long admin = adminMember();
		long adminTeammate = adminMember();
		joinService.joinByCode(adminTeammate, team.inviteCode());
		Map<String, Object> vars = Map.of("id", Long.toString(team.id()));

		JsonNode byLeader = ok(gql(leader, TEAM_NEXT_LEADER, vars)).path("team").path("nextLeader");
		JsonNode byMember = ok(gql(second, TEAM_NEXT_LEADER, vars)).path("team").path("nextLeader");
		JsonNode byAdmin = ok(gql(admin, TEAM_NEXT_LEADER, vars)).path("team").path("nextLeader");
		JsonNode byAdminTeammate = ok(gql(adminTeammate, TEAM_NEXT_LEADER, vars)).path("team").path("nextLeader");

		assertThat(byLeader.path("id").asString()).isEqualTo(Long.toString(first));
		assertThat(byLeader.path("githubLogin").asString()).isEqualTo(loginOf(first));
		assertThat(byMember.isNull()).isTrue();
		assertThat(byAdmin.path("id").asString()).isEqualTo(Long.toString(first));
		assertThat(byAdminTeammate.path("id").asString()).isEqualTo(Long.toString(first));
	}

	@Test
	void nextLeader는_넘겨받을_사람이_없으면_null이다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);

		JsonNode next = ok(gql(leader, TEAM_NEXT_LEADER, Map.of("id", Long.toString(team.id())))).path("team")
				.path("nextLeader");

		assertThat(next.isNull()).isTrue();
	}

	@Test
	void nextLeader는_실제로_나갔을_때_넘겨받는_사람과_같다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long a = joinedMember(team);
		long b = joinedMember(team);
		setJoinedAt(team.id(), a, LocalDateTime.of(2026, 3, 2, 9, 0));
		setJoinedAt(team.id(), b, LocalDateTime.of(2026, 3, 1, 9, 0));
		String shown = ok(gql(leader, TEAM_NEXT_LEADER, Map.of("id", Long.toString(team.id())))).path("team")
				.path("nextLeader").path("id").asString();

		leaveService.leave(leader, team.id());

		assertThat(shown).isEqualTo(Long.toString(b));
		assertThat(leaderOf(team.id())).isEqualTo(b);
	}

	@Test
	void 내_팀_목록에서는_내가_팀장인_팀만_nextLeader가_채워진다() {
		long me = member();
		CreatedTeam mine = newTeam(me);
		long successor = joinedMember(mine);
		CreatedTeam lonely = newTeam(me);
		long otherLeader = member();
		CreatedTeam others = newTeam(otherLeader);
		joinService.joinByCode(me, others.inviteCode());
		CreatedTeam mine2 = newTeam(me);
		long successor2 = joinedMember(mine2);

		JsonNode teams = ok(gql(me, MY_TEAMS_NEXT_LEADER, Map.of())).path("myTeams");

		Map<String, JsonNode> byId = new java.util.HashMap<>();
		teams.forEach(t -> byId.put(t.path("id").asString(), t.path("nextLeader")));
		assertThat(byId.get(Long.toString(mine.id())).path("id").asString()).isEqualTo(Long.toString(successor));
		assertThat(byId.get(Long.toString(mine2.id())).path("id").asString()).isEqualTo(Long.toString(successor2));
		assertThat(byId.get(Long.toString(lonely.id())).isNull()).isTrue();
		assertThat(byId.get(Long.toString(others.id())).isNull()).isTrue();
	}

	@Test
	void 위임하고_받은_팀_응답에서는_이전_팀장에게_nextLeader가_보이지_않는다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long successor = joinedMember(team);
		joinedMember(team);

		JsonNode transferred = ok(gql(leader, "mutation($teamId: ID!, $newLeaderId: ID!) { "
				+ "transferTeamLeadership(teamId: $teamId, newLeaderId: $newLeaderId) { isLeader nextLeader { id } } }",
				Map.of("teamId", Long.toString(team.id()), "newLeaderId", Long.toString(successor))))
				.path("transferTeamLeadership");

		assertThat(transferred.path("isLeader").asBoolean()).isFalse();
		assertThat(transferred.path("nextLeader").isNull()).isTrue();
	}

	// ----- '팀장이 됐어요' 알림 -----

	@Test
	void 자동으로_넘겨받은_사람에게만_팀장_알림이_간다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long successor = joinedMember(team);
		long other = joinedMember(team);
		setJoinedAt(team.id(), successor, LocalDateTime.of(2026, 3, 1, 9, 0));
		setJoinedAt(team.id(), other, LocalDateTime.of(2026, 3, 2, 9, 0));

		leaveService.leave(leader, team.id());

		assertOneLeaderNotification(successor, team.id());
		assertThat(leaderNotificationsOf(other)).isEmpty();
		assertThat(leaderNotificationsOf(leader)).isEmpty();
	}

	@Test
	void 직접_위임받은_사람에게_팀장_알림이_간다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long successor = joinedMember(team);
		long other = joinedMember(team);

		leaveService.transferLeadership(leader, team.id(), successor);

		assertOneLeaderNotification(successor, team.id());
		assertThat(leaderNotificationsOf(other)).isEmpty();
		assertThat(leaderNotificationsOf(leader)).isEmpty();
	}

	@Test
	void 관리자가_위임해도_받은_사람에게_팀장_알림이_간다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long successor = joinedMember(team);
		long admin = adminMember();

		leaveService.transferLeadership(admin, team.id(), successor);

		assertOneLeaderNotification(successor, team.id());
		assertThat(leaderNotificationsOf(leader)).isEmpty();
		assertThat(leaderNotificationsOf(admin)).isEmpty();
	}

	@Test
	void 위임이_실패하면_팀장_알림이_없다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long teammate = joinedMember(team);
		long outsider = member();

		assertApiError(() -> leaveService.transferLeadership(teammate, team.id(), teammate), ErrorCode.FORBIDDEN);
		assertApiError(() -> leaveService.transferLeadership(leader, team.id(), outsider),
				ErrorCode.TEAM_MEMBER_NOT_FOUND);

		assertThat(leaderNotificationsOf(teammate)).isEmpty();
		assertThat(leaderNotificationsOf(outsider)).isEmpty();
	}

	@Test
	void 팀장_알림은_알림_목록과_안_읽은_수에_나온다() {
		long leader = member();
		CreatedTeam team = newTeam(leader, "알림팀" + System.nanoTime() % 100000, null, false);
		long successor = joinedMember(team);

		leaveService.leave(leader, team.id());

		JsonNode items = ok(gql(successor, MY_NOTIFICATIONS, Map.of())).path("myNotifications").path("items");
		assertThat(items).hasSize(1);
		JsonNode item = items.get(0);
		assertThat(item.path("type").asString()).isEqualTo("TEAM_LEADER_ASSIGNED");
		assertThat(item.path("accessible").asBoolean()).isTrue();
		assertThat(item.path("teamId").asString()).isEqualTo(Long.toString(team.id()));
		assertThat(item.path("teamName").asString()).isEqualTo(teamRow(team.id()).get("name"));
		assertThat(item.path("channelId").isNull()).isTrue();
		assertThat(item.path("channelName").isNull()).isTrue();
		assertThat(item.path("messageId").isNull()).isTrue();
		assertThat(item.path("parentId").isNull()).isTrue();
		assertThat(item.path("actor").isNull()).isTrue();
		assertThat(item.path("preview").asString()).isEqualTo("팀장이 됐어요");
		assertThat(item.path("read").asBoolean()).isFalse();
		assertThat(ok(gql(successor, "{ unreadNotificationCount }", Map.of())).path("unreadNotificationCount").asInt())
				.isEqualTo(1);
	}

	@Test
	void 팀장_알림을_받은_뒤_팀을_나가면_볼_수_없는_알림이_되고_읽음으로_바뀐다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long successor = joinedMember(team);
		joinedMember(team);
		leaveService.transferLeadership(leader, team.id(), successor);

		leaveService.leave(successor, team.id());

		JsonNode item = ok(gql(successor, MY_NOTIFICATIONS, Map.of())).path("myNotifications").path("items").get(0);
		assertThat(item.path("type").asString()).isEqualTo("TEAM_LEADER_ASSIGNED");
		assertThat(item.path("accessible").asBoolean()).isFalse();
		assertThat(item.path("teamId").isNull()).isTrue();
		assertThat(item.path("read").asBoolean()).isTrue();
	}

	private JsonNode ok(GraphQlResponse response) {
		assertGraphQlOk(response);
		return response.data();
	}

}
