package com.jandilog.chat.github.service;

// 채널에 봇 메시지로 올릴 이슈 사건. event는 "issues.opened"처럼 GitHub 이벤트.동작
public record GithubIssueEvent(String repo, String event, long issueNumber, String issueTitle, String issueUrl,
		String actorLogin, String content) {
}
