package com.jandilog.profile.github;

import com.fasterxml.jackson.annotation.JsonProperty;

// 공개 레포 한 줄. url은 https://github.com/ 으로 시작하는 것만 받는다. pushedAt은 KST ISO-8601
public record GitHubRepository(
		@JsonProperty("nameWithOwner") String nameWithOwner,
		@JsonProperty("name") String name,
		@JsonProperty("url") String url,
		@JsonProperty("description") String description,
		@JsonProperty("primaryLanguage") String primaryLanguage,
		@JsonProperty("languageColor") String languageColor,
		@JsonProperty("stargazerCount") int stargazerCount,
		@JsonProperty("forkCount") int forkCount,
		@JsonProperty("isFork") boolean isFork,
		@JsonProperty("pushedAt") String pushedAt,
		@JsonProperty("ownerIsOrganization") Boolean ownerIsOrganization) {

	// 이 값이 없는 옛 캐시는 false로 읽음. boolean이면 Jackson 3이 빠진 값에서 실패해 캐시를 통째로 버린다
	public GitHubRepository {
		ownerIsOrganization = Boolean.TRUE.equals(ownerIsOrganization);
	}

}
