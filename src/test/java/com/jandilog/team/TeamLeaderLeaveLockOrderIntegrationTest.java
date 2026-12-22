package com.jandilog.team;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.jandilog.team.support.TeamIntegrationTest;
import com.jandilog.warning.repository.MemberLockRepository;

// 팀장 나가기의 후보 잠금과 회원 전체를 id 오름차순으로 잠그는 면제 기간 등록이 겹치는 경우 (보안 점검 PR #127 L-3)
class TeamLeaderLeaveLockOrderIntegrationTest extends TeamIntegrationTest {

	@Autowired
	private PlatformTransactionManager transactionManager;
	@Autowired
	private MemberLockRepository memberLockRepository;

	private void setJoinedAt(long teamId, long memberId, LocalDateTime joinedAt) {
		jdbc.update("update team_member set joined_at = ? where team_id = ? and member_id = ? and left_at is null",
				joinedAt, teamId, memberId);
	}

	private void awaitLockWaiters(int expected) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (System.nanoTime() < deadline) {
			Integer waiting = jdbc.queryForObject(
					"select count(*) from pg_stat_activity where datname = current_database() and wait_event_type = 'Lock'",
					Integer.class);
			if (waiting != null && waiting >= expected) {
				return;
			}
			Thread.sleep(20);
		}
		throw new AssertionError("락을 기다리는 작업이 " + expected + "개가 되지 않아요");
	}

	@Test
	void 첫_후보가_정지되는_순간_회원을_id_순으로_잠그는_작업과_겹쳐도_교착하지_않는다() throws Exception {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long smallId = joinedMember(team);
		long bigId = joinedMember(team);
		assertThat(smallId).isLessThan(bigId);
		// 먼저 들어온 후보의 id가 더 크다
		setJoinedAt(team.id(), bigId, LocalDateTime.of(2026, 3, 1, 9, 0));
		setJoinedAt(team.id(), smallId, LocalDateTime.of(2026, 3, 2, 9, 0));

		TransactionTemplate tx = new TransactionTemplate(transactionManager);
		CountDownLatch suspendedUncommitted = new CountDownLatch(1);
		CountDownLatch commitSuspend = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(3);
		try {
			Future<?> suspending = pool.submit(() -> tx.executeWithoutResult(status -> {
				jdbc.update("update member set status = 'SUSPENDED' where id = ?", bigId);
				suspendedUncommitted.countDown();
				awaitLatch(commitSuspend);
			}));
			awaitLatch(suspendedUncommitted);
			// 정지 커밋 전이라 두 후보 모두 ACTIVE로 보이고, 정지 중인 후보에서 기다린다
			Future<?> leaving = pool.submit(() -> leaveService.leave(leader, team.id()));
			awaitLockWaiters(1);
			Future<?> lockingAll = pool.submit(() -> tx.executeWithoutResult(status -> {
				memberLockRepository.findLockedById(smallId);
				memberLockRepository.findLockedById(bigId);
			}));
			awaitLockWaiters(2);
			commitSuspend.countDown();

			suspending.get(30, TimeUnit.SECONDS);
			leaving.get(30, TimeUnit.SECONDS);
			lockingAll.get(30, TimeUnit.SECONDS);
		} finally {
			commitSuspend.countDown();
			pool.shutdownNow();
		}

		assertThat(((Number) teamRow(team.id()).get("leader_id")).longValue()).isEqualTo(smallId);
		assertThat(isActiveMember(team.id(), leader)).isFalse();
	}

	private static void awaitLatch(CountDownLatch latch) {
		try {
			if (!latch.await(20, TimeUnit.SECONDS)) {
				throw new IllegalStateException("기다리던 단계에 도달하지 않아요");
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(e);
		}
	}

}
