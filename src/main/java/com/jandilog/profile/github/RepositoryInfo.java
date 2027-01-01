package com.jandilog.profile.github;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonProperty;

// 레포 정보 (Query.repositoryInfo). languages · releases · deployments가 null이면 그 구역만 못 받은 것이고,
// 없는 것은 빈 목록 · 0 · latest null로 구분한다. 시각은 KST ISO-8601(오프셋 없음)
public record RepositoryInfo(
		@JsonProperty("fetchedAt") String fetchedAt,
		@JsonProperty("homepageUrl") String homepageUrl,
		@JsonProperty("topics") List<String> topics,
		@JsonProperty("stargazerCount") int stargazerCount,
		@JsonProperty("forkCount") int forkCount,
		@JsonProperty("pushedAt") String pushedAt,
		@JsonProperty("languages") Languages languages,
		@JsonProperty("releases") Releases releases,
		@JsonProperty("deployments") Deployments deployments) {

	public RepositoryInfo {
		if (fetchedAt == null || topics == null) {
			throw new IllegalArgumentException("레포 정보 캐시에 빈 값이 있어요");
		}
	}

	// items는 많은 순 5개, totalBytes는 모든 언어의 합
	public record Languages(@JsonProperty("totalBytes") long totalBytes, @JsonProperty("items") List<Language> items) {
	}

	public record Language(@JsonProperty("name") String name, @JsonProperty("color") String color,
			@JsonProperty("bytes") long bytes) {
	}

	// 초안을 뺀 수와 최신 하나
	public record Releases(@JsonProperty("totalCount") int totalCount, @JsonProperty("latest") Release latest) {
	}

	public record Release(@JsonProperty("tagName") String tagName, @JsonProperty("url") String url,
			@JsonProperty("publishedAt") String publishedAt) {
	}

	public record Deployments(@JsonProperty("latest") Deployment latest) {
	}

	public record Deployment(@JsonProperty("environment") String environment,
			@JsonProperty("state") RepositoryDeploymentState state, @JsonProperty("updatedAt") String updatedAt) {
	}

}
