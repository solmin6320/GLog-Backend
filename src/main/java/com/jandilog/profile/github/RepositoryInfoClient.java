package com.jandilog.profile.github;

import java.util.Map;

// 회원 본인 소유 공개 레포(최근 푸시순 30개)의 레포 정보를 GitHub에서 받는다
public interface RepositoryInfoClient {

	// 키는 owner/name. 전체를 못 받으면 RepositoryFetchException
	Map<String, RepositoryInfo> fetch(Long githubId, String githubLogin);

	// 레포 하나. 지워졌거나 비공개거나 이름 · 주인이 바뀌었으면 GONE
	RepositoryInfo fetchOne(Long githubId, String nameWithOwner);

}
