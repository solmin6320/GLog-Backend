package com.jandilog.admin.dto;

import com.jandilog.common.github.GitHubCallUsage;
import com.jandilog.common.time.KstFormats;

public record AdminGitHubUsageHour(String hour, int budgetCalls, int graphqlCalls, int restCalls) {

	public static AdminGitHubUsageHour from(GitHubCallUsage usage) {
		return new AdminGitHubUsageHour(KstFormats.of(usage.hour()), usage.budgetCalls(), usage.graphqlCalls(),
				usage.restCalls());
	}

}
