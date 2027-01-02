package com.jandilog.chat.github.service;

import com.jandilog.chat.domain.RepoNewsKind;

// 채널에 봇 메시지로 올릴 GitHub 소식. event는 "issues.opened"처럼 GitHub 이벤트.동작.
// 릴리스와 배포는 number가 null, 배포는 title도 null
public record GithubNewsEvent(RepoNewsKind kind, String repo, String event, Integer number, String title, String url,
		String actorLogin, String content) {
}
