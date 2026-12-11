package com.jandilog.judgment.service;

import static com.jandilog.common.time.TimeZones.KST;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.jandilog.judgment.domain.GrassLookupLimit;
import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.domain.JudgmentStatus;
import com.jandilog.judgment.domain.WeeklyJudgment;
import com.jandilog.judgment.repository.WeeklyJudgmentRepository;
import com.jandilog.judgment.service.JudgmentRecordService.Outcome;

// 다시 로그인한 회원의 아이디 불일치 보류 가운데 조회 한도(62일) 안의 주를 다시 판정한다 (Q-S06, 2026-12-12 사용자 결정).
// 관리자 재시도와 같은 경로(MemberJudgmentService.judge)라 회원 락·등록 면제 우선·확정 주 건너뛰기를 그대로 따른다.
// 오늘은 한 번만 잡는다. 오래된 주부터 돌고, 첫 조회가 오늘까지 덮는 캐시를 남겨 다음 주들은 GitHub를 다시 부르지 않는다.
// 여전히 보류인 주가 나오면 멈춘다(남은 주도 같은 아이디로 조회하므로). 한도 밖 주는 건드리지 않는다
@Service
public class IdentityHoldRejudgeService {

	private static final Logger log = LoggerFactory.getLogger(IdentityHoldRejudgeService.class);

	// attempted: 다시 판정한 주 수, resolved: 그중 확정된 주, stillHold: 보류로 남아 멈췄는가
	public record Result(int attempted, int resolved, boolean stillHold) {
	}

	private final WeeklyJudgmentRepository judgmentRepository;
	private final MemberJudgmentService memberJudgmentService;
	private final Clock clock;

	public IdentityHoldRejudgeService(WeeklyJudgmentRepository judgmentRepository,
			MemberJudgmentService memberJudgmentService, Clock clock) {
		this.judgmentRepository = judgmentRepository;
		this.memberJudgmentService = memberJudgmentService;
		this.clock = clock;
	}

	public Result rejudge(long memberId) {
		LocalDate today = LocalDate.now(clock.withZone(KST));
		List<WeeklyJudgment> holds = judgmentRepository
				.findByMemberIdAndStatusAndHoldReasonAndWeekStartGreaterThanEqualOrderByWeekStartAsc(memberId,
						JudgmentStatus.HOLD, HoldReason.IDENTITY_MISMATCH, GrassLookupLimit.earliestWeekStart(today));
		int attempted = 0;
		int resolved = 0;
		for (WeeklyJudgment hold : holds) {
			attempted++;
			Outcome outcome = memberJudgmentService.judge(memberId, hold.getWeekStart(), false, today);
			if (outcome.judgment().getStatus() == JudgmentStatus.HOLD) {
				log.info("재로그인 재판정에서 보류가 남았어요 memberId={} weekStart={} reason={}", memberId,
						hold.getWeekStart(), outcome.judgment().getHoldReason());
				return new Result(attempted, resolved, true);
			}
			resolved++;
		}
		if (attempted > 0) {
			log.info("재로그인 재판정 완료 memberId={} resolved={}", memberId, resolved);
		}
		return new Result(attempted, resolved, false);
	}

}
