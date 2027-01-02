package com.jandilog.chat.github.pull.dto;

import java.util.List;

import com.jandilog.team.dto.TeamPersonResponse;

// 리뷰를 기다리는 PR 한 건. reviewers는 부탁받고 아직 하지 않은 사람과 GitHub 팀
public record WaitingPullRequestResponse(String id, String teamId, String teamName, String repoFullName, int number,
		String title, String url, GitHubPersonResponse author, String waitingSince, boolean overdue,
		List<ReviewerResponse> reviewers) {

	// 지금 그 팀원이 아니면 member는 null
	public record GitHubPersonResponse(String login, TeamPersonResponse member) {
	}

	// person과 githubTeam 가운데 하나만 있다
	public record ReviewerResponse(GitHubPersonResponse person, String githubTeam, String requestedAt,
			boolean overdue) {
	}

}
