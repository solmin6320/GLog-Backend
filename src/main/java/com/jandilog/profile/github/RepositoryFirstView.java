package com.jandilog.profile.github;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonProperty;

// GitHub에서 받은 레포 첫 화면. 커밋이 없는 빈 레포면 commitSha·readme는 null이고 entries는 빈 목록
public record RepositoryFirstView(
		@JsonProperty("defaultBranch") String defaultBranch,
		@JsonProperty("commitSha") String commitSha,
		@JsonProperty("entries") List<RepositoryEntry> entries,
		@JsonProperty("entriesTruncated") boolean entriesTruncated,
		@JsonProperty("readme") RepositoryReadme readme,
		@JsonProperty("licenseFileName") String licenseFileName) {

	public RepositoryFirstView {
		if (defaultBranch == null || entries == null) {
			throw new IllegalArgumentException("레포 첫 화면에 빈 값이 있어요");
		}
		entries = List.copyOf(entries);
	}

	RepositoryFirstView withoutReadmeText() {
		return new RepositoryFirstView(defaultBranch, commitSha, entries, entriesTruncated,
				readme == null ? null : readme.withoutText(), licenseFileName);
	}

	static RepositoryFirstView empty(String defaultBranch) {
		return new RepositoryFirstView(defaultBranch, null, List.of(), false, null, null);
	}

}
