package com.jandilog.profile.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import tools.jackson.databind.ObjectMapper;
import com.jandilog.common.config.GrassProperties;
import com.jandilog.common.github.GitHubCallCounter;
import com.jandilog.testsupport.judgment.CallCounts;
import com.jandilog.profile.github.RepositoryFetchException.Kind;
import com.jandilog.profile.github.RepositoryInfo.Deployment;
import com.jandilog.profile.github.RepositoryInfo.Language;
import com.jandilog.profile.github.RepositoryInfo.Release;
import com.sun.net.httpserver.HttpServer;

// 레포 정보 GraphQL 응답 읽기: 없음과 못 받음, 초안 릴리스, 배포 환경 순서, 비공개 거르기
class RepositoryInfoHttpClientTest {

	private static final long GITHUB_ID = 583231L;
	private static final String FETCHED_AT = "2027-01-02T06:00:00";
	private static final String NO_DEPLOYMENT = "{\"nodes\":[]}";
	private static final String EMPTY = """
			"repositoryTopics":{"nodes":[]},"languages":{"totalSize":0,"edges":[]},"latestRelease":null,
			"releases":{"totalCount":0,"nodes":[]},"production":{"nodes":[]},"pages":{"nodes":[]},"recent":{"nodes":[]}
			""";

	private static String repo(String name, String fields) {
		return """
				{"nameWithOwner":"octocat/%s","isPrivate":false,"visibility":"PUBLIC","homepageUrl":"","stargazerCount":12,
				 "forkCount":3,"pushedAt":"2026-12-31T15:30:00Z",%s}
				""".formatted(name, fields);
	}

	private static String body(String repositories, String errors) {
		return """
				{"data":{"user":{"databaseId":%d,"repositories":{"nodes":[%s]}}}%s}
				""".formatted(GITHUB_ID, repositories, errors);
	}

	private static RepositoryInfo parse(String fields) {
		return RepositoryInfoHttpClient.parse(body(repo("open", fields), ""), GITHUB_ID, FETCHED_AT)
				.get("octocat/open");
	}

	private static String release(String tag, boolean draft) {
		return """
				{"tagName":"%s","url":"https://github.com/octocat/open/releases/tag/%s","publishedAt":%s,"isDraft":%s}
				""".formatted(tag, tag, draft ? "null" : "\"2026-12-20T00:00:00Z\"", draft);
	}

	private static String releases(String latest, int total, String... nodes) {
		return EMPTY.replace("\"latestRelease\":null", "\"latestRelease\":" + latest).replace(
				"{\"totalCount\":0,\"nodes\":[]}",
				"{\"totalCount\":" + total + ",\"nodes\":[" + String.join(",", nodes) + "]}");
	}

	private static String deployment(String environment, String state) {
		return """
				{"nodes":[{"environment":"%s","createdAt":"2026-12-30T00:00:00Z","latestStatus":%s}]}
				""".formatted(environment,
				state == null ? "null" : "{\"state\":\"" + state + "\",\"createdAt\":\"2026-12-31T00:00:00Z\"}");
	}

	private static String deployments(String production, String pages, String recent) {
		return EMPTY.replace("\"production\":" + NO_DEPLOYMENT, "\"production\":" + production)
				.replace("\"pages\":" + NO_DEPLOYMENT, "\"pages\":" + pages)
				.replace("\"recent\":" + NO_DEPLOYMENT, "\"recent\":" + recent);
	}

	@Test
	void 값을_모두_읽고_시각은_KST로_바꾼다() {
		String fields = EMPTY
				.replace("\"repositoryTopics\":{\"nodes\":[]}",
						"\"repositoryTopics\":{\"nodes\":[{\"topic\":{\"name\":\"java\"}},{\"topic\":{\"name\":\"aws\"}}]}")
				.replace("{\"totalSize\":0,\"edges\":[]}", """
						{"totalSize":3000000000,"edges":[{"size":2900000000,"node":{"name":"Java","color":"#b07219"}},
						 {"size":10,"node":{"name":"Odd","color":"red"}}]}""");
		RepositoryInfo info = RepositoryInfoHttpClient.parse(
				body(repo("open", fields).replace("\"homepageUrl\":\"\"", "\"homepageUrl\":\"http://example.com\""), ""),
				GITHUB_ID, FETCHED_AT).get("octocat/open");

		assertThat(info.fetchedAt()).isEqualTo(FETCHED_AT);
		assertThat(info.homepageUrl()).isEqualTo("http://example.com");
		assertThat(info.topics()).containsExactly("java", "aws");
		assertThat(info.stargazerCount()).isEqualTo(12);
		assertThat(info.forkCount()).isEqualTo(3);
		assertThat(info.pushedAt()).isEqualTo("2027-01-01T00:30:00");
		assertThat(info.languages().totalBytes()).isEqualTo(3_000_000_000L);
		assertThat(info.languages().items()).containsExactly(new Language("Java", "#b07219", 2_900_000_000L),
				new Language("Odd", null, 10));
	}

	@Test
	void 없는_것은_빈_값이고_받지_못한_구역만_null이다() {
		RepositoryInfo none = parse(EMPTY);
		assertThat(none.homepageUrl()).isNull();
		assertThat(none.topics()).isEmpty();
		assertThat(none.languages().items()).isEmpty();
		assertThat(none.releases().totalCount()).isZero();
		assertThat(none.releases().latest()).isNull();
		assertThat(none.deployments().latest()).isNull();

		String partial = repo("open", EMPTY.replace("\"releases\":{\"totalCount\":0,\"nodes\":[]}", "\"releases\":null"));
		RepositoryInfo failed = RepositoryInfoHttpClient.parse(body(partial, """
				,"errors":[{"type":"SERVICE_UNAVAILABLE","path":["user","repositories","nodes",0,"releases"]}]"""),
				GITHUB_ID, FETCHED_AT).get("octocat/open");
		assertThat(failed.releases()).isNull();
		assertThat(failed.languages()).isNotNull();
		assertThat(failed.deployments()).isNotNull();
	}

	@Test
	void 초안_릴리스는_수와_최신에서_뺀다() {
		RepositoryInfo noLatest = parse(releases("null", 3, release("v3-draft", true), release("v2-beta", false),
				release("v1", false)));
		assertThat(noLatest.releases().totalCount()).isEqualTo(2);
		assertThat(noLatest.releases().latest().tagName()).isEqualTo("v2-beta");

		RepositoryInfo latest = parse(releases(release("v1", false), 2, release("v2-beta", false), release("v1", false)));
		assertThat(latest.releases().latest()).isEqualTo(new Release("v1",
				"https://github.com/octocat/open/releases/tag/v1", "2026-12-20T09:00:00"));

		RepositoryInfo onlyDraft = parse(releases("null", 1, release("secret", true)));
		assertThat(onlyDraft.releases().totalCount()).isZero();
		assertThat(onlyDraft.releases().latest()).isNull();
	}

	@Test
	void 배포는_production_다음_github_pages_다음_최근_순으로_하나만_준다() {
		String production = deployment("Production", "SUCCESS");
		String pages = deployment("github-pages", "FAILURE");
		String recent = deployment("Preview", null);

		assertThat(parse(deployments(production, pages, recent)).deployments().latest()).isEqualTo(
				new Deployment("Production", RepositoryDeploymentState.SUCCESS, "2026-12-31T09:00:00"));
		assertThat(parse(deployments(NO_DEPLOYMENT, pages, recent)).deployments().latest().environment())
				.isEqualTo("github-pages");
		// 상태 기록이 없으면 배포를 만든 시각
		assertThat(parse(deployments(NO_DEPLOYMENT, NO_DEPLOYMENT, recent)).deployments().latest()).isEqualTo(
				new Deployment("Preview", RepositoryDeploymentState.UNKNOWN, "2026-12-30T09:00:00"));
		// production을 못 받았으면 다른 환경으로 대신하지 않는다
		assertThat(parse(deployments("null", pages, recent)).deployments()).isNull();
	}

	@ParameterizedTest
	@CsvSource({ "SUCCESS,SUCCESS", "FAILURE,FAILURE", "ERROR,FAILURE", "QUEUED,IN_PROGRESS", "PENDING,IN_PROGRESS",
			"IN_PROGRESS,IN_PROGRESS", "WAITING,IN_PROGRESS", "INACTIVE,INACTIVE", "SOMETHING_NEW,UNKNOWN" })
	void 배포_상태를_묶는다(String github, RepositoryDeploymentState expected) {
		assertThat(RepositoryDeploymentState.of(github)).isEqualTo(expected);
	}

	@Test
	void 공개가_확인되지_않은_레포는_버린다() {
		String privateRepo = repo("secret", EMPTY).replace("\"isPrivate\":false", "\"isPrivate\":true");
		String internal = repo("internal", EMPTY).replace("PUBLIC", "INTERNAL");

		assertThat(RepositoryInfoHttpClient.parse(body(privateRepo + "," + internal + "," + repo("open", EMPTY), ""),
				GITHUB_ID, FETCHED_AT)).containsOnlyKeys("octocat/open");
	}

	private static Kind failureOf(String body, Long githubId) {
		return catchThrowableOfType(RepositoryFetchException.class,
				() -> RepositoryInfoHttpClient.parse(body, githubId, FETCHED_AT)).getKind();
	}

	@Test
	void 전체를_받지_못한_까닭을_나눈다() {
		assertThat(failureOf(body(repo("open", EMPTY), ""), 1L)).isEqualTo(Kind.GONE);
		assertThat(failureOf("{\"data\":{\"user\":null},\"errors\":[{\"type\":\"NOT_FOUND\"}]}", GITHUB_ID))
				.isEqualTo(Kind.GONE);
		assertThat(failureOf("{\"errors\":[{\"type\":\"RATE_LIMITED\"}]}", GITHUB_ID)).isEqualTo(Kind.STOP);
		assertThat(failureOf("{\"errors\":[{\"message\":\"timeout\"}]}", GITHUB_ID)).isEqualTo(Kind.FAILED);
		assertThat(failureOf("", GITHUB_ID)).isEqualTo(Kind.FAILED);
		assertThat(failureOf("<html>", GITHUB_ID)).isEqualTo(Kind.FAILED);
	}

	private static String one(String repository) {
		return "{\"data\":{\"repository\":" + repository + "}}";
	}

	private static Kind oneFailure(String body) {
		return catchThrowableOfType(RepositoryFetchException.class,
				() -> RepositoryInfoHttpClient.parseOne(body, GITHUB_ID, "octocat/open", FETCHED_AT)).getKind();
	}

	@Test
	void 레포_하나는_공개_주인_이름이_모두_같을_때만_읽는다() {
		String open = repo("open", EMPTY + ",\"owner\":{\"databaseId\":" + GITHUB_ID + "}");
		assertThat(RepositoryInfoHttpClient.parseOne(one(open), GITHUB_ID, "octocat/open", FETCHED_AT).forkCount())
				.isEqualTo(3);

		assertThat(oneFailure(one(open.replace("\"isPrivate\":false", "\"isPrivate\":true")))).isEqualTo(Kind.GONE);
		assertThat(oneFailure(one(open.replace("octocat/open", "octocat/renamed")))).isEqualTo(Kind.GONE);
		assertThat(oneFailure(one(open.replace("\"databaseId\":" + GITHUB_ID, "\"databaseId\":1")))).isEqualTo(Kind.GONE);
		// 조직 레포는 owner가 빈 객체로 온다
		assertThat(oneFailure(one(repo("open", EMPTY + ",\"owner\":{}")))).isEqualTo(Kind.GONE);
		assertThat(oneFailure("{\"data\":{\"repository\":null},\"errors\":[{\"type\":\"NOT_FOUND\"}]}"))
				.isEqualTo(Kind.GONE);
		assertThat(oneFailure("{\"data\":{\"repository\":null}}")).isEqualTo(Kind.FAILED);
	}

	@Test
	void 한_번만_부르고_HTTP_오류는_한도와_그_밖으로_나눈다() throws IOException {
		AtomicReference<String> request = new AtomicReference<>();
		int[] status = { 200 };
		HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
		server.createContext("/graphql", exchange -> {
			request.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
			byte[] bytes = body(repo("open", EMPTY), "").getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().add("Content-Type", "application/json");
			exchange.sendResponseHeaders(status[0], bytes.length);
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(bytes);
			}
		});
		server.start();
		try {
			GitHubCallCounter callCounter = new GitHubCallCounter(Clock.systemUTC());
			RepositoryInfoHttpClient client = new RepositoryInfoHttpClient(new GrassProperties("test-token",
					"http://127.0.0.1:" + server.getAddress().getPort() + "/graphql", Duration.ofSeconds(5)), callCounter,
					Clock.fixed(Instant.parse("2027-01-01T21:00:00Z"), ZoneOffset.UTC));

			Map<String, RepositoryInfo> infos = client.fetch(GITHUB_ID, "octocat");

			assertThat(infos.get("octocat/open").fetchedAt()).isEqualTo(FETCHED_AT);
			assertThat(CallCounts.of(callCounter)).isEqualTo("GRAPHQL 1 REST 0");
			var sent = new ObjectMapper().readTree(request.get());
			assertThat(sent.path("variables").path("login").asString()).isEqualTo("octocat");
			assertThat(sent.path("query").asString()).contains("privacy: PUBLIC");
			for (String query : List.of(RepositoryInfoHttpClient.QUERY, RepositoryInfoHttpClient.ONE_QUERY)) {
				assertThat(query.chars().filter(c -> c == '{').count())
						.isEqualTo(query.chars().filter(c -> c == '}').count());
				assertThat(query.chars().filter(c -> c == '(').count())
						.isEqualTo(query.chars().filter(c -> c == ')').count());
			}

			for (int code : List.of(401, 403, 429, 502)) {
				status[0] = code;
				assertThat(catchThrowableOfType(RepositoryFetchException.class, () -> client.fetch(GITHUB_ID, "octocat"))
						.getKind()).isEqualTo(code == 502 ? Kind.FAILED : Kind.STOP);
			}
			request.set(null);
			assertThat(catchThrowableOfType(RepositoryFetchException.class, () -> client.fetch(GITHUB_ID, "a/b"))
					.getKind()).isEqualTo(Kind.GONE);
			assertThat(request.get()).isNull();
		}
		finally {
			server.stop(0);
		}
	}

}
