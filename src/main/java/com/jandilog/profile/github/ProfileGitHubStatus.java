package com.jandilog.profile.github;

// 프로필 GitHub 정보 상태. 겹치면 IDENTITY_MISMATCH > NOT_LOADED > OK 순으로 하나만 낸다 (잔디 상태와 같은 뜻)
public enum ProfileGitHubStatus {
	OK,
	// 캐시가 없음
	NOT_LOADED,
	// 이 회원의 지금 아이디로 부른 마지막 조회가 GitHub 아이디 변경으로 실패함
	IDENTITY_MISMATCH
}
