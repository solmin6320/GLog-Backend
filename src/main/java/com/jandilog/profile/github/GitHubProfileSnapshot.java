package com.jandilog.profile.github;

import com.fasterxml.jackson.annotation.JsonProperty;

// Redis githubprofile:{memberId}에 두는 값. fetchedAt은 KST ISO-8601(오프셋 없음)
public record GitHubProfileSnapshot(
		@JsonProperty("memberId") long memberId,
		@JsonProperty("fetchedAt") String fetchedAt,
		@JsonProperty("data") GitHubProfileData data) {

	public GitHubProfileSnapshot {
		if (fetchedAt == null || data == null) {
			throw new IllegalArgumentException("GitHub 프로필 캐시에 빈 값이 있어요");
		}
	}

}
