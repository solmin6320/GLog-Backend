package com.jandilog.team;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.jandilog.common.exception.ErrorCode;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.service.MemberAdminService;
import com.jandilog.notification.domain.Notification;
import com.jandilog.notification.domain.NotificationType;
import com.jandilog.team.dto.TeamMemberResponse;
import com.jandilog.team.support.TeamIntegrationTest;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;

// 정지된 팀장의 자동 넘김과 정지 회원을 뺀 팀장 후보 (기능명세서 9장 '회원 관리', 2장 '팀장 위임', 2026-12-14)
class SuspendedLeaderHandoverIntegrationTest extends TeamIntegrationTest {

	private static final String TEAM_NEXT_LEADER = "query($id: ID!) { team(id: $id) { id nextLeader { id } } }";

	@Autowired
	private MemberAdminService adminService;

	private void setJoinedAt(long teamId, long memberId, LocalDateTime joinedAt) {
		jdbc.update("update team_member set joined_at = ? where team_id = ? and member_id = ? and left_at is null",
				joinedAt, teamId, memberId);
	}

	private long leaderOf(long teamId) {
		return ((Number) teamRow(teamId).get("leader_id")).longValue();
	}

	private void suspend(long adminId, long memberId) {
		adminService.suspend(adminId, Long.toString(memberId), "정지 사유");
	}

	private List<Long> leaderNotifiedTeams(long memberId) {
		return mongo.find(query(where("memberId").is(memberId)), Notification.class).stream()
				.filter(n -> n.getType() == NotificationType.TEAM_LEADER_ASSIGNED).map(Notification::getTeamId).toList();
	}

	private MemberStatus statusOf(long memberId) {
		return members.find(memberId).orElseThrow().status();
	}

	@Test
	void 정지된_팀장의_팀마다_가장_먼저_들어온_활성_팀원이_팀장이_되고_알림을_받는다() {
		long admin = adminMember();
		long leader = member();
		CreatedTeam first = newTeam(leader);
		CreatedTeam second = newTeam(leader);
		CreatedTeam alone = newTeam(leader);
		long a = joinedMember(first);
		long b = joinedMember(first);
		setJoinedAt(first.id(), a, LocalDateTime.of(2026, 3, 2, 9, 0));
		setJoinedAt(first.id(), b, LocalDateTime.of(2026, 3, 1, 9, 0));
		long c = joinedMember(second);

		suspend(admin, leader);

		assertThat(leaderOf(first.id())).isEqualTo(b);
		assertThat(leaderOf(second.id())).isEqualTo(c);
		// 넘길 사람이 없는 팀은 그대로 두고 시스템 관리자가 관리한다
		assertThat(leaderOf(alone.id())).isEqualTo(leader);
		assertThat(leaderNotifiedTeams(b)).containsExactly(first.id());
		assertThat(leaderNotifiedTeams(c)).containsExactly(second.id());
		assertThat(leaderNotifiedTeams(a)).isEmpty();
		assertThat(leaderNotifiedTeams(leader)).isEmpty();
		// 정지된 회원도 팀 소속은 그대로다
		assertThat(isActiveMember(first.id(), leader)).isTrue();
		assertThat(isActiveMember(alone.id(), leader)).isTrue();
		assertThat(allMembers(b, first.id())).extracting(TeamMemberResponse::id).contains(leader);
	}

	@Test
	void 먼저_들어온_팀원이_정지돼_있으면_건너뛰고_모두_정지면_팀장은_그대로다() {
		long admin = adminMember();
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long earliest = joinedMember(team);
		long next = joinedMember(team);
		setJoinedAt(team.id(), earliest, LocalDateTime.of(2026, 3, 1, 9, 0));
		setJoinedAt(team.id(), next, LocalDateTime.of(2026, 3, 2, 9, 0));
		long otherLeader = member();
		CreatedTeam allSuspended = newTeam(otherLeader);
		long onlyMember = joinedMember(allSuspended);
		suspend(admin, earliest);
		suspend(admin, onlyMember);

		suspend(admin, leader);
		suspend(admin, otherLeader);

		assertThat(leaderOf(team.id())).isEqualTo(next);
		assertThat(leaderOf(allSuspended.id())).isEqualTo(otherLeader);
		assertThat(leaderNotifiedTeams(earliest)).isEmpty();
		assertThat(leaderNotifiedTeams(onlyMember)).isEmpty();
	}

	@Test
	void 정지를_풀어도_팀장_자리는_되돌리지_않는다() {
		long admin = adminMember();
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long successor = joinedMember(team);
		suspend(admin, leader);

		adminService.unsuspend(admin, Long.toString(leader));

		assertThat(statusOf(leader)).isEqualTo(MemberStatus.ACTIVE);
		assertThat(leaderOf(team.id())).isEqualTo(successor);
		assertThat(isActiveMember(team.id(), leader)).isTrue();
	}

	@Test
	void 정지된_팀원에게는_직접_위임할_수_없고_팀장이_나가면_건너뛴다() {
		long admin = adminMember();
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long suspended = joinedMember(team);
		long active = joinedMember(team);
		setJoinedAt(team.id(), suspended, LocalDateTime.of(2026, 3, 1, 9, 0));
		setJoinedAt(team.id(), active, LocalDateTime.of(2026, 3, 2, 9, 0));
		suspend(admin, suspended);

		assertApiError(() -> leaveService.transferLeadership(leader, team.id(), suspended),
				ErrorCode.TEAM_MEMBER_NOT_FOUND);
		assertThat(leaderOf(team.id())).isEqualTo(leader);

		GraphQlResponse next = gql(leader, TEAM_NEXT_LEADER, Map.of("id", Long.toString(team.id())));
		assertThat(next.hasErrors()).as(next.rawBody()).isFalse();
		assertThat(next.data().path("team").path("nextLeader").path("id").asLong()).isEqualTo(active);

		leaveService.leave(leader, team.id());

		assertThat(leaderOf(team.id())).isEqualTo(active);
	}

	@Test
	void 팀장과_다음_후보를_동시에_정지해도_교착_없이_활성_팀원에게_넘어간다() throws Exception {
		long admin1 = adminMember();
		long admin2 = adminMember();
		long leader = member();
		CreatedTeam team = newTeam(leader);
		CreatedTeam other = newTeam(leader);
		long candidate = joinedMember(team);
		long last = joinedMember(team);
		inviteAndAccept(leader, other, candidate);
		long otherLast = joinedMember(other);
		setJoinedAt(team.id(), candidate, LocalDateTime.of(2026, 3, 1, 9, 0));
		setJoinedAt(team.id(), last, LocalDateTime.of(2026, 3, 2, 9, 0));
		setJoinedAt(other.id(), candidate, LocalDateTime.of(2026, 3, 1, 9, 0));
		setJoinedAt(other.id(), otherLast, LocalDateTime.of(2026, 3, 2, 9, 0));

		CyclicBarrier start = new CyclicBarrier(2);
		CompletableFuture<Void> first = CompletableFuture.runAsync(() -> {
			await(start);
			suspend(admin1, leader);
		});
		CompletableFuture<Void> second = CompletableFuture.runAsync(() -> {
			await(start);
			suspend(admin2, candidate);
		});
		CompletableFuture.allOf(first, second).get(30, TimeUnit.SECONDS);

		assertThat(statusOf(leader)).isEqualTo(MemberStatus.SUSPENDED);
		assertThat(statusOf(candidate)).isEqualTo(MemberStatus.SUSPENDED);
		assertThat(leaderOf(team.id())).isEqualTo(last);
		assertThat(leaderOf(other.id())).isEqualTo(otherLast);
	}

	private static void await(CyclicBarrier barrier) {
		try {
			barrier.await(10, TimeUnit.SECONDS);
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

}
