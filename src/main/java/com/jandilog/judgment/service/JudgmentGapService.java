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
// Q-S04: 조회 한도 밖의 빠진 주는 GitHub를 부르지 않고 면제(LOOKUP_EXPIRED)로 기록한다. 한 번에 4주까지(기동 시 보충과 같은 한도).
// 둘 다 판정 이력이 있는 가장 이른 주~가장 최근 주 사이만 본다: 새 DB는 건너뛰고(E-34), 가장 최근 주 뒤로 빠진 주는 기동 시 보충(4주 한도)이 맡는다.
// Q-15·Q-S02: 조회 한도를 넘어 판정할 수 없게 된 보류 주를 확정하고(API 오류는 면제, 아이디 불일치는 미달) 그 회원의 경고를 다시 계산한다
@Service
public class JudgmentGapService {

	private static final Logger log = LoggerFactory.getLogger(JudgmentGapService.class);
	// 한도 밖 빠진 주를 한 번에 기록하는 최대 주 수. 기동 시 보충(JudgmentCatchUpService.MAX_CATCH_UP_WEEKS)과 같은 값
	static final int MAX_EXPIRED_WEEKS = JudgmentCatchUpService.MAX_CATCH_UP_WEEKS;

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
		// 판정과 잔디 조회가 이 날을 함께 써서 자정을 넘겨도 끝 주의 조회 구간이 한도를 넘지 않는다 (Q-S03)
		LocalDate today = now.toLocalDate();
		LocalDate from = max(earliest.get(), GrassLookupLimit.earliestWeekStart(today));
		LocalDate to = min(latest.get(), JudgmentCatchUpService.lastDueWeek(now));
		List<LocalDate> filled = new ArrayList<>();
		for (LocalDate week = from; !week.isAfter(to); week = week.plusWeeks(1)) {
			JudgmentSummary summary = batchService.judgeTeamMembersWithoutJudgment(week, today);
			if (summary.total() > 0) {
				filled.add(week);
			}
		}
		if (!filled.isEmpty()) {
			log.info("판정 행이 빠진 회원을 채웠어요 weeks={}", filled);
		}
		return filled;
	}

	// 조회 한도 밖의 빠진 주를 오래된 순으로 최대 MAX_EXPIRED_WEEKS주 기록한 주(오래된 순). 대상 회원이 없던 주는 넣지도 세지도 않는다.
	// 대상은 그 주에 하루라도 팀에 속했던 승인 회원(Q-04)이고, 제외·면제 사유가 있으면 그 사유로, 없으면 LOOKUP_EXPIRED로 저장한다
	public List<LocalDate> recordExpiredGaps() {
		Optional<LocalDate> earliest = judgmentRepository.findEarliestWeekStart();
		Optional<LocalDate> latest = historyRepository.findLatestWeekStart();
		if (earliest.isEmpty() || latest.isEmpty()) {
			return List.of();
		}
		LocalDateTime now = now();
		LocalDate today = now.toLocalDate();
		LocalDate to = min(min(latest.get(), JudgmentCatchUpService.lastDueWeek(now)),
				GrassLookupLimit.earliestWeekStart(today).minusWeeks(1));
		List<LocalDate> recorded = new ArrayList<>();
		for (LocalDate week = earliest.get(); !week.isAfter(to) && recorded.size() < MAX_EXPIRED_WEEKS;
				week = week.plusWeeks(1)) {
			JudgmentSummary summary = batchService.judgeTeamMembersWithoutJudgment(week, today);
			if (summary.total() > 0) {
				recorded.add(week);
			}
		}
		if (!recorded.isEmpty()) {
			log.warn("조회 한도를 넘어 판정 행이 빠진 주를 기록했어요 weeks={}", recorded);
		}
		return recorded;
	}

	// 확정한 보류 건 수. 회원 한 명의 실패가 다른 회원을 막지 않는다
	public int settleExpiredHolds() {
		LocalDateTime now = now();
		List<WeeklyJudgment> targets = judgmentRepository
				.findExpiredHolds(GrassLookupLimit.earliestDay(now.toLocalDate()));
		int settled = 0;
		for (WeeklyJudgment target : targets) {
			try {
				if (recordService.settleExpiredHold(target.getMemberId(), target.getWeekStart(), now)) {
					settled++;
				}
			}
			catch (RuntimeException e) {
				log.error("조회 한도를 넘은 보류를 확정하지 못했어요 memberId={} weekStart={}", target.getMemberId(),
						target.getWeekStart(), e);
			}
		}
		if (settled > 0) {
			log.warn("조회 한도를 넘은 보류 {}건을 확정했어요", settled);
		}
		return settled;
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
