package com.jandilog.profile.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.service.GrassFetchException;

// GitHub 응답(저장된 JSON 모양) 해석. 비공개 거르기·주소 검사·개수 상한·아이디 확인
class GitHubProfileHttpClientParseTest {

	private static final ObjectMapper JSON = new ObjectMapper();
	private static final long GITHUB_ID = 583231L;

	static Map<String, Object> repo(String name, boolean isPrivate, String visibility) {
		Map<String, Object> node = new java.util.LinkedHashMap<>();
		node.put("name", name);
		node.put("nameWithOwner", "octocat/" + name);
		node.put("url", "https://github.com/octocat/" + name);
		node.put("description", "<b>설명</b> " + name);
		node.put("isPrivate", isPrivate);
		node.put("visibility", visibility);
		node.put("isFork", false);
		node.put("stargazerCount", 3);
		node.put("forkCount", 1);
		node.put("pushedAt", "2026-12-01T15:30:00Z");
		node.put("primaryLanguage", Map.of("name", "Java", "color", "#b07219"));
		return node;
	}

	static Map<String, Object> publicRepo(String name) {
		return repo(name, false, "PUBLIC");
	}

	static String repositoriesBody(long databaseId, int totalCount, List<?> nodes, List<?> pinned) {
		return write(Map.of("data", Map.of("user", Map.of("databaseId", databaseId,
				"repositories", Map.of("totalCount", totalCount, "nodes", nodes),
				"pinnedItems", Map.of("nodes", pinned)))));
	}

	static Map<String, Object> project(String title, boolean isPublic) {
		Map<String, Object> node = new java.util.LinkedHashMap<>();
		node.put("title", title);
		node.put("url", "https://github.com/users/octocat/projects/1");
		node.put("shortDescription", "짧은 설명");
		node.put("closed", false);
		node.put("updatedAt", "2026-12-10T00:00:00Z");
		node.put("public", isPublic);
		return node;
	}

	static String projectsBody(long databaseId, List<?> nodes) {
		return write(Map.of("data", Map.of("user", Map.of("databaseId", databaseId,
				"projectsV2", Map.of("nodes", nodes)))));
	}

	static String write(Object value) {
		try {
			return JSON.writeValueAsString(value);
		}
		catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	private static GrassFetchException failure(Runnable call) {
		Throwable thrown = catchThrowable(call::run);
		assertThat(thrown).isInstanceOf(GrassFetchException.class);
		return (GrassFetchException) thrown;
	}

	@Test
	void 레포는_isPrivate가_false이고_visibility가_PUBLIC인_것만_남긴다() {
		Map<String, Object> missingVisibility = publicRepo("no-visibility");
		missingVisibility.remove("visibility");
		Map<String, Object> missingPrivate = publicRepo("no-private-flag");
		missingPrivate.remove("isPrivate");
		String body = repositoriesBody(GITHUB_ID, 6, List.of(publicRepo("open"), repo("secret", true, "PRIVATE"),
				repo("inner", false, "INTERNAL"), repo("mixed", true, "PUBLIC"), missingVisibility, missingPrivate),
				List.of(repo("pinned-secret", true, "PRIVATE"), publicRepo("pinned-open")));

		GitHubProfileHttpClient.Repositories result = GitHubProfileHttpClient.parseRepositories(body, GITHUB_ID);

		assertThat(result.items()).extracting(GitHubRepository::name).containsExactly("open");
		assertThat(result.pinned()).extracting(GitHubRepository::name).containsExactly("pinned-open");
		assertThat(result.totalCount()).isEqualTo(6);
	}

	@Test
	void 레포_항목은_화면_필드로_바꾸고_시각은_KST로_준다() {
		Map<String, Object> fork = publicRepo("forked");
		fork.put("isFork", true);
		fork.put("primaryLanguage", null);
		String body = repositoriesBody(GITHUB_ID, 2, List.of(publicRepo("open"), fork), List.of());

		List<GitHubRepository> items = GitHubProfileHttpClient.parseRepositories(body, GITHUB_ID).items();

		assertThat(items.get(0)).isEqualTo(new GitHubRepository("octocat/open", "open",
				"https://github.com/octocat/open", "<b>설명</b> open", "Java", "#b07219", 3, 1, false,
				"2026-12-02T00:30:00"));
		assertThat(items.get(1).isFork()).isTrue();
		assertThat(items.get(1).primaryLanguage()).isNull();
	}

	@Test
	void 주소가_github_com이_아닌_레포는_버린다() {
		Map<String, Object> other = publicRepo("other");
		other.put("url", "https://evil.example.com/octocat/other");
		Map<String, Object> lookalike = publicRepo("lookalike");
		lookalike.put("url", "https://github.com.evil.example/octocat/lookalike");
		Map<String, Object> javascript = publicRepo("js");
		javascript.put("url", "javascript:alert(1)");
		String body = repositoriesBody(GITHUB_ID, 4, List.of(other, lookalike, javascript, publicRepo("ok")),
				List.of());

		assertThat(GitHubProfileHttpClient.parseRepositories(body, GITHUB_ID).items())
				.extracting(GitHubRepository::name).containsExactly("ok");
	}

	@Test
	void 고정_목록의_레포가_아닌_항목은_빈_객체로_와서_버린다() {
		String body = repositoriesBody(GITHUB_ID, 0, List.of(), List.of(Map.of(), publicRepo("pinned")));

		assertThat(GitHubProfileHttpClient.parseRepositories(body, GITHUB_ID).pinned())
				.extracting(GitHubRepository::name).containsExactly("pinned");
	}

	@Test
	void 레포는_30개_고정_레포는_6개까지만_둔다() {
		List<Object> nodes = new ArrayList<>();
		IntStream.range(0, 35).forEach(i -> nodes.add(publicRepo("r" + i)));
		List<Object> pinned = new ArrayList<>();
		IntStream.range(0, 8).forEach(i -> pinned.add(publicRepo("p" + i)));

		GitHubProfileHttpClient.Repositories result = GitHubProfileHttpClient
				.parseRepositories(repositoriesBody(GITHUB_ID, 120, nodes, pinned), GITHUB_ID);

		assertThat(result.items()).hasSize(30);
		assertThat(result.items().get(29).name()).isEqualTo("r29");
		assertThat(result.pinned()).hasSize(6);
		assertThat(result.totalCount()).isEqualTo(120);
	}

	@Test
	void 쿼리는_개수_상한과_공개_소유_레포_조건을_싣는다() {
		assertThat(GitHubProfileHttpClient.REPOSITORY_QUERY)
				.contains("repositories(first: 30, privacy: PUBLIC, ownerAffiliations: [OWNER],")
				.contains("orderBy: {field: PUSHED_AT, direction: DESC}")
				.contains("pinnedItems(first: 6, types: [REPOSITORY])")
				.contains("isPrivate visibility");
		assertThat(GitHubProfileHttpClient.PROJECT_QUERY)
				.contains("projectsV2(first: 20, orderBy: {field: UPDATED_AT, direction: DESC})")
				.contains("public");
	}

	@Test
	void 숫자_id가_다르면_IDENTITY_MISMATCH() {
		String body = repositoriesBody(999L, 1, List.of(publicRepo("other")), List.of());

		assertThat(failure(() -> GitHubProfileHttpClient.parseRepositories(body, GITHUB_ID)).getReason())
				.isEqualTo(HoldReason.IDENTITY_MISMATCH);
	}

	@Test
	void 사용자가_없으면_IDENTITY_MISMATCH이고_다른_오류는_API_ERROR() {
		String notFound = write(Map.of("data", Map.of(), "errors", List.of(Map.of("type", "NOT_FOUND"))));
		String limited = write(Map.of("errors", List.of(Map.of("type", "RATE_LIMITED"))));

		assertThat(failure(() -> GitHubProfileHttpClient.parseRepositories(notFound, GITHUB_ID)).getReason())
				.isEqualTo(HoldReason.IDENTITY_MISMATCH);
		assertThat(failure(() -> GitHubProfileHttpClient.parseRepositories(limited, GITHUB_ID)).getReason())
				.isEqualTo(HoldReason.API_ERROR);
		assertThat(failure(() -> GitHubProfileHttpClient.parseRepositories("not json", GITHUB_ID)).getReason())
				.isEqualTo(HoldReason.API_ERROR);
	}

	@Test
	void Projects는_public이_true인_것만_남긴다() {
		Map<String, Object> missingFlag = project("no-flag", true);
		missingFlag.remove("public");
		Map<String, Object> closed = project("closed", true);
		closed.put("closed", true);
		String body = projectsBody(GITHUB_ID, List.of(project("open", true), project("private", false), missingFlag,
				closed));

		GitHubProfileHttpClient.Section<GitHubProject> result = GitHubProfileHttpClient.parseProjects(body, GITHUB_ID);

		assertThat(result.status()).isEqualTo(GitHubSectionStatus.OK);
		assertThat(result.items()).extracting(GitHubProject::title).containsExactly("open", "closed");
		assertThat(result.items().get(1).closed()).isTrue();
		assertThat(result.items().get(0).updatedAt()).isEqualTo("2026-12-10T09:00:00");
	}

	@Test
	void Projects는_20개까지만_두고_github_com이_아닌_주소는_버린다() {
		List<Object> nodes = new ArrayList<>();
		Map<String, Object> bad = project("bad", true);
		bad.put("url", "http://github.com/users/octocat/projects/9");
		nodes.add(bad);
		IntStream.range(0, 25).forEach(i -> nodes.add(project("p" + i, true)));

		List<GitHubProject> items = GitHubProfileHttpClient.parseProjects(projectsBody(GITHUB_ID, nodes), GITHUB_ID)
				.items();

		assertThat(items).hasSize(20);
		assertThat(items.get(0).title()).isEqualTo("p0");
	}

	@Test
	void Projects_권한_오류는_NO_PERMISSION이고_다른_오류는_ERROR() {
		String scopes = write(Map.of("data", Map.of("user", Map.of("databaseId", GITHUB_ID)),
				"errors", List.of(Map.of("type", "INSUFFICIENT_SCOPES",
						"message", "Your token has not been granted the required scopes"))));
		String forbidden = write(Map.of("errors", List.of(Map.of("type", "FORBIDDEN"))));
		String limited = write(Map.of("errors", List.of(Map.of("type", "RATE_LIMITED"))));

		assertThat(GitHubProfileHttpClient.parseProjects(scopes, GITHUB_ID).status())
				.isEqualTo(GitHubSectionStatus.NO_PERMISSION);
		assertThat(GitHubProfileHttpClient.parseProjects(forbidden, GITHUB_ID).status())
				.isEqualTo(GitHubSectionStatus.NO_PERMISSION);
		assertThat(GitHubProfileHttpClient.parseProjects(limited, GITHUB_ID).status())
				.isEqualTo(GitHubSectionStatus.ERROR);
		assertThat(GitHubProfileHttpClient.parseProjects("", GITHUB_ID).status())
				.isEqualTo(GitHubSectionStatus.ERROR);
		assertThat(GitHubProfileHttpClient.parseProjects(projectsBody(999L, List.of(project("x", true))), GITHUB_ID)
				.status()).isEqualTo(GitHubSectionStatus.ERROR);
	}

	@Test
	void 조직은_login으로_주소를_만들고_아바타는_avatars_주소만_받는다() {
		String body = write(List.of(
				Map.of("login", "jandi-org", "avatar_url", "https://avatars.githubusercontent.com/u/1?v=4",
						"url", "https://api.github.com/orgs/jandi-org"),
				Map.of("login", "evil-avatar", "avatar_url", "https://evil.example.com/a.png"),
				Map.of("login", "bad login!", "avatar_url", "https://avatars.githubusercontent.com/u/2")));

		GitHubProfileHttpClient.Section<GitHubOrganization> result = GitHubProfileHttpClient.parseOrganizations(body);

		assertThat(result.status()).isEqualTo(GitHubSectionStatus.OK);
		assertThat(result.items()).containsExactly(
				new GitHubOrganization("jandi-org", "https://github.com/jandi-org",
						"https://avatars.githubusercontent.com/u/1?v=4"),
				new GitHubOrganization("evil-avatar", "https://github.com/evil-avatar", null));
	}

	@Test
	void 조직은_30개까지만_두고_배열이_아니면_ERROR() {
		List<Object> orgs = new ArrayList<>();
		IntStream.range(0, 40).forEach(i -> orgs.add(Map.of("login", "org" + i)));

		assertThat(GitHubProfileHttpClient.parseOrganizations(write(orgs)).items()).hasSize(30);
		assertThat(GitHubProfileHttpClient.parseOrganizations(write(Map.of("message", "Not Found"))).status())
				.isEqualTo(GitHubSectionStatus.ERROR);
		assertThat(GitHubProfileHttpClient.parseOrganizations("{").status()).isEqualTo(GitHubSectionStatus.ERROR);
	}

	@Test
	void REST_주소는_GraphQL_주소에서_graphql을_뗀다() {
		assertThat(GitHubProfileHttpClient.restBaseUrl("https://api.github.com/graphql"))
				.isEqualTo("https://api.github.com");
		assertThat(GitHubProfileHttpClient.restBaseUrl("http://127.0.0.1:8080/graphql/"))
				.isEqualTo("http://127.0.0.1:8080");
	}

}
