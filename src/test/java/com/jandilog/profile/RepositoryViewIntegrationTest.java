package com.jandilog.profile;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.profile.github.GitHubProfileCacheService;
import com.jandilog.profile.github.GitHubProfileData;
import com.jandilog.profile.github.GitHubProfileSnapshot;
import com.jandilog.profile.github.GitHubRepository;
import com.jandilog.profile.github.GitHubSectionStatus;
import com.jandilog.profile.github.RepositoryEntry;
import com.jandilog.profile.github.RepositoryEntryType;
import com.jandilog.profile.github.RepositoryFirstView;
import com.jandilog.profile.github.RepositoryDeploymentState;
import com.jandilog.profile.github.RepositoryInfo;
import com.jandilog.profile.github.RepositoryInfoCacheService;
import com.jandilog.profile.github.RepositoryReadme;
import com.jandilog.profile.github.RepositoryViewCacheService;
import com.jandilog.profile.github.RepositoryViewSnapshot;
import com.jandilog.testsupport.admin.AdminIntegrationTest;

// Query.repositoryView: Redis 해시 repoview:{memberId}를 읽고 프로필 캐시의 공개 레포와 대조한다. GitHub는 부르지 않는다
class RepositoryViewIntegrationTest extends AdminIntegrationTest {

	private static final String VIEW = """
			query($id: ID!, $name: String!) {
			  repositoryView(memberId: $id, name: $name) {
			    status name nameWithOwner url fetchedAt defaultBranch commitSha entriesTruncated licenseFileName refreshing
			    entries { name type size }
			    readme { path text truncated }
			  }
			}
			""";
	private static final String INFO = """
			query($id: ID!, $name: String!) {
			  repositoryInfo(memberId: $id, name: $name) {
			    fetchedAt homepageUrl topics stargazerCount forkCount pushedAt
			    languages { totalBytes items { name color bytes } }
			    releases { totalCount latest { tagName url publishedAt } }
			    deployments { latest { environment state updatedAt } }
			  }
			}
			""";
	private static final String SHA = "b".repeat(40);

	@Autowired
	private ObjectMapper objectMapper;
	@Autowired
	private RepositoryViewCacheService viewCache;
	@Autowired
	private RepositoryInfoCacheService infoCache;
	@Autowired
	private GitHubProfileCacheService profileCache;

	private final List<Long> touched = new ArrayList<>();

	@AfterEach
	void removeKeys() {
		touched.forEach(id -> redis.delete(
				List.of(GitHubProfileCacheService.key(id), RepositoryViewCacheService.key(id),
						RepositoryInfoCacheService.key(id))));
	}

	private long member() {
		long id = activeMember();
		touched.add(id);
		return id;
	}

	private void saveProfile(long memberId, String... names) throws Exception {
		saveProfileWithPinned(memberId, List.of(), names);
	}

	private void saveProfileWithPinned(long memberId, List<GitHubRepository> pinned, String... names)
			throws Exception {
		List<GitHubRepository> repositories = java.util.Arrays.stream(names)
				.map(name -> new GitHubRepository("octocat/" + name, name, "https://github.com/octocat/" + name, null,
						null, null, 0, 0, false, "2026-12-14T10:00:00", false))
				.toList();
		GitHubProfileData data = new GitHubProfileData(repositories, repositories.size(), pinned,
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

		JsonNode others = view(member(), owner, "open");
		((ObjectNode) mine).remove("refreshing");
		((ObjectNode) others).remove("refreshing");
		assertThat(others).isEqualTo(mine);
		assertThat(mine.path("status").asString()).isEqualTo("OK");
		assertThat(mine.path("nameWithOwner").asString()).isEqualTo("octocat/open");
		assertThat(mine.path("url").asString()).isEqualTo("https://github.com/octocat/open");
		assertThat(mine.path("fetchedAt").asString()).isEqualTo("2026-12-15T06:05:00");
		assertThat(mine.path("commitSha").asString()).isEqualTo(SHA);
		assertThat(mine.path("licenseFileName").asString()).isEqualTo("LICENSE");
		assertThat(mine.path("entries").get(0).path("type").asString()).isEqualTo("DIRECTORY");
		assertThat(mine.path("entries").get(0).path("size").isNull()).isTrue();
		assertThat(mine.path("entries").get(1).path("size").asInt()).isEqualTo(1067);
		assertThat(mine.path("readme").path("text").asString()).isEqualTo("# 제목 <script>x</script>");
	}

	@Test
	@DisplayName("첫 화면 캐시가 없으면 NOT_LOADED와 레포 주소, 프로필 캐시도 없으면 주소 없이 NOT_LOADED")
	void notLoaded() throws Exception {
		long owner = member();
		saveView(owner, "open");

		JsonNode noProfile = view(owner, owner, "open");
		assertThat(noProfile.path("status").asString()).isEqualTo("NOT_LOADED");
		assertThat(noProfile.path("url").isNull()).isTrue();
		assertThat(noProfile.path("readme").isNull()).isTrue();

		saveProfile(owner, "other");
		JsonNode noView = view(owner, owner, "other");
		assertThat(noView.path("status").asString()).isEqualTo("NOT_LOADED");
		assertThat(noView.path("url").asString()).isEqualTo("https://github.com/octocat/other");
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
	@DisplayName("고정한 조직 레포는 이름으로 부르면 NOT_FOUND다. 본인 소유 레포만 연다")
	void pinnedOrganizationRepository() throws Exception {
		long owner = member();
		saveProfileWithPinned(owner, List.of(new GitHubRepository("jandi-org/team-repo", "team-repo",
				"https://github.com/jandi-org/team-repo", null, null, null, 0, 0, false, null, true)), "open");
		saveView(owner, "team-repo");

		assertNotFound(owner, Long.toString(owner), "team-repo");
		assertNotFound(owner, Long.toString(owner), "jandi-org/team-repo");
		assertThat(view(owner, owner, "open").path("status").asString()).isEqualTo("NOT_LOADED");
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

	private static RepositoryViewSnapshot snapshot(String readme, int nameLength) {
		List<RepositoryEntry> entries = IntStream.range(0, 500)
				.mapToObj(i -> new RepositoryEntry("%03d".formatted(i) + "f".repeat(nameLength - 3),
						RepositoryEntryType.FILE, 1))
				.toList();
		return new RepositoryViewSnapshot("octocat/open", "2026-12-14T10:00:00", "2026-12-15T06:05:00",
				new RepositoryFirstView("main", SHA, entries, false,
						new RepositoryReadme("README.md", readme, false), null));
	}

	// README 상한 100KB를 같은 바이트로 채워 받은 글
	private static String readmeOf(int value) {
		byte[] bytes = new byte[100 * 1024];
		Arrays.fill(bytes, (byte) value);
		return new String(bytes, StandardCharsets.UTF_8);
	}

	private int storedBytes(long owner) {
		String json = redis.<String, String>opsForHash().get(RepositoryViewCacheService.key(owner), "open");
		return json.getBytes(StandardCharsets.UTF_8).length;
	}

	@Test
	@DisplayName("JSON이 256KB를 넘으면(NUL·0xFF README) README 글만 비우고 잘림으로 저장한다")
	void oversizedReadme() throws Exception {
		long owner = member();
		saveProfile(owner, "open");
		for (int value : new int[] { 0x00, 0xFF }) {
			assertThat(viewCache.save(owner, "open", snapshot(readmeOf(value), 20))).isTrue();

			assertThat(storedBytes(owner)).isLessThan(RepositoryViewCacheService.MAX_BYTES);
			JsonNode view = view(owner, owner, "open");
			assertThat(view.path("status").asString()).isEqualTo("OK");
			assertThat(view.path("entries")).hasSize(500);
			assertThat(view.path("readme").path("path").asString()).isEqualTo("README.md");
			assertThat(view.path("readme").path("text").asString()).isEmpty();
			assertThat(view.path("readme").path("truncated").asBoolean()).isTrue();
		}
	}

	@Test
	@DisplayName("정확히 256KB와 영문·한글 100KB README는 그대로 저장하고 1바이트만 넘어도 README 글을 비운다")
	void sizeBoundary() throws Exception {
		long owner = member();
		for (String readme : List.of("a".repeat(100 * 1024), "가".repeat(100 * 1024 / 3))) {
			viewCache.save(owner, "open", snapshot(readme, 20));
			assertThat(viewCache.find(owner, "open").orElseThrow().view().readme().text()).isEqualTo(readme);
		}

		int rest = RepositoryViewCacheService.MAX_BYTES - objectMapper.writeValueAsBytes(snapshot("", 20)).length;
		viewCache.save(owner, "open", snapshot("a".repeat(rest), 20));
		assertThat(storedBytes(owner)).isEqualTo(RepositoryViewCacheService.MAX_BYTES);

		viewCache.save(owner, "open", snapshot("a".repeat(rest + 1), 20));
		assertThat(viewCache.find(owner, "open").orElseThrow().view().readme())
				.isEqualTo(new RepositoryReadme("README.md", "", true));
	}

	@Test
	@DisplayName("README를 비워도 넘으면(긴 파일 이름) 저장하지 않고 이전 값도 지워 NOT_LOADED다")
	void oversizedEntries() throws Exception {
		long owner = member();
		saveProfile(owner, "open");
		saveView(owner, "open");
		saveView(owner, "other");

		assertThat(viewCache.save(owner, "open", snapshot(readmeOf(0x00), 3_800))).isFalse();

		assertThat(view(owner, owner, "open").path("status").asString()).isEqualTo("NOT_LOADED");
		assertThat(viewCache.find(owner, "other")).isPresent();
	}

	@Test
	@DisplayName("모든 필드를 한 번 부르는 보통 조회는 복잡도 28로 한도 50 안이다")
	void complexity() throws Exception {
		long owner = member();
		saveProfile(owner, "open");
		saveView(owner, "open");

		// 28 + 별칭 name 22 = 50
		assertThat(view(owner, owner, "open").path("status").asString()).isEqualTo("OK");
		assertThat(asMember(owner, withExtraNames(22), variables(owner)).toString())
				.doesNotContain(ErrorCode.QUERY_TOO_COMPLEX.name());
		assertThat(asMember(owner, withExtraNames(23), variables(owner)).toString())
				.contains(ErrorCode.QUERY_TOO_COMPLEX.name());
	}

	@Test
	@DisplayName("README 글만 별칭으로 묶어도 한 요청에 4개까지다")
	void aliasedReadme() throws Exception {
		long owner = member();
		saveProfile(owner, "open");
		saveView(owner, "open");

		assertThat(asMember(owner, aliasedReadmes(4), variables(owner)).toString())
				.doesNotContain(ErrorCode.QUERY_TOO_COMPLEX.name());
		assertThat(asMember(owner, aliasedReadmes(5), variables(owner)).toString())
				.contains(ErrorCode.QUERY_TOO_COMPLEX.name());
	}

	private static Map<String, Object> variables(long owner) {
		return Map.of("id", Long.toString(owner), "name", "open");
	}

	private static String withExtraNames(int count) {
		String fields = IntStream.range(0, count).mapToObj(i -> "t" + i + ": name ")
				.collect(Collectors.joining());
		return VIEW.replace("status name ", fields + "status name ");
	}

	private static String aliasedReadmes(int count) {
		return IntStream.range(0, count)
				.mapToObj(i -> "r" + i + ": repositoryView(memberId: $id, name: $name) { readme { text } } ")
				.collect(Collectors.joining("", "query($id: ID!, $name: String!) { ", "}"));
	}

	private static RepositoryInfo info(RepositoryInfo.Releases releases) {
		return new RepositoryInfo("2027-01-02T06:00:00", "https://example.com", List.of("java"), 12, 3,
				"2026-12-31T10:00:00",
				new RepositoryInfo.Languages(3_000_000_000L,
						List.of(new RepositoryInfo.Language("Java", "#b07219", 2_900_000_000L))),
				releases, new RepositoryInfo.Deployments(new RepositoryInfo.Deployment("production",
						RepositoryDeploymentState.SUCCESS, "2026-12-31T10:05:00")));
	}

	private JsonNode info(long viewer, long owner, String name) {
		return dataOf(asMember(viewer, INFO, Map.of("id", Long.toString(owner), "name", name))).path("repositoryInfo");
	}

	@Test
	@DisplayName("레포 정보는 첫 화면 캐시가 없어도 오고, Int를 넘는 바이트와 못 받은 구역(null)을 그대로 준다")
	void repositoryInfo() throws Exception {
		long owner = member();
		saveProfile(owner, "open", "fresh");
		infoCache.replaceAll(owner, Map.of("octocat/open", info(null)));

		JsonNode info = info(member(), owner, "open");

		assertThat(info.path("fetchedAt").asString()).isEqualTo("2027-01-02T06:00:00");
		assertThat(info.path("topics").get(0).asString()).isEqualTo("java");
		assertThat(info.path("languages").path("totalBytes").asLong()).isEqualTo(3_000_000_000L);
		assertThat(info.path("languages").path("items").get(0).path("bytes").asLong()).isEqualTo(2_900_000_000L);
		assertThat(info.path("releases").isNull()).isTrue();
		assertThat(info.path("deployments").path("latest").path("state").asString()).isEqualTo("SUCCESS");
		assertThat(info(owner, owner, "fresh").isNull()).isTrue();
	}

	@Test
	@DisplayName("레포 정보도 프로필의 공개 레포가 아니면 NOT_FOUND, 프로필 캐시가 없으면 null이다")
	void repositoryInfoNotFound() throws Exception {
		long owner = member();
		infoCache.replaceAll(owner, Map.of("octocat/nowprivate", info(new RepositoryInfo.Releases(0, null))));
		assertThat(info(owner, owner, "nowprivate").isNull()).isTrue();

		saveProfile(owner, "open");

		assertThat(asMember(owner, INFO, Map.of("id", Long.toString(owner), "name", "nowprivate")).toString())
				.contains(ErrorCode.NOT_FOUND.name());
	}

	@Test
	@DisplayName("레포 정보는 회원 것을 통째로 바꿔 빠진 레포가 남지 않고 TTL은 26시간이다")
	void replaceAllInfo() {
		long owner = member();
		RepositoryInfo info = info(new RepositoryInfo.Releases(1, new RepositoryInfo.Release("v1",
				"https://github.com/octocat/open/releases/tag/v1", "2026-12-20T09:00:00")));
		infoCache.replaceAll(owner, Map.of("octocat/open", info, "octocat/gone", info));
		assertThat(infoCache.find(owner, "octocat/open")).contains(info);

		infoCache.replaceAll(owner, Map.of("octocat/open", info));

		assertThat(infoCache.find(owner, "octocat/gone")).isEmpty();
		assertThat(redis.getExpire(RepositoryInfoCacheService.key(owner)))
				.isBetween(Duration.ofHours(25).toSeconds(), Duration.ofHours(26).toSeconds());

		infoCache.replaceAll(owner, Map.of());
		assertThat(redis.hasKey(RepositoryInfoCacheService.key(owner))).isFalse();
	}

	@Test
	@DisplayName("하나만 저장하면 회원의 TTL은 그대로이고, 키가 없을 때만 26시간을 건다")
	void saveOneKeepsTtl() {
		long owner = member();
		RepositoryInfo info = info(null);
		RepositoryViewSnapshot view = new RepositoryViewSnapshot("octocat/open", null, "2026-12-15T06:05:00",
				new RepositoryFirstView("main", null, List.of(), false, null, null));
		for (String key : List.of(RepositoryInfoCacheService.key(owner), RepositoryViewCacheService.key(owner))) {
			infoCache.saveOne(owner, "octocat/open", info);
			viewCache.saveOne(owner, "open", view);
			assertThat(redis.getExpire(key)).isGreaterThan(Duration.ofHours(25).toSeconds());
			redis.expire(key, Duration.ofHours(1));
			infoCache.saveOne(owner, "octocat/other", info);
			viewCache.saveOne(owner, "other", view);
			assertThat(redis.getExpire(key)).isLessThanOrEqualTo(Duration.ofHours(1).toSeconds());
		}

		infoCache.deleteOne(owner, "octocat/open");
		assertThat(infoCache.find(owner, "octocat/open")).isEmpty();
		assertThat(infoCache.find(owner, "octocat/other")).isPresent();
	}

	@Test
	@DisplayName("프로필 목록에서 뺀 레포는 바로 NOT_FOUND이고 목록의 TTL과 다른 레포는 그대로다")
	void removeRepository() throws Exception {
		long owner = member();
		saveProfile(owner, "open", "gone");
		redis.expire(GitHubProfileCacheService.key(owner), Duration.ofHours(1));

		profileCache.removeRepository(owner, "octocat/gone");

		assertNotFound(owner, Long.toString(owner), "gone");
		assertThat(view(owner, owner, "open").path("nameWithOwner").asString()).isEqualTo("octocat/open");
		assertThat(profileCache.lookup(owner).snapshot().data().repositoryCount()).isEqualTo(1);
		assertThat(redis.getExpire(GitHubProfileCacheService.key(owner)))
				.isBetween(1L, Duration.ofHours(1).toSeconds());
		profileCache.removeRepository(999_999_999L, "octocat/gone");
	}

	@Test
	@DisplayName("깨진 캐시는 없는 것으로 본다")
	void broken() throws Exception {
		long owner = member();
		saveProfile(owner, "open");
		redis.opsForHash().put(RepositoryViewCacheService.key(owner), "open", "{\"view\":null}");
		redis.opsForHash().put(RepositoryInfoCacheService.key(owner), "octocat/open", "{\"topics\":null}");

		assertThat(view(owner, owner, "open").path("status").asString()).isEqualTo("NOT_LOADED");
		assertThat(info(owner, owner, "open").isNull()).isTrue();
	}

}
