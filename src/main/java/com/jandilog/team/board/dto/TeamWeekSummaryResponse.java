package com.jandilog.team.board.dto;

// GraphQL TeamWeekSummary 타입 (TM-01 ⑧). 판정 제외·면제인 팀원은 excludedCount로 센다 (TM-01 ③, TM-05)
public record TeamWeekSummaryResponse(String weekStart, int passCount, int failCount, int notYetCount,
		int excludedCount) {
}
