package com.jandilog.admin.dto;

import java.util.List;

// 서버의 시간별 GitHub 호출 수 (관리자 대시보드)
public record AdminGitHubUsage(int hourlyBudget, List<AdminGitHubUsageHour> hours) {
}
