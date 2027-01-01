package com.jandilog.admin.graphql;

import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

import com.jandilog.admin.dto.AdminGitHubUsage;
import com.jandilog.admin.dto.AdminGitHubUsageHour;
import com.jandilog.common.github.GitHubCallUsageService;
import com.jandilog.judgment.service.GrassAutoRefreshService;

// 관리자 대시보드의 GitHub 호출 기록 (기능명세서 9장)
@Controller
public class AdminGitHubUsageController {

	private final GitHubCallUsageService usageService;
	private final GrassAutoRefreshService callBudget;

	public AdminGitHubUsageController(GitHubCallUsageService usageService, GrassAutoRefreshService callBudget) {
		this.usageService = usageService;
		this.callBudget = callBudget;
	}

	@QueryMapping
	@PreAuthorize("hasRole('ADMIN')")
	public AdminGitHubUsage adminGitHubUsage() {
		return new AdminGitHubUsage(callBudget.hourlyLimit(),
				usageService.recent().stream().map(AdminGitHubUsageHour::from).toList());
	}

}
