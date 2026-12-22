package com.jandilog.profile;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.profile.github.GitHubProfileCacheService;
import com.jandilog.profile.github.GitHubProfileData;
import com.jandilog.profile.github.GitHubProfileSnapshot;
import com.jandilog.profile.github.GitHubRepository;
import com.jandilog.profile.github.GitHubSectionStatus;
import com.jandilog.profile.github.RepositoryEntry;
import com.jandilog.profile.github.RepositoryEntryType;
import com.jandilog.profile.github.RepositoryFirstView;
import com.jandilog.profile.github.RepositoryReadme;
import com.jandilog.profile.github.RepositoryViewCacheService;
import com.jandilog.profile.github.RepositoryViewSnapshot;
import com.jandilog.testsupport.admin.AdminIntegrationTest;

// Query.repositoryView: Redis 해시 repoview:{memberId}를 읽고 프로필 캐시의 공개 레포와 대조한다. GitHub는 부르지 않는다
class RepositoryViewIntegrationTest extends AdminIntegrationTest {

	private static final String VIEW = """
			query($id: ID!, $name: String!) {
			  repositoryView(memberId: $id, name: $name) {
			    status name nameWithOwner url fetchedAt defaultBranch commitSha entriesTruncated licenseFileName
			    entries { name type size }
			    readme { path text truncated }
			  }
			}
			""";
	private static final String SHA = "b".repeat(40);

	@Autowired
	private ObjectMapper objectMapper;
	@Autowired
	private RepositoryViewCacheService viewCache;

	private final List<Long> touched = new ArrayList<>();

	@AfterEach
	void removeKeys() {
		touched.forEach(id -> redis.delete(
				List.of(GitHubProfileCacheService.key(id), RepositoryViewCacheService.key(id))));
	}

	private long member() {
		long id = activeMember();
		touched.add(id);
		return id;
	}

	private void saveProfile(long memberId, String... names) throws Exception {
		List<GitHubRepository> repositories = java.util.Arrays.stream(names)
				.map(name -> new GitHubRepository("octocat/" + name, name, "https://github.com/octocat/" + name, null,
						null, null, 0, 0, false, "2026-12-14T10:00:00"))
				.toList();
		GitHubProfileData data = new GitHubProfileData(repositories, repositories.size(), List.of(),
				GitHubSectionStatus.OK, List.of(), GitHubSectionStatus.OK, List.of(), 0);
		redis.opsForValue().set(GitHubProfileCacheService.key(memberId),
				objectMapper.writeValueAsString(new GitHubProfileSnapshot(memberId, "2026-12-15T06:00:00", data)));
	}

	private void saveView(long memberId, String name) {
		viewCache.save(memberId, name, new RepositoryViewSnapshot("octocat/" + name, "2026-12-14T10:00:00",
				"2026-12-15T06:05:00", new RepositoryFirstView("main", SHA,
						List.of(new RepositoryEntry("src", RepositoryEntryType.DIRECTORY, null),
								new RepositoryEntry("LICENSE", RepositoryEntryType.FILE, 1067)),
						false, new RepositoryReadme("README.md", "# 제목 <script>x</script>", false), "LICENSE")));
	}

	private JsonNode view(long viewer, long owner, String name) {
		return dataOf(asMember(viewer, VIEW, Map.of("id", Long.toString(owner), "name", name))).path("repositoryView");
	}

	private void assertNotFound(long viewer, String owner, String name) {
		assertThat(asMember(viewer, VIEW, Map.of("id", owner, "name", name)).toString())
				.contains(ErrorCode.NOT_FOUND.name());
	}

	@Test
	@DisplayName("캐시가 있으면 본인·타인이 같은 첫 화면을 받고 README는 원문 그대로다")
	void cached() throws Exception {
		long owner = member();
		saveProfile(owner, "open");
		saveView(owner, "open");

		JsonNode mine = view(owner, owner, "open");

		assertThat(view(member(), owner, "open")).isEqualTo(mine);
		assertThat(mine.path("status").asText()).isEqualTo("OK");
		assertThat(mine.path("nameWithOwner").asText()).isEqualTo("octocat/open");
		assertThat(mine.path("url").asText()).isEqualTo("https://github.com/octocat/open");
		assertThat(mine.path("fetchedAt").asText()).isEqualTo("2026-12-15T06:05:00");
		assertThat(mine.path("commitSha").asText()).isEqualTo(SHA);
		assertThat(mine.path("licenseFileName").asText()).isEqualTo("LICENSE");
		assertThat(mine.path("entries").get(0).path("type").asText()).isEqualTo("DIRECTORY");
		assertThat(mine.path("entries").get(0).path("size").isNull()).isTrue();
		assertThat(mine.path("entries").get(1).path("size").asInt()).isEqualTo(1067);
		assertThat(mine.path("readme").path("text").asText()).isEqualTo("# 제목 <script>x</script>");
	}

	@Test
	@DisplayName("첫 화면 캐시가 없으면 NOT_LOADED와 레포 주소, 프로필 캐시도 없으면 주소 없이 NOT_LOADED")
	void notLoaded() throws Exception {
		long owner = member();
		saveView(owner, "open");

		JsonNode noProfile = view(owner, owner, "open");
		assertThat(noProfile.path("status").asText()).isEqualTo("NOT_LOADED");
		assertThat(noProfile.path("url").isNull()).isTrue();
		assertThat(noProfile.path("readme").isNull()).isTrue();

		saveProfile(owner, "other");
		JsonNode noView = view(owner, owner, "other");
		assertThat(noView.path("status").asText()).isEqualTo("NOT_LOADED");
		assertThat(noView.path("url").asText()).isEqualTo("https://github.com/octocat/other");
		assertThat(noView.path("entries")).isEmpty();
	}

	@Test
	@DisplayName("프로필의 공개 레포에 없으면 첫 화면 캐시가 남아 있어도 NOT_FOUND, 없는 회원·틀린 이름도 NOT_FOUND")
	void notFound() throws Exception {
		long owner = member();
		saveProfile(owner, "open");
		saveView(owner, "nowprivate");

		assertNotFound(owner, Long.toString(owner), "nowprivate");
		assertNotFound(owner, Long.toString(owner), "../open");
		assertNotFound(owner, "999999999", "open");
	}

	@Test
	@DisplayName("공개인 레포만 남기고 지우며 TTL은 26시간이다")
	void keepOnly() {
		long owner = member();
		saveView(owner, "open");
		saveView(owner, "gone");
		String key = RepositoryViewCacheService.key(owner);
		assertThat(redis.getExpire(key)).isBetween(Duration.ofHours(25).toSeconds(), Duration.ofHours(26).toSeconds());
		redis.expire(key, Duration.ofHours(1));

		assertThat(viewCache.keepOnly(owner, Set.of("open"))).isEqualTo(1);

		assertThat(viewCache.find(owner, "gone")).isEmpty();
		assertThat(viewCache.find(owner, "open")).isPresent();
		assertThat(redis.getExpire(key)).isGreaterThan(Duration.ofHours(25).toSeconds());
	}

	@Test
	@DisplayName("깨진 캐시는 없는 것으로 본다")
	void broken() throws Exception {
		long owner = member();
		saveProfile(owner, "open");
		redis.opsForHash().put(RepositoryViewCacheService.key(owner), "open", "{\"view\":null}");

		assertThat(view(owner, owner, "open").path("status").asText()).isEqualTo("NOT_LOADED");
	}

}
