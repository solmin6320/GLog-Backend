package com.jandilog.chat.domain;

// 봇 메시지의 GitHub 소식 정보 (DB명세서 3-3 bot). event는 웹훅 사건 종류.
// issue로 시작하는 셋은 이슈일 때만 채운다. 종류가 없는 옛 메시지는 모두 이슈 소식이다
public record ChatBot(String repo, String event, Integer issueNumber, String issueTitle, String issueUrl,
		String actorLogin, RepoNewsKind kind, Integer number, String title, String url) {

	public ChatBot {
		if (kind == null) {
			kind = RepoNewsKind.ISSUE;
			number = issueNumber;
			title = issueTitle;
			url = issueUrl;
		}
	}

	public static ChatBot of(RepoNewsKind kind, String repo, String event, Integer number, String title, String url,
			String actorLogin) {
		boolean issue = kind == RepoNewsKind.ISSUE;
		return new ChatBot(repo, event, issue ? number : null, issue ? title : null, issue ? url : null, actorLogin,
				kind, number, title, url);
	}

}
