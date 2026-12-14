package com.jandilog.profile.dto;

import com.jandilog.judgment.domain.JudgmentStatus;
import com.jandilog.judgment.domain.SkipReason;
import com.jandilog.judgment.domain.WeeklyJudgment;
import com.jandilog.judgment.dto.WeeklyActivityResponse;

// 프로필 판정 이력 한 행 (PR-01 ⑩). 통과·미달 주만 인증일·기록글을 보이고 면제·제외·보류 주는 null이다 (AC-01 ⑤ "—").
// 팀 이름은 싣지 않는다. skipReason은 제외 주의 사유(FIRST_WEEK)만 싣고 면제 주는 전체·개인 면제를 나누지 않아 null이다
// (2026-12-05 PM 결정 D-g, 남의 프로필에서 개인 면제가 드러나지 않게). 같은 이유로 이용 정지 제외 주도 사유 없이 제외로만 보인다. onHold는 보류(HOLD) 주만 true이고 보류 사유는 싣지 않는다
public record ProfileJudgmentWeek(
		String weekStart,
		String weekEnd,
		ProfileJudgmentResult result,
		Integer verifiedDays,
		Integer recordCount,
		SkipReason skipReason,
		boolean onHold) {

	// 저장된 판정 행. 소급 면제로 면제가 된 주는 수치가 남아 있어도 null로 낸다
	public static ProfileJudgmentWeek from(WeeklyJudgment judgment) {
		ProfileJudgmentResult result = ProfileJudgmentResult.of(judgment.getStatus());
		boolean numbered = result == ProfileJudgmentResult.PASS || result == ProfileJudgmentResult.FAIL;
		return new ProfileJudgmentWeek(judgment.getWeekStart().toString(), judgment.getWeekStart().plusDays(6).toString(),
				result, numbered ? judgment.getVerifiedDays() : null, numbered ? judgment.getRecordCount() : null,
				judgment.getStatus() == JudgmentStatus.EXCLUDED && judgment.getSkipReason() != SkipReason.SUSPENDED
						? judgment.getSkipReason() : null,
				judgment.getStatus() == JudgmentStatus.HOLD);
	}

	// 이번 주에 면제 기간 · 개인 면제가 승인된 행. 저장된 면제 주와 같이 수치를 싣지 않는다
	public static ProfileJudgmentWeek exempt(WeeklyActivityResponse activity) {
		return new ProfileJudgmentWeek(activity.weekStart(), activity.weekEnd(), ProfileJudgmentResult.EXEMPT, null,
				null, null, false);
	}

	// 이번 주 진행 중 행. 수치는 본인 주간 활동과 같은 계산이고 잔디 캐시가 없으면 인증일만 null이다
	public static ProfileJudgmentWeek inProgress(WeeklyActivityResponse activity) {
		return new ProfileJudgmentWeek(activity.weekStart(), activity.weekEnd(), ProfileJudgmentResult.IN_PROGRESS,
				activity.verifiedDays(), activity.recordCount(), null, false);
	}

}
