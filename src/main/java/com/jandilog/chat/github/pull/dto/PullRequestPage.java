package com.jandilog.chat.github.pull.dto;

import java.util.List;

// 리뷰 기다리는 PR 한 페이지. 비었을 때 화면이 까닭을 가르도록 연결한 레포와 받은 PR 소식이 있는지 함께 준다
public record PullRequestPage(List<WaitingPullRequestResponse> items, String nextCursor, boolean hasRepoLink,
		boolean hasSeenPullRequest) {
}
