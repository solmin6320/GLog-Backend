package com.jandilog.profile.github;

import com.fasterxml.jackson.annotation.JsonProperty;

// 맨 위 폴더 항목 하나. size(바이트)는 FILE만 있다
public record RepositoryEntry(
		@JsonProperty("name") String name,
		@JsonProperty("type") RepositoryEntryType type,
		@JsonProperty("size") Integer size) {

	public RepositoryEntry {
		if (name == null || type == null) {
			throw new IllegalArgumentException("레포 항목에 빈 값이 있어요");
		}
	}

}
