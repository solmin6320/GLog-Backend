package com.jandilog.profile.github;

import com.fasterxml.jackson.annotation.JsonProperty;

// Redis repoview:{memberId} 해시의 값 하나. pushedAt은 받을 때 프로필 캐시의 값으로, 다음 날 바뀌었는지 비교한다.
// 시각은 KST ISO-8601(오프셋 없음)
public record RepositoryViewSnapshot(
		@JsonProperty("nameWithOwner") String nameWithOwner,
		@JsonProperty("pushedAt") String pushedAt,
		@JsonProperty("fetchedAt") String fetchedAt,
		@JsonProperty("view") RepositoryFirstView view) {

	public RepositoryViewSnapshot {
		if (nameWithOwner == null || fetchedAt == null || view == null) {
			throw new IllegalArgumentException("레포 첫 화면 캐시에 빈 값이 있어요");
		}
	}

	RepositoryViewSnapshot withoutReadmeText() {
		return new RepositoryViewSnapshot(nameWithOwner, pushedAt, fetchedAt, view.withoutReadmeText());
	}

}
