package com.jandilog.profile.github;

import com.fasterxml.jackson.annotation.JsonProperty;

// README 원문. 정리(HTML 허용 목록)는 화면이 한다. 상한을 넘으면 앞부분만 두거나 비우고 truncated
public record RepositoryReadme(
		@JsonProperty("path") String path,
		@JsonProperty("text") String text,
		@JsonProperty("truncated") boolean truncated) {

	public RepositoryReadme {
		if (path == null || text == null) {
			throw new IllegalArgumentException("README에 빈 값이 있어요");
		}
	}

	RepositoryReadme withoutText() {
		return new RepositoryReadme(path, "", true);
	}

}
