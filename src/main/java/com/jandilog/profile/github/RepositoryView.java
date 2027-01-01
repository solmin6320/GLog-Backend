package com.jandilog.profile.github;

import java.util.List;

// 레포 첫 화면 응답 (Query.repositoryView). OK가 아니면 내용은 비어 있다
public record RepositoryView(RepositoryViewStatus status, String name, String nameWithOwner, String url,
		String fetchedAt, String defaultBranch, String commitSha, List<RepositoryEntry> entries,
		boolean entriesTruncated, RepositoryReadme readme, String licenseFileName, boolean refreshing) {

	static RepositoryView withoutContent(RepositoryViewStatus status, String name, String nameWithOwner, String url,
			boolean refreshing) {
		return new RepositoryView(status, name, nameWithOwner, url, null, null, null, List.of(), false, null, null,
				refreshing);
	}

	static RepositoryView of(GitHubRepository repository, RepositoryViewSnapshot snapshot, boolean refreshing) {
		RepositoryFirstView view = snapshot.view();
		return new RepositoryView(RepositoryViewStatus.OK, repository.name(), repository.nameWithOwner(),
				repository.url(), snapshot.fetchedAt(), view.defaultBranch(), view.commitSha(), view.entries(),
				view.entriesTruncated(), view.readme(), view.licenseFileName(), refreshing);
	}

}
