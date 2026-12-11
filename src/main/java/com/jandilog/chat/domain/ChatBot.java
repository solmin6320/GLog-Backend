package com.jandilog.chat.domain;

// 봇 메시지의 GitHub 이슈 정보 (DB명세서 3-3 bot). event는 웹훅 사건 종류
public record ChatBot(String repo, String event, Integer issueNumber, String issueTitle, String issueUrl,
		String actorLogin) {
}
