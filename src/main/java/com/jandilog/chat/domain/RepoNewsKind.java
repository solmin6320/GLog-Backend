package com.jandilog.chat.domain;

// 채팅방에 올리는 GitHub 소식 종류 (기능명세서 12장)
public enum RepoNewsKind {

	ISSUE,
	PULL_REQUEST,
	RELEASE,
	// 운영 배포의 성공과 실패만
	DEPLOYMENT

}
