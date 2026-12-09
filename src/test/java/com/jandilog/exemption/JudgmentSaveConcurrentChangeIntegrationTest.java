package com.jandilog.exemption;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.jandilog.exemption.dto.ExemptionPeriodInput;
import com.jandilog.exemption.service.ExemptionPeriodService;
import com.jandilog.judgment.domain.DayResult;
import com.jandilog.judgment.domain.JudgmentResult;
import com.jandilog.judgment.service.JudgmentRecordService;
import com.jandilog.judgment.service.JudgmentRecordService.Outcome;
import com.jandilog.team.service.TeamLeaveService;
import com.jandilog.testsupport.exemption.ExemptionIntegrationTest;

// 판정 저장 중에 팀 삭제·추방·면제 기간 등록이 끼어드는 경쟁 (보안 2 main 점검 중간 1·2).
// 판정 저장은 락을 잡은 뒤 INSERT 전, 또는 경고까지 쓰고 커밋 직전에 멈춘다. 그 사이 다른 쪽이 끝나거나 DB 락에서 기다리는 것을
// 확인한 뒤 판정을 커밋한다. 잠금 순서가 팀 → 회원이라 교착 없이, 결과는 "판정 저장 → 삭제·추방·등록"을 차례로 돌린 것과 같아야 한다.
// 면제 기간은 전체 회원에 걸리므로 다른 테스트와 겹치지 않는 2049년 주차만 쓴다
class JudgmentSaveConcurrentChangeIntegrationTest extends ExemptionIntegrationTest {

	private static final LocalDate WEEK = monday(2049, 3, 1);
	private static final LocalDateTime NOW = WEEK.plusWeeks(1).atTime(7, 0);

	@Autowired
	private JudgmentRecordService recordService;
	@Autowired
	private TeamLeaveService teamLeaveService;
	@Autowired
	private ExemptionPeriodService periodService;

	private ExecutorService pool;

	@BeforeEach
	void setUpRace() {
		fixClockAt(NOW);
		pool = Executors.newFixedThreadPool(2);
	}

	@AfterEach
	void tearDownRace() {
		pool.shutdownNow();
	}

	@ParameterizedTest
	@EnumSource(Pause.class)
	@DisplayName("판정 저장 중에 팀을 삭제해도 교착 없이 새 경고의 그 팀 카테고리가 빠지고 경고는 삭제 표시된다")
	void teamDeletedWhileJudgmentIsSaving(Pause pause) throws Exception {
		long leader = activeMember();
		long team = newTeam("경합삭제팀", leader);
		long member = activeMember();
		join(team, member);

		Race race = startPausedFail(member, team, pause);
		// 저장된 미달 경고가 남은 팀이라 팀장은 지울 수 없어 시스템 관리자가 지운다 (S2-06)
		Future<?> deleting = pool.submit(() -> teamLeaveService.delete(adminId, team));
		boolean waited = race.awaitDoneOrLockWait(deleting);
		race.commit();
		deleting.get(30, TimeUnit.SECONDS);

		// 팀 삭제는 판정 저장이 잡은 팀 행 잠금을 기다렸다가 커밋된 경고까지 정리한다
		assertThat(waited).isTrue();
		assertCategoryRemoved(member, team, "TEAM_DELETED");
	}

	@ParameterizedTest
	@EnumSource(Pause.class)
	@DisplayName("판정 저장 중에 추방해도 교착 없이 새 경고의 그 팀 카테고리가 빠지고 경고는 삭제 표시된다")
	void kickedWhileJudgmentIsSaving(Pause pause) throws Exception {
		long leader = activeMember();
		long team = newTeam("경합추방팀", leader);
		long member = activeMember();
		join(team, member);

		Race race = startPausedFail(member, team, pause);
		Future<?> kicking = pool.submit(() -> teamLeaveService.kick(leader, team, member));
		boolean waited = race.awaitDoneOrLockWait(kicking);
		race.commit();
		kicking.get(30, TimeUnit.SECONDS);

		assertThat(waited).isTrue();
		assertCategoryRemoved(member, team, "KICKED");
	}

	@Test
	@DisplayName("판정 저장이 커밋 전일 때 그 주를 면제 기간으로 등록해도 미달이 면제로 바뀌고 경고가 세지지 않는다")
	void exemptionPeriodCreatedWhileJudgmentIsSaving() throws Exception {
		long leader = activeMember();
		long team = newTeam("경합면제팀", leader);
		long member = activeMember();
		join(team, member);

		Race race = startPausedFail(member, team, Pause.BEFORE_COMMIT);
		Future<?> creating = pool.submit(
				() -> periodService.create(adminId, new ExemptionPeriodInput(WEEK.toString(), "경합 시험")));
		boolean waited = race.awaitDoneOrLockWait(creating);
		race.commit();
		creating.get(30, TimeUnit.SECONDS);

		// 등록은 판정 저장의 회원 락을 기다렸다가 커밋된 미달 판정에 소급 면제를 건다
		assertThat(waited).isTrue();
		assertThat(periodCount(WEEK)).isEqualTo(1);
		assertThat(judgmentStatus(race.judgmentId())).isEqualTo("EXEMPT");
		assertThat(skipReason(race.judgmentId())).isEqualTo("EXEMPTION_PERIOD");
		assertThat(state(member).warningCount()).isZero();
	}

	@Test
	@DisplayName("판정 저장이 먼저 커밋되고 팀을 삭제하는 직렬 실행도 같은 결과다")
	void serialTeamDeleteGivesSameResult() {
		long leader = activeMember();
		long team = newTeam("직렬삭제팀", leader);
		long member = activeMember();
		join(team, member);

		recordService.record(member, WEEK, fail(), Set.of(team));
		teamLeaveService.delete(adminId, team);

		assertCategoryRemoved(member, team, "TEAM_DELETED");
	}

	@Test
	@DisplayName("판정 저장이 먼저 커밋되고 추방하는 직렬 실행도 같은 결과다")
	void serialKickGivesSameResult() {
		long leader = activeMember();
		long team = newTeam("직렬추방팀", leader);
		long member = activeMember();
		join(team, member);

		recordService.record(member, WEEK, fail(), Set.of(team));
		teamLeaveService.kick(leader, team, member);

		assertCategoryRemoved(member, team, "KICKED");
	}

	@Test
	@DisplayName("판정 저장이 먼저 커밋되고 면제 기간을 등록하는 직렬 실행도 같은 결과다")
	void serialPeriodCreateGivesSameResult() {
		long leader = activeMember();
		long team = newTeam("직렬면제팀", leader);
		long member = activeMember();
		join(team, member);

		long judgmentId = recordService.record(member, WEEK, fail(), Set.of(team)).judgment().getId();
		periodService.create(adminId, new ExemptionPeriodInput(WEEK.toString(), "직렬 시험"));

		assertThat(judgmentStatus(judgmentId)).isEqualTo("EXEMPT");
		assertThat(skipReason(judgmentId)).isEqualTo("EXEMPTION_PERIOD");
		assertThat(state(member).warningCount()).isZero();
	}

	// 인증일 0일 미달. 경고 1개와 스냅샷 팀 카테고리가 붙는다
	private static JudgmentResult fail() {
		List<DayResult> days = IntStream.range(0, 7).mapToObj(i -> new DayResult(WEEK.plusDays(i), false, false))
				.toList();
		return JudgmentResult.judged(false, 0, 0, days, NOW);
	}

	// 새 경고의 그 팀 카테고리가 빠지고, 남은 카테고리가 없어 경고가 그 사유로 삭제 표시됐다
	private void assertCategoryRemoved(long memberId, long teamId, String reason) {
		long warningId = jdbc.queryForObject("select id from warning where member_id = ? and week_start = ?",
				Long.class, memberId, WEEK);
		assertThat(jdbc.queryForObject("select removed_at from warning_team where warning_id = ? and team_id = ?",
				LocalDateTime.class, warningId, teamId)).isNotNull();
		assertThat(jdbc.queryForObject("select delete_reason from warning where id = ?", String.class, warningId))
				.isEqualTo(reason);
		assertThat(state(memberId).warningCount()).isZero();
	}

	// 판정 저장이 멈추는 곳. BEFORE_INSERT: 락을 잡은 뒤 판정·경고 INSERT 전, BEFORE_COMMIT: 경고까지 쓰고 커밋 직전
	enum Pause {
		BEFORE_INSERT, BEFORE_COMMIT
	}

	// 미달 판정 저장을 다른 스레드에서 시작해 pause 지점에서 멈춘다. 스냅샷 팀 행과 회원 락을 쥔 채다
	private Race startPausedFail(long memberId, long teamId, Pause pause) throws InterruptedException {
		CountDownLatch paused = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		Runnable hold = () -> {
			paused.countDown();
			try {
				release.await(30, TimeUnit.SECONDS);
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		};
		Future<Outcome> saving = pool.submit(() -> recordService.record(memberId, WEEK, fail(), Set.of(teamId), false,
				result -> {
					if (pause == Pause.BEFORE_INSERT) {
						hold.run();
					}
					else {
						TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
							@Override
							public void beforeCommit(boolean readOnly) {
								hold.run();
							}
						});
					}
					return result;
				}));
		assertThat(paused.await(30, TimeUnit.SECONDS)).as("판정 저장이 멈추지 않았어요").isTrue();
		return new Race(saving, release);
	}

	private final class Race {

		private final Future<Outcome> saving;
		private final CountDownLatch release;

		private Race(Future<Outcome> saving, CountDownLatch release) {
			this.saving = saving;
			this.release = release;
		}

		// 다른 쪽이 끝나거나 DB 락 대기에 들어갈 때까지 본다. 락 대기면 true
		boolean awaitDoneOrLockWait(Future<?> other) throws InterruptedException {
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
			while (System.nanoTime() < deadline) {
				if (other.isDone()) {
					return false;
				}
				if (lockWaiters() > 0) {
					return true;
				}
				Thread.sleep(20);
			}
			throw new AssertionError("다른 작업이 끝나지도 락을 기다리지도 않아요");
		}

		void commit() throws Exception {
			release.countDown();
			saving.get(30, TimeUnit.SECONDS);
		}

		long judgmentId() throws Exception {
			return saving.get(30, TimeUnit.SECONDS).judgment().getId();
		}

		private int lockWaiters() {
			Integer count = jdbc.queryForObject(
					"select count(*) from pg_stat_activity where datname = current_database() and wait_event_type = 'Lock'",
					Integer.class);
			return count == null ? 0 : count;
		}

	}

}
