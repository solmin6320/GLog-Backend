package com.jandilog.profile;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.BooleanNode;
import com.jandilog.profile.github.GitHubOrganization;
import com.jandilog.profile.github.GitHubProfileCacheService;
import com.jandilog.profile.github.GitHubProfileData;
import com.jandilog.profile.github.GitHubProfileSnapshot;
import com.jandilog.profile.github.GitHubProject;
import com.jandilog.profile.github.GitHubRepository;
import com.jandilog.profile.github.GitHubSectionStatus;
import com.jandilog.testsupport.admin.AdminIntegrationTest;

// Profile.github: Redis 캐시(githubprofile:{memberId})를 GraphQL로 읽는다. 테스트는 시간당 예산이 0이라 GitHub를 부르지 않는다
class ProfileGitHubIntegrationTest extends AdminIntegrationTest {

	private static final String PROFILE = """
			query($id: ID!) {
			  profile(memberId: $id) {
			    github {
			      status fetchedAt refreshing repositoryCount organizationsStatus projectsStatus projectCount
			      repositories { nameWithOwner name url description primaryLanguage languageColor stargazerCount forkCount isFork pushedAt ownerIsOrganization }
			      pinnedRepositories { name ownerIsOrganization }
			      organizations { login url avatarUrl }
			      projects { title url shortDescription closed updatedAt }
			    }
			  }
			}
			""";

	@Autowired
	private ObjectMapper objectMapper;

	private final List<Long> touched = new ArrayList<>();

	@AfterEach
	void removeKeys() {
		touched.forEach(id -> redis.delete(GitHubProfileCacheService.key(id)));
	}

	private long member() {
		long id = activeMember();
		touched.add(id);
		return id;
	}

	private JsonNode github(long viewer, long target) {
		return dataOf(asMember(viewer, PROFILE, Map.of("id", Long.toString(target)))).path("profile").path("github");
	}

	@Test
	@DisplayName("캐시가 있으면 본인·타인이 같은 값을 받고, Projects 권한 오류는 그 부분만 NO_PERMISSION이다")
	void cached() throws Exception {
		long owner = member();
		long viewer = member();
		GitHubProfileData data = new GitHubProfileData(
				List.of(new GitHubRepository("octocat/open", "open", "https://github.com/octocat/open", "<설명>",
						"Java", "#b07219", 3, 1, true, "2026-12-02T00:30:00", false)),
				42, List.of(new GitHubRepository("org/pinned", "pinned", "https://github.com/org/pinned", null, null,
						null, 0, 0, false, null, true)),
				GitHubSectionStatus.OK, List.of(new GitHubOrganization("jandi-org", "https://github.com/jandi-org", null)),
				GitHubSectionStatus.NO_PERMISSION, List.<GitHubProject>of(), null);
		redis.opsForValue().set(GitHubProfileCacheService.key(owner),
				objectMapper.writeValueAsString(new GitHubProfileSnapshot(owner, "2026-12-14T06:00:00", data)));

		JsonNode mine = github(owner, owner);
		JsonNode others = github(viewer, owner);

		assertThat(others).isEqualTo(mine);
		assertThat(mine.path("status").asString()).isEqualTo("OK");
		assertThat(mine.path("fetchedAt").asString()).isEqualTo("2026-12-14T06:00:00");
		assertThat(mine.path("repositoryCount").asInt()).isEqualTo(42);
		JsonNode repository = mine.path("repositories").get(0);
		assertThat(repository.path("isFork").asBoolean()).isTrue();
		assertThat(repository.path("description").asString()).isEqualTo("<설명>");
		assertThat(repository.path("pushedAt").asString()).isEqualTo("2026-12-02T00:30:00");
		assertThat(mine.path("pinnedRepositories").get(0).path("name").asString()).isEqualTo("pinned");
		assertThat(repository.path("ownerIsOrganization")).isEqualTo(BooleanNode.FALSE);
		assertThat(mine.path("pinnedRepositories").get(0).path("ownerIsOrganization")).isEqualTo(BooleanNode.TRUE);
		assertThat(mine.path("organizations").get(0).path("avatarUrl").isNull()).isTrue();
		assertThat(mine.path("organizationsStatus").asString()).isEqualTo("OK");
		assertThat(mine.path("projectsStatus").asString()).isEqualTo("NO_PERMISSION");
		assertThat(mine.path("projects")).isEmpty();
		assertThat(mine.path("projectCount").isNull()).isTrue();
	}

	@Test
	@DisplayName("ownerIsOrganization이 없는 옛 캐시와 모르는 필드가 든 캐시도 그대로 읽는다")
	void otherVersionCache() {
		long owner = member();
		String repository = "{\"nameWithOwner\":\"org/pinned\",\"name\":\"pinned\","
				+ "\"url\":\"https://github.com/org/pinned\",\"stargazerCount\":0,\"forkCount\":0,\"isFork\":false%s}";
		String cache = "{\"memberId\":" + owner + ",\"fetchedAt\":\"2026-12-14T06:00:00\",\"data\":{\"repositories\":[],"
				+ "\"repositoryCount\":0,\"pinnedRepositories\":[" + repository + "],\"organizationsStatus\":\"OK\","
				+ "\"organizations\":[],\"projectsStatus\":\"OK\",\"projects\":[],\"projectCount\":0}}";
		for (String fields : List.of("", ",\"futureField\":true")) {
			redis.opsForValue().set(GitHubProfileCacheService.key(owner), cache.formatted(fields));

			JsonNode github = github(owner, owner);

			assertThat(github.path("status").asString()).as(fields).isEqualTo("OK");
			assertThat(github.path("pinnedRepositories").get(0).path("name").asString()).isEqualTo("pinned");
			assertThat(github.path("pinnedRepositories").get(0).path("ownerIsOrganization"))
					.isEqualTo(BooleanNode.FALSE);
		}
	}

	@Test
	@DisplayName("Projects를 불러왔으면 공개 Projects 수를 준다")
	void projectCount() throws Exception {
		long owner = member();
		GitHubProfileData data = new GitHubProfileData(List.of(), 0, List.of(), GitHubSectionStatus.OK, List.of(),
				GitHubSectionStatus.OK, List.of(new GitHubProject("board", "https://github.com/users/u/projects/1", null,
						false, "2026-12-10T09:00:00")), 23);
		redis.opsForValue().set(GitHubProfileCacheService.key(owner),
				objectMapper.writeValueAsString(new GitHubProfileSnapshot(owner, "2026-12-14T06:00:00", data)));

		JsonNode github = github(owner, owner);

		assertThat(github.path("projectCount").asInt()).isEqualTo(23);
		assertThat(github.path("projects")).hasSize(1);
	}

	@Test
	@DisplayName("캐시가 없고 부를 수 없으면 NOT_LOADED와 빈 목록이다")
	void notLoaded() {
		long owner = member();

		JsonNode github = github(owner, owner);

		assertThat(github.path("status").asString()).isEqualTo("NOT_LOADED");
		assertThat(github.path("refreshing")).isEqualTo(BooleanNode.FALSE);
		assertThat(github.path("fetchedAt").isNull()).isTrue();
		assertThat(github.path("repositoryCount").isNull()).isTrue();
		assertThat(github.path("repositories")).isEmpty();
		assertThat(github.path("organizationsStatus").asString()).isEqualTo("NOT_LOADED");
		assertThat(github.path("projectsStatus").asString()).isEqualTo("NOT_LOADED");
		assertThat(github.path("projectCount").isNull()).isTrue();
	}

}
