package com.jandilog.profile.github;

import java.util.Map;

// 회원 본인 소유 공개 레포(최근 푸시순 30개)의 레포 정보를 GitHub에서 받는다
public interface RepositoryInfoClient {

	// 키는 owner/name. 전체를 못 받으면 RepositoryFetchException
	Map<String, RepositoryInfo> fetch(Long githubId, String githubLogin);

}
