package com.jandilog.judgment.service;

import static com.jandilog.common.time.TimeZones.KST;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.jandilog.judgment.domain.GrassLookupLimit;
import com.jandilog.judgment.domain.WeeklyJudgment;
import com.jandilog.judgment.repository.JudgmentHistoryRepository;
import com.jandilog.judgment.repository.WeeklyJudgmentRepository;
import com.jandilog.judgment.service.WeeklyJudgmentBatchService.JudgmentSummary;

// 판정 구멍 정리 (2026-12-10 결정). 기동 시와 정기 판정 뒤에 부른다.
// Q-16: 조회 한도 안의 지난 주 중 그 주에 팀에 속했던 회원의 판정 행이 빠진 주를 모두 판정한다(확정·보류 행은 건드리지 않음).
// 판정 이력이 있는 가장 이른 주~가장 최근 주 사이만 본다: 새 DB는 건너뛰고(E-34), 가장 최근 주 뒤로 빠진 주는 기동 시 보충(4주 한도)이 맡는다.
// Q-15: 조회 한도를 넘어 판정할 수 없게 된 보류 주(아이디 불일치 제외)는 면제로 확정하고 그 회원의 경고를 다시 계산한다
@Service
public class JudgmentGapService {

	private static final Logger log = LoggerFactory.getLogger(JudgmentGapService.class);

	private final WeeklyJudgmentBatchService batchService;
	private final JudgmentHistoryRepository historyRepository;
	private final WeeklyJudgmentRepository judgmentRepository;
	private final JudgmentRecordService recordService;
	private final Clock clock;

	public JudgmentGapService(WeeklyJudgmentBatchService batchService, JudgmentHistoryRepository historyRepository,
			WeeklyJudgmentRepository judgmentRepository, JudgmentRecordService recordService, Clock clock) {
		this.batchService = batchService;
		this.historyRepository = historyRepository;
		this.judgmentRepository = judgmentRepository;
		this.recordService = recordService;
		this.clock = clock;
	}

	// 빈 판정을 채운 주(오래된 순). 채울 회원이 없던 주는 넣지 않는다
	public List<LocalDate> fillGaps() {
		Optional<LocalDate> earliest = judgmentRepository.findEarliestWeekStart();
		Optional<LocalDate> latest = historyRepository.findLatestWeekStart();
		if (earliest.isEmpty() || latest.isEmpty()) {
			return List.of();
		}
		LocalDateTime now = now();
		LocalDate from = max(earliest.get(), GrassLookupLimit.earliestWeekStart(now.toLocalDate()));
		LocalDate to = min(latest.get(), JudgmentCatchUpService.lastDueWeek(now));
		List<LocalDate> filled = new ArrayList<>();
		for (LocalDate week = from; !week.isAfter(to); week = week.plusWeeks(1)) {
			JudgmentSummary summary = batchService.judgeTeamMembersWithoutJudgment(week);
			if (summary.total() > 0) {
				filled.add(week);
			}
		}
		if (!filled.isEmpty()) {
			log.info("판정 행이 빠진 회원을 채웠어요 weeks={}", filled);
		}
		return filled;
	}

	// 면제로 확정한 보류 건 수. 회원 한 명의 실패가 다른 회원을 막지 않는다
	public int exemptExpiredHolds() {
		LocalDateTime now = now();
		List<WeeklyJudgment> targets = judgmentRepository
				.findExpiredHolds(GrassLookupLimit.earliestDay(now.toLocalDate()));
		int exempted = 0;
		for (WeeklyJudgment target : targets) {
			try {
				if (recordService.expireHold(target.getMemberId(), target.getWeekStart(), now)) {
					exempted++;
				}
			}
			catch (RuntimeException e) {
				log.error("조회 한도를 넘은 보류를 면제로 확정하지 못했어요 memberId={} weekStart={}", target.getMemberId(),
						target.getWeekStart(), e);
			}
		}
		if (exempted > 0) {
			log.warn("조회 한도를 넘은 보류 {}건을 면제로 확정했어요", exempted);
		}
		return exempted;
	}

	private LocalDateTime now() {
		return LocalDateTime.now(clock.withZone(KST));
	}

	private static LocalDate max(LocalDate a, LocalDate b) {
		return a.isAfter(b) ? a : b;
	}

	private static LocalDate min(LocalDate a, LocalDate b) {
		return a.isBefore(b) ? a : b;
	}

}
