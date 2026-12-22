package com.jandilog.profile.github;

import com.jandilog.judgment.service.GrassFetchException;

// 프로필 GitHub 공개 정보 조회 포트 (2026-12-12 사용자 결정). 서버 토큰(GITHUB_API_TOKEN)으로 부른다
public interface GitHubProfileClient {

	// 레포·고정 레포 조회가 실패하거나 githubId가 지금 githubLogin 주인과 다르면 GrassFetchException.
	// 조직·Projects 실패는 예외 없이 각자 상태로 담는다
	GitHubProfileData fetch(Long githubId, String githubLogin) throws GrassFetchException;

}
