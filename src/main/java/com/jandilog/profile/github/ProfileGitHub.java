package com.jandilog.profile.github;

import java.util.List;

// 프로필의 GitHub 공개 정보 (Profile.github). 캐시가 없으면 목록은 비고 fetchedAt·repositoryCount는 null
public record ProfileGitHub(ProfileGitHubStatus status, String fetchedAt, List<GitHubRepository> repositories,
		Integer repositoryCount, List<GitHubRepository> pinnedRepositories, List<GitHubOrganization> organizations,
		GitHubSectionStatus organizationsStatus, List<GitHubProject> projects, Integer projectCount,
		GitHubSectionStatus projectsStatus) {

	public static ProfileGitHub notLoaded(ProfileGitHubStatus status) {
		return new ProfileGitHub(status, null, List.of(), null, List.of(), List.of(), GitHubSectionStatus.NOT_LOADED,
				List.of(), null, GitHubSectionStatus.NOT_LOADED);
	}

	public static ProfileGitHub of(ProfileGitHubStatus status, GitHubProfileSnapshot snapshot) {
		GitHubProfileData data = snapshot.data();
		return new ProfileGitHub(status, snapshot.fetchedAt(), data.repositories(), data.repositoryCount(),
				data.pinnedRepositories(), data.organizations(), data.organizationsStatus(), data.projects(),
				data.projectCount(), data.projectsStatus());
	}

}
