package com.jandilog.chat.github.pull.service;

import java.time.Duration;

import com.jandilog.chat.domain.TeamRepoLink;
import com.jandilog.chat.github.pull.domain.GithubPullRequest;

// 리뷰 기다리는 PR의 기준 시간과 주소 · 이름 만들기 (기능명세서 12장)
final class PullRequestLinks {

	// 부탁하고 이만큼 지나면 오래된 것 (2027-01-02 사용자 결정)
	static final Duration OVERDUE = Duration.ofHours(24);
	// 이 동안 소식이 없는 PR은 목록에서 빼고 지운다
	static final Duration KEEP = Duration.ofDays(30);

	private PullRequestLinks() {
	}

	// 연결한 레포 이름은 형식을 검사해 저장했으므로 그대로 쓴다
	static String url(TeamRepoLink link, GithubPullRequest pull) {
		return "https://github.com/" + link.getRepoFullName() + "/pull/" + pull.getNumber();
	}

	static String label(TeamRepoLink link, GithubPullRequest pull) {
		String repo = link.getRepoFullName();
		return repo.substring(repo.indexOf('/') + 1) + " PR #" + pull.getNumber() + " '" + pull.getTitle() + "'";
	}

}
