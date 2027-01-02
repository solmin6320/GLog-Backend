package com.jandilog.chat.github.pull.service;

import java.time.LocalDateTime;
import java.util.List;

// 웹훅 한 건에 실린 PR의 지금 상태. 시각은 KST.
// reviewable은 열려 있고 초안이 아님, reviewedBy는 이번에 리뷰한 사람(리뷰 사건이 아니면 null)
public record PullRequestSnapshot(int number, String title, String authorLogin, long authorGithubId,
		boolean reviewable, LocalDateTime createdAt, LocalDateTime updatedAt, List<Reviewer> reviewers,
		Long reviewedBy) {

	// 리뷰를 부탁받은 사람이나 GitHub 팀
	public record Reviewer(boolean githubTeam, long githubId, String name) {
	}

}
