package com.jandilog.judgment.service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.jandilog.judgment.domain.DayResult;
import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.domain.JudgmentDay;
import com.jandilog.judgment.domain.JudgmentResult;
import com.jandilog.judgment.domain.JudgmentStatus;
import com.jandilog.judgment.domain.JudgmentTeam;
import com.jandilog.judgment.domain.JudgmentWeek;
import com.jandilog.judgment.domain.WeeklyJudgment;
import com.jandilog.judgment.repository.JudgmentDayRepository;
import com.jandilog.judgment.repository.JudgmentTeamRepository;
import com.jandilog.judgment.repository.WeeklyJudgmentRepository;
import com.jandilog.team.service.TeamWarningService;
import com.jandilog.warning.domain.Warning;
import com.jandilog.warning.domain.WarningTeam;
import com.jandilog.warning.repository.WarningRepository;
import com.jandilog.warning.repository.WarningTeamRepository;
import com.jandilog.warning.service.WarningRecalculationService;

// 판정 계산 결과를 PostgreSQL에 저장한다 (DB명세서 4-2 1·4·5단계). 월요일 스케줄러·소속 스냅샷 조회는 2단계에서 이 위에 얹는다.
// 회원 락을 잡고 한 트랜잭션으로 weekly_judgment, judgment_team, judgment_day, 미달이면 warning + warning_team까지 쓴다.
// (member_id, week_start) UNIQUE 기반 멱등: 확정된 주는 건드리지 않고, 보류 주만 같은 행을 갱신한다 (E-35)
@Service
public class JudgmentRecordService {

	public enum Type {
		// 새로 저장함
		CREATED,
		// 보류 주를 다시 돌려 갱신함
		UPDATED,
		// 이미 확정된 주라 아무것도 하지 않음
		SKIPPED_CONFIRMED
	}

	public record Outcome(Type type, WeeklyJudgment judgment) {
	}

	private final WeeklyJudgmentRepository judgmentRepository;
	private final JudgmentTeamRepository teamRepository;
	private final JudgmentDayRepository dayRepository;
	private final WarningRepository warningRepository;
	private final WarningTeamRepository warningTeamRepository;
	private final WarningRecalculationService recalculationService;
	private final TeamWarningService teamWarningService;

	public JudgmentRecordService(WeeklyJudgmentRepository judgmentRepository, JudgmentTeamRepository teamRepository,
			JudgmentDayRepository dayRepository, WarningRepository warningRepository,
			WarningTeamRepository warningTeamRepository, WarningRecalculationService recalculationService,
			TeamWarningService teamWarningService) {
		this.judgmentRepository = judgmentRepository;
		this.teamRepository = teamRepository;
		this.dayRepository = dayRepository;
		this.warningRepository = warningRepository;
		this.warningTeamRepository = warningTeamRepository;
		this.recalculationService = recalculationService;
		this.teamWarningService = teamWarningService;
	}

	// snapshotTeamIds: 그 주에 하루라도 속했던 팀 스냅샷. 처음 저장할 때만 쓰고 보류 재실행에서는 저장된 스냅샷을 그대로 쓴다
	@Transactional
	public Outcome record(long memberId, LocalDate weekStart, JudgmentResult result, Set<Long> snapshotTeamIds) {
		return record(memberId, weekStart, result, snapshotTeamIds, false);
	}

	// autoRetry: 스케줄러의 자동 재시도 결과일 때 true. 그래도 보류면 재시도 횟수를 올린다 (Q-07)
	@Transactional
	public Outcome record(long memberId, LocalDate weekStart, JudgmentResult result, Set<Long> snapshotTeamIds,
			boolean autoRetry) {
		return record(memberId, weekStart, result, snapshotTeamIds, autoRetry, UnaryOperator.identity());
	}

	// recheckUnderLock: 회원 락을 잡은 뒤 저장 직전에 계산 결과를 다시 확인하는 훅. 잔디 조회처럼 락 밖에서 오래 걸린 계산의
	// 입력이 그 사이에 바뀌었는지(면제 승인 등) 락 안에서 다시 읽어 결과를 바꿀 수 있다. 확정된 주는 훅을 부르지 않고 건너뛴다
	@Transactional
	public Outcome record(long memberId, LocalDate weekStart, JudgmentResult computed, Set<Long> snapshotTeamIds,
			boolean autoRetry, UnaryOperator<JudgmentResult> recheckUnderLock) {
		// 팀 → 회원 순서로 잠근다. 보류 재실행의 snapshotTeamIds는 저장된 스냅샷이다
		teamWarningService.lockSnapshotTeams(snapshotTeamIds);
		recalculationService.lockMember(memberId);

		Optional<WeeklyJudgment> existing = judgmentRepository.findByMemberIdAndWeekStart(memberId, weekStart);
		if (existing.isPresent() && existing.get().isConfirmed()) {
			return new Outcome(Type.SKIPPED_CONFIRMED, existing.get());
		}
		JudgmentResult result = recheckUnderLock.apply(computed);

		WeeklyJudgment judgment;
		Type type;
		if (existing.isPresent()) {
			judgment = existing.get();
			judgment.apply(result);
			if (autoRetry && !result.isConfirmed()) {
				judgment.increaseRetryCount();
			}
			type = Type.UPDATED;
		}
		else {
			judgment = judgmentRepository.saveAndFlush(WeeklyJudgment.of(memberId, weekStart, result));
			snapshotTeamIds.forEach(teamId -> teamRepository.save(JudgmentTeam.of(judgment.getId(), teamId)));
			type = Type.CREATED;
		}

		if (result.isConfirmed()) {
			for (DayResult day : result.days()) {
				dayRepository.save(JudgmentDay.of(judgment.getId(), day));
			}
			if (result.warningRequired()) {
				grantWarning(judgment, result);
			}
		}
		return new Outcome(type, judgment);
	}

	// 조회 한도를 넘은 보류 주를 면제로 확정하고 그 회원의 경고를 다시 계산한다 (Q-15).
	// 락을 잡은 뒤 다시 읽어 그 사이 확정됐거나 아이디 불일치로 바뀐 주는 건너뛴다. 확정했으면 true
	@Transactional
	public boolean expireHold(long memberId, LocalDate weekStart, LocalDateTime now) {
		recalculationService.lockMember(memberId);
		Optional<WeeklyJudgment> held = judgmentRepository.findByMemberIdAndWeekStart(memberId, weekStart)
				.filter(j -> j.getStatus() == JudgmentStatus.HOLD && j.getHoldReason() != HoldReason.IDENTITY_MISMATCH);
		if (held.isEmpty()) {
			return false;
		}
		held.get().expireHold(now);
		judgmentRepository.flush();
		recalculationService.recalculate(memberId);
		return true;
	}

	// 미달이면 경고 1개(사람당 1개)를 부여하고 스냅샷 팀 전부를 카테고리로 붙인다 (E-38)
	private void grantWarning(WeeklyJudgment judgment, JudgmentResult result) {
		if (warningRepository.findByMemberIdAndWeekStart(judgment.getMemberId(), judgment.getWeekStart()).isPresent()) {
			return;
		}
		List<JudgmentTeam> teams = teamRepository.findByJudgmentId(judgment.getId());
		if (teams.isEmpty()) {
			throw new IllegalStateException("소속 스냅샷이 없는 미달 판정이에요: " + judgment.getWeekStart());
		}
		Warning warning = warningRepository.saveAndFlush(
				Warning.create(judgment.getMemberId(), judgment.getWeekStart(), result.judgedAt()));
		List<WarningTeam> categories = new ArrayList<>();
		for (JudgmentTeam team : teams) {
			categories.add(warningTeamRepository.save(WarningTeam.of(warning.getId(), team.getTeamId())));
		}
		// 그 주가 시작된 뒤 판정 전까지 추방이 있었으면 그 카테고리를 뺀다. 삭제된 팀 카테고리는 남긴다(S2-06c)
		teamWarningService.applyTeamChangesSince(warning, categories, JudgmentWeek.start(judgment.getWeekStart()));
	}

}
