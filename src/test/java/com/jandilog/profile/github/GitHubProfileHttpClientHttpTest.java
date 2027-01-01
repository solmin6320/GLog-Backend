package com.jandilog.profile.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.jandilog.common.config.GrassProperties;
import com.jandilog.common.github.GitHubCallCounter;
import com.jandilog.testsupport.judgment.CallCounts;
import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.service.GrassFetchException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

// 로컬 HttpServer를 GitHub 대신 세워 요청 세 번(레포·Projects GraphQL, 조직 REST)의 실제 HTTP 경로를 확인한다
class GitHubProfileHttpClientHttpTest {

	private static final String TOKEN = "ghp_unitTestOnlyToken0123456789AbCdEf";
	private static final long GITHUB_ID = 583231L;

	private record Recorded(String method, String path, String rawQuery, String authorization, String accept,
			String apiVersion, String body) {
	}

	private record Reply(int status, String body) {
	}

	private HttpServer server;
	private ExecutorService executor;
	private GitHubProfileHttpClient client;
	private final List<Recorded> requests = new CopyOnWriteArrayList<>();
	private final GitHubCallCounter callCounter = new GitHubCallCounter(Clock.systemUTC());
	private volatile Reply repositories = new Reply(200, GitHubProfileHttpClientParseTest.repositoriesBody(GITHUB_ID,
			1, List.of(GitHubProfileHttpClientParseTest.publicRepo("open")), List.of()));
	private volatile Reply projects = new Reply(200, GitHubProfileHttpClientParseTest.projectsBody(GITHUB_ID,
			List.of(GitHubProfileHttpClientParseTest.project("board", true))));
	private volatile Reply organizations = new Reply(200, GitHubProfileHttpClientParseTest
			.write(List.of(Map.of("login", "jandi-org", "avatar_url", "https://avatars.githubusercontent.com/u/1"))));

	@BeforeEach
	void startServer() throws IOException {
		server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
		executor = Executors.newCachedThreadPool();
		server.setExecutor(executor);
		server.createContext("/graphql", exchange -> {
			String body = record(exchange);
			respond(exchange, body.contains("projectsV2") ? projects : repositories);
		});
		server.createContext("/users/", exchange -> {
			record(exchange);
			respond(exchange, organizations);
		});
		server.start();
		String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/graphql";
		client = new GitHubProfileHttpClient(new GrassProperties(TOKEN, url, Duration.ofSeconds(2)), callCounter);
	}

	@AfterEach
	void stopServer() {
		server.stop(0);
		executor.shutdownNow();
	}

	private String record(HttpExchange exchange) throws IOException {
		String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
		requests.add(new Recorded(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
				exchange.getRequestURI().getRawQuery(), exchange.getRequestHeaders().getFirst("Authorization"),
				exchange.getRequestHeaders().getFirst("Accept"),
				exchange.getRequestHeaders().getFirst("X-GitHub-Api-Version"), body));
		return body;
	}

	private static void respond(HttpExchange exchange, Reply reply) throws IOException {
		byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().add("Content-Type", "application/json");
		exchange.sendResponseHeaders(reply.status(), bytes.length);
		try (OutputStream out = exchange.getResponseBody()) {
			out.write(bytes);
		}
	}

	@Test
	void 레포_Projects_조직을_요청_세_번으로_불러_합친다() {
		GitHubProfileData data = client.fetch(GITHUB_ID, "octocat");

		assertThat(data.repositories()).extracting(GitHubRepository::name).containsExactly("open");
		assertThat(data.repositoryCount()).isEqualTo(1);
		assertThat(data.projectsStatus()).isEqualTo(GitHubSectionStatus.OK);
		assertThat(data.projects()).extracting(GitHubProject::title).containsExactly("board");
		assertThat(data.organizationsStatus()).isEqualTo(GitHubSectionStatus.OK);
		assertThat(data.organizations()).extracting(GitHubOrganization::login).containsExactly("jandi-org");
		assertThat(requests).hasSize(3);
		assertThat(CallCounts.of(callCounter)).isEqualTo("GRAPHQL 2 REST 1");
		assertThat(requests).allSatisfy(r -> assertThat(r.authorization()).isEqualTo("Bearer " + TOKEN));
		Recorded orgs = requests.stream().filter(r -> r.path().startsWith("/users/")).findFirst().orElseThrow();
		assertThat(orgs.method()).isEqualTo("GET");
		assertThat(orgs.path()).isEqualTo("/users/octocat/orgs");
		assertThat(orgs.rawQuery()).isEqualTo("per_page=30");
		assertThat(orgs.accept()).isEqualTo("application/vnd.github+json");
		assertThat(orgs.apiVersion()).isEqualTo("2022-11-28");
		assertThat(requests.stream().filter(r -> r.path().equals("/graphql")))
				.allSatisfy(r -> assertThat(r.body()).contains("\"login\":\"octocat\""));
	}

	@Test
	void Projects_권한_오류여도_레포와_조직은_정상이다() {
		projects = new Reply(200, GitHubProfileHttpClientParseTest.write(Map.of(
				"errors", List.of(Map.of("type", "INSUFFICIENT_SCOPES",
						"message", "Your token has not been granted the required scopes to execute this query.")))));

		GitHubProfileData data = client.fetch(GITHUB_ID, "octocat");

		assertThat(data.projectsStatus()).isEqualTo(GitHubSectionStatus.NO_PERMISSION);
		assertThat(data.projects()).isEmpty();
		assertThat(data.repositories()).hasSize(1);
		assertThat(data.organizationsStatus()).isEqualTo(GitHubSectionStatus.OK);
	}

	@Test
	void Projects가_HTTP_403이면_NO_PERMISSION이고_502면_ERROR() {
		projects = new Reply(403, "{\"message\":\"Forbidden\"}");
		assertThat(client.fetch(GITHUB_ID, "octocat").projectsStatus()).isEqualTo(GitHubSectionStatus.NO_PERMISSION);

		projects = new Reply(502, "{}");
		GitHubProfileData data = client.fetch(GITHUB_ID, "octocat");
		assertThat(data.projectsStatus()).isEqualTo(GitHubSectionStatus.ERROR);
		assertThat(data.repositories()).hasSize(1);
	}

	@Test
	void 조직_조회가_실패하면_조직만_ERROR() {
		organizations = new Reply(500, "{}");

		GitHubProfileData data = client.fetch(GITHUB_ID, "octocat");

		assertThat(data.organizationsStatus()).isEqualTo(GitHubSectionStatus.ERROR);
		assertThat(data.organizations()).isEmpty();
		assertThat(data.repositories()).hasSize(1);
		assertThat(data.projectsStatus()).isEqualTo(GitHubSectionStatus.OK);
	}

	@Test
	void 레포_조회가_HTTP_오류면_전체_실패이고_나머지는_부르지_않는다() {
		repositories = new Reply(502, "{}");

		Throwable thrown = catchThrowable(() -> client.fetch(GITHUB_ID, "octocat"));

		assertThat(thrown).isInstanceOf(GrassFetchException.class);
		assertThat(((GrassFetchException) thrown).failureKey()).isEqualTo("API_ERROR/502");
		assertThat(requests).hasSize(1);
	}

	@Test
	void 아이디의_주인이_다르면_IDENTITY_MISMATCH이고_나머지는_부르지_않는다() {
		Throwable thrown = catchThrowable(() -> client.fetch(1L, "octocat"));

		assertThat(((GrassFetchException) thrown).getReason()).isEqualTo(HoldReason.IDENTITY_MISMATCH);
		assertThat(requests).hasSize(1);
	}

	@Test
	void 아이디_형식이_틀리면_부르지_않는다() {
		for (String login : new String[] { null, "", "../orgs", "a/b", "a".repeat(40) }) {
			Throwable thrown = catchThrowable(() -> client.fetch(GITHUB_ID, login));
			assertThat(((GrassFetchException) thrown).getReason()).isEqualTo(HoldReason.IDENTITY_MISMATCH);
		}
		assertThat(requests).isEmpty();
	}

}
