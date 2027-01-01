package com.jandilog.profile.github;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonProperty;

// GitHub에서 한 번 불러온 공개 정보. 레포·고정 레포는 한 요청이라 함께 성공하고, 조직·Projects는 각자 상태를 둔다
public record GitHubProfileData(
		@JsonProperty("repositories") List<GitHubRepository> repositories,
		@JsonProperty("repositoryCount") int repositoryCount,
		@JsonProperty("pinnedRepositories") List<GitHubRepository> pinnedRepositories,
		@JsonProperty("organizationsStatus") GitHubSectionStatus organizationsStatus,
		@JsonProperty("organizations") List<GitHubOrganization> organizations,
		@JsonProperty("projectsStatus") GitHubSectionStatus projectsStatus,
		@JsonProperty("projects") List<GitHubProject> projects,
		@JsonProperty("projectCount") Integer projectCount) {

	public GitHubProfileData {
		if (repositories == null || pinnedRepositories == null || organizationsStatus == null
				|| organizations == null || projectsStatus == null || projects == null) {
			throw new IllegalArgumentException("GitHub 프로필 정보에 빈 값이 있어요");
		}
		repositories = List.copyOf(repositories);
		pinnedRepositories = List.copyOf(pinnedRepositories);
		organizations = List.copyOf(organizations);
		projects = List.copyOf(projects);
		// 공개 Projects 수는 Projects를 불러왔을 때만 둔다
		if (projectsStatus != GitHubSectionStatus.OK) {
			projectCount = null;
		}
	}

	// 그 레포를 뺀 값. 전체 수는 목록에서 뺀 만큼 줄인다
	GitHubProfileData withoutRepository(String nameWithOwner) {
		List<GitHubRepository> left = without(repositories, nameWithOwner);
		return new GitHubProfileData(left, Math.max(0, repositoryCount - (repositories.size() - left.size())),
				without(pinnedRepositories, nameWithOwner), organizationsStatus, organizations, projectsStatus,
				projects, projectCount);
	}

	private static List<GitHubRepository> without(List<GitHubRepository> repositories, String nameWithOwner) {
		return repositories.stream().filter(found -> !found.nameWithOwner().equals(nameWithOwner)).toList();
	}

}
