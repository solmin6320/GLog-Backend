package com.jandilog.team;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

import com.jandilog.common.exception.ErrorCode;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.service.MemberAdminService;
import com.jandilog.team.domain.Team;
import com.jandilog.team.service.TeamLeaderSuccession;
import com.jandilog.team.support.TeamIntegrationTest;

// 정지가 팀 행을 잠근 뒤 회원 행을 잠그기 전마다 공모자가 다른 팀의 팀장을 넘겨 정지를 늦추려는 경우 (보안 점검 PR #127 L-2)
class SuspendLeadershipRaceIntegrationTest extends TeamIntegrationTest {

	private static final int TEAMS = 5;

	@Autowired
	private MemberAdminService adminService;
	@MockitoSpyBean
	private TeamLeaderSuccession successionBean;

	private TeamLeaderSuccession successionSpy;
	private long admin;
	private long target;
	private long accomplice;
	private final List<CreatedTeam> teams = new ArrayList<>();
	private final Deque<CreatedTeam> notYetDelegated = new ArrayDeque<>();

	@BeforeEach
	void setUpDelegationsDuringSuspend() {
		// 트랜잭션 프록시 안쪽의 스파이에 직접 건다
		successionSpy = AopTestUtils.getUltimateTargetObject(successionBean);
		admin = adminMember();
		target = member();
		accomplice = member();
		for (int i = 0; i < TEAMS; i++) {
			CreatedTeam team = newTeam(accomplice);
			joinService.joinByCode(target, team.inviteCode());
			teams.add(team);
		}
		notYetDelegated.addAll(teams);
		doAnswer(invocation -> {
			CreatedTeam next = notYetDelegated.poll();
			if (next != null) {
				CompletableFuture.runAsync(() -> leaveService.transferLeadership(accomplice, next.id(), target))
						.get(10, TimeUnit.SECONDS);
			}
			return invocation.callRealMethod();
		}).when(successionSpy).successorsOf(any());
	}

	private void suspend() {
		adminService.suspend(admin, Long.toString(target), "정지 사유");
	}

	private long leaderOf(CreatedTeam team) {
		return ((Number) teamRow(team.id()).get("leader_id")).longValue();
	}

	private void assertSuspendedOnce() {
		assertThat(members.find(target).orElseThrow().status()).isEqualTo(MemberStatus.SUSPENDED);
		assertThat(count("select count(*) from member_suspension where member_id = ? and released_at is null", target))
				.isEqualTo(1);
		assertThat(count("select count(*) from admin_action_log where action = 'SUSPEND_MEMBER' and target_id = ?",
				Long.toString(target))).isEqualTo(1);
	}

	private long count(String sql, Object arg) {
		Long count = jdbc.queryForObject(sql, Long.class, arg);
		return count == null ? 0 : count;
	}

	@Test
	void 시도할_때마다_팀장을_새로_위임받아도_정지되고_위임받은_팀은_모두_넘어간다() {
		suspend();

		assertSuspendedOnce();
		// 실제로 여러 번 어긋났는지 확인
		assertThat(notYetDelegated).hasSizeLessThanOrEqualTo(TEAMS - 2);
		assertThat(teams).allSatisfy(team -> assertThat(leaderOf(team)).isEqualTo(accomplice));
		assertApiError(() -> leaveService.transferLeadership(accomplice, teams.get(0).id(), target),
				ErrorCode.TEAM_MEMBER_NOT_FOUND);
		notYetDelegated.clear();
		assertApiError(this::suspend, ErrorCode.CONFLICT);
	}

	@Test
	void 정지를_먼저_커밋한_뒤_한_팀의_넘김이_실패해도_정지와_나머지_넘김은_남는다() {
		long failedTeam = teams.get(0).id();
		doAnswer(invocation -> {
			Team team = invocation.getArgument(0);
			long newLeader = invocation.getArgument(1);
			if (team.getId() == failedTeam && newLeader == accomplice) {
				throw new IllegalStateException("넘김 실패");
			}
			return invocation.callRealMethod();
		}).when(successionSpy).assign(any(), anyLong());

		suspend();

		assertSuspendedOnce();
		assertThat(leaderOf(teams.get(0))).isEqualTo(target);
		assertThat(leaderOf(teams.get(1))).isEqualTo(accomplice);
		// 남은 팀은 시스템 관리자가 직접 위임한다
		doAnswer(invocation -> invocation.callRealMethod()).when(successionSpy).assign(any(), anyLong());
		leaveService.transferLeadership(admin, failedTeam, accomplice);
		assertThat(leaderOf(teams.get(0))).isEqualTo(accomplice);
	}

	@Test
	void 한_트랜잭션으로_처리되는_보통_정지는_넘김이_실패하면_정지도_되돌아간다() {
		notYetDelegated.clear();
		CreatedTeam team = teams.get(0);
		leaveService.transferLeadership(accomplice, team.id(), target);
		doThrow(new IllegalStateException("넘김 실패")).when(successionSpy).assign(any(), anyLong());

		assertThatThrownBy(this::suspend).isInstanceOf(IllegalStateException.class);

		assertThat(members.find(target).orElseThrow().status()).isEqualTo(MemberStatus.ACTIVE);
		assertThat(leaderOf(team)).isEqualTo(target);
		assertThat(count("select count(*) from member_suspension where member_id = ?", target)).isZero();
	}

}
