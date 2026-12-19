package com.jandilog.profile.github;

// 프로필 GitHub 정보 중 따로 불러오는 부분(조직·Projects)의 상태
public enum GitHubSectionStatus {
	OK,
	// 서버 토큰 권한이 없음 (Projects는 read:project가 없으면 이 값)
	NO_PERMISSION,
	// 조회 실패
	ERROR,
	// 캐시가 없음
	NOT_LOADED
}
