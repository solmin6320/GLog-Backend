package com.jandilog.warning.service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.jandilog.judgment.domain.JudgmentStatus;
import com.jandilog.judgment.repository.WeeklyJudgmentRepository;
import com.jandilog.warning.domain.PenaltyFulfillment;
import com.jandilog.warning.domain.WarningRecalcPreview;
import com.jandilog.warning.domain.WarningRecalculator;
import com.jandilog.warning.dto.RecalcImpact;
import com.jandilog.warning.repository.PenaltyFulfillmentRepository;

// 정정 · 소급 면제 · 경고 복구의 재계산 미리보기를 화면용 요약으로 만든다. 계산은 WarningRecalculationService가 하고
// 여기서는 DB를 바꾸지 않는다 (기능명세서 7장 "미리보기는 계산만 하고 아무것도 바꾸지 않는다")
@Service
public class RecalcImpactService {

	private final WarningRecalculationService recalculationService;
	private final WeeklyJudgmentRepository judgmentRepository;
	private final PenaltyFulfillmentRepository fulfillmentRepository;

	public RecalcImpactService(WarningRecalculationService recalculationService,
			WeeklyJudgmentRepository judgmentRepository, PenaltyFulfillmentRepository fulfillmentRepository) {
		this.recalculationService = recalculationService;
		this.judgmentRepository = judgmentRepository;
		this.fulfillmentRepository = fulfillmentRepository;
	}

	// 그 주 판정을 target으로 바꿨다고 가정한 영향 (정정 · 소급 면제)
	@Transactional(readOnly = true)
	public RecalcImpact ofStatusChange(long memberId, LocalDate weekStart, JudgmentStatus target) {
		return ofStatusChange(memberId, weekStart, target, false);
	}

	// newWarningDeleted: 미달로 바꿀 때 새로 생길 경고가 삭제 표시로 만들어지는가 (그 사이 추방)
	@Transactional(readOnly = true)
	public RecalcImpact ofStatusChange(long memberId, LocalDate weekStart, JudgmentStatus target,
			boolean newWarningDeleted) {
		WarningRecalcPreview preview = recalculationService.preview(memberId, Map.of(weekStart, target), Set.of(),
				newWarningDeleted ? Set.of(weekStart) : Set.of());
		return summarize(memberId, Set.of(weekStart), preview);
	}

	// 여러 주의 판정을 한꺼번에 바꿨다고 가정한 영향 (면제 기간 삭제 · 옮기기)
	@Transactional(readOnly = true)
	public RecalcImpact ofStatusChanges(long memberId, Map<LocalDate, JudgmentStatus> targets) {
		return summarize(memberId, targets.keySet(), recalculationService.preview(memberId, targets));
	}

	// 그 주 경고의 삭제 표시를 풀었다고 가정한 영향 (경고 복구, E-42)
	@Transactional(readOnly = true)
	public RecalcImpact ofWarningRestore(long memberId, LocalDate warningWeek) {
		WarningRecalcPreview preview = recalculationService.preview(memberId, Map.of(), Set.of(warningWeek));
		return summarize(memberId, Set.of(warningWeek), preview);
	}

	// 이행 체크 이전 주차면 기록만 바뀌고 경고 수는 그대로다 (E-58, E-59).
	// 영향 주차는 경고 수에 드는 바뀐 주 가운데 가장 이른 주 뒤의 판정 수
	private RecalcImpact summarize(long memberId, Collection<LocalDate> weeks, WarningRecalcPreview preview) {
		LocalDateTime baseline = fulfillmentRepository.findFirstByMemberIdOrderByFulfilledAtDesc(memberId)
				.map(PenaltyFulfillment::getFulfilledAt).orElse(null);
		LocalDate firstCounted = weeks.stream()
				.filter(week -> baseline == null || !WarningRecalculator.isBeforeBaseline(week, baseline))
				.min(LocalDate::compareTo).orElse(null);
		int affectedWeeks = firstCounted == null ? 0
				: (int) judgmentRepository.findByMemberIdOrderByWeekStartAsc(memberId).stream()
						.filter(judgment -> judgment.getWeekStart().isAfter(firstCounted)).count();
		return RecalcImpact.from(preview, firstCounted == null, affectedWeeks);
	}

}
