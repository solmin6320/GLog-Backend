package com.jandilog.profile.github;

// 레포 첫 화면(README 원문·맨 위 파일 목록) 조회 포트 (2026-12-14 사용자 결정). 서버 토큰으로 REST만 부른다
public interface RepositoryViewClient {

	// 레포 하나에 쓰는 REST 호출 수의 상한
	int CALLS_PER_REPOSITORY = 4;

	// repository는 프로필 캐시의 값. 지금도 githubId 본인 소유 공개 레포인지 응답으로 다시 확인한다
	RepositoryFirstView fetch(Long githubId, GitHubRepository repository) throws RepositoryFetchException;

}
