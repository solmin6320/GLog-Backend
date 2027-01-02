package com.jandilog.exemption.dto;

import java.util.List;

import com.jandilog.member.dto.MemberBrief;
import com.jandilog.judgment.domain.JudgmentStatus;
import com.jandilog.warning.dto.RecalcImpact;

// 면제 기간을 지우거나 다른 주로 옮길 때의 미리보기. 계산만 하고 아무것도 바꾸지 않는다 (기능명세서 7장).
// keptNotJudged와 keptPersonal은 옛 주에서 면제로 남는 사람 수: 처음부터 면제라 판정하지 않음, 승인된 개인 면제가 있음
public record ExemptionPeriodChangePreview(List<ExemptionPeriodChangeImpact> items, int keptNotJudged,
		int keptPersonal) {

	// 회원 한 명의 바뀌는 판정(옮기면 두 주까지)과 그것을 모두 반영한 영향
	public record ExemptionPeriodChangeImpact(MemberBrief member, List<JudgmentChange> changes, RecalcImpact impact) {
	}

	public record JudgmentChange(String weekStart, JudgmentStatus currentStatus, JudgmentStatus newStatus) {
	}

}
