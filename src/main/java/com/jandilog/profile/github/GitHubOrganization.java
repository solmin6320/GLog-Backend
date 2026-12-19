package com.jandilog.profile.github;

import com.fasterxml.jackson.annotation.JsonProperty;

// 공개 멤버십 조직. url은 https://github.com/{login}, avatarUrl은 https://avatars.githubusercontent.com/ 으로 시작할 때만 두고 아니면 null
public record GitHubOrganization(
		@JsonProperty("login") String login,
		@JsonProperty("url") String url,
		@JsonProperty("avatarUrl") String avatarUrl) {
}
