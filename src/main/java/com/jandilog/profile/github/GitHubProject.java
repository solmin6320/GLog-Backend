package com.jandilog.profile.github;

import com.fasterxml.jackson.annotation.JsonProperty;

// 공개 Projects(v2) 한 줄. url은 https://github.com/ 으로 시작하는 것만 받는다. updatedAt은 KST ISO-8601
public record GitHubProject(
		@JsonProperty("title") String title,
		@JsonProperty("url") String url,
		@JsonProperty("shortDescription") String shortDescription,
		@JsonProperty("closed") boolean closed,
		@JsonProperty("updatedAt") String updatedAt) {
}
