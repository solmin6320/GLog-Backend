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
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import com.jandilog.common.config.GrassProperties;
import com.jandilog.common.github.GitHubCallCounter;
import com.jandilog.testsupport.judgment.CallCounts;
import com.jandilog.profile.github.RepositoryFetchException.Kind;
import com.sun.net.httpserver.HttpServer;

// 로컬 HttpServer를 GitHub 대신 세워 레포 첫 화면 요청 네 번과 거르기·자르기를 확인한다
class RepositoryViewHttpClientTest {

	private static final String TOKEN = "ghp_unitTestOnlyToken0123456789AbCdEf";
	private static final long GITHUB_ID = 583231L;
	private static final String SHA = "a".repeat(40);
	private static final String REPO = "/repos/octocat/open";
	private static final String REF = REPO + "/git/ref/heads/main";
	private static final String TREE = REPO + "/git/trees/" + SHA;
	private static final String README = REPO + "/readme";
	private static final ObjectMapper MAPPER = new ObjectMapper();

	private record Reply(int status, String body, Map<String, String> headers) {
	}

	private HttpServer server;
	private ExecutorService executor;
	private RepositoryViewHttpClient client;
	private final GitHubCallCounter callCounter = new GitHubCallCounter(Clock.systemUTC());
	private final Map<String, Reply> replies = new ConcurrentHashMap<>();
	private final List<String> requests = new CopyOnWriteArrayList<>();
	private final List<String> tokens = new CopyOnWriteArrayList<>();

	@BeforeEach
	void startServer() throws IOException {
		reply(REPO, 200, repo(Map.of()));
		reply(REF, 200, Map.of("object", Map.of("sha", SHA, "type", "commit")));
		reply(TREE, 200, tree(List.of(node("README.md", "blob", 12), node("src", "tree", null),
				node("LICENSE", "blob", 1000), node("app", "tree", null))));
		reply(README, 200, readme("README.md", "# 안녕 <b>x</b>"));
		server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
		executor = Executors.newCachedThreadPool();
		server.setExecutor(executor);
		server.createContext("/", exchange -> {
			String path = exchange.getRequestURI().getRawPath();
			String query = exchange.getRequestURI().getRawQuery();
			requests.add(query == null ? path : path + "?" + query);
			tokens.add(exchange.getRequestHeaders().getFirst("Authorization"));
			Reply reply = replies.getOrDefault(path, new Reply(404, "{}", Map.of()));
			byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
			reply.headers().forEach(exchange.getResponseHeaders()::add);
			exchange.sendResponseHeaders(reply.status(), bytes.length);
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(bytes);
			}
		});
		server.start();
		client = new RepositoryViewHttpClient(new GrassProperties(TOKEN,
				"http://127.0.0.1:" + server.getAddress().getPort() + "/graphql", Duration.ofSeconds(5)), callCounter);
	}

	@AfterEach
	void stopServer() {
		server.stop(0);
		executor.shutdownNow();
	}

	private void reply(String path, int status, Object body) {
		replies.put(path, new Reply(status, write(body), Map.of()));
	}

	private static String write(Object body) {
		try {
			return MAPPER.writeValueAsString(body);
		}
		catch (JacksonException e) {
			throw new IllegalStateException(e);
		}
	}

	private static Map<String, Object> repo(Map<String, Object> changes) {
		Map<String, Object> repo = new HashMap<>(Map.of("private", false, "visibility", "public", "fork", false,
				"default_branch", "main", "owner", Map.of("id", GITHUB_ID)));
		repo.putAll(changes);
		return repo;
	}

	private static Map<String, Object> node(String path, String type, Integer size) {
		Map<String, Object> node = new HashMap<>(Map.of("path", path, "type", type, "mode", "100644"));
		if (size != null) {
			node.put("size", size);
		}
		return node;
	}

	private static Map<String, Object> tree(List<Map<String, Object>> nodes) {
		return Map.of("tree", nodes, "truncated", false);
	}

	private static Map<String, Object> readme(String path, String text) {
		return Map.of("type", "file", "path", path, "encoding", "base64", "content",
				Base64.getMimeEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8)));
	}

	static GitHubRepository repository(String name, boolean fork, String pushedAt) {
		return new GitHubRepository("octocat/" + name, name, "https://github.com/octocat/" + name, null, null, null, 0,
				0, fork, pushedAt, false);
	}

	private RepositoryFirstView fetch() {
		return client.fetch(GITHUB_ID, repository("open", false, null));
	}

	private Kind failure() {
		return catchThrowableOfType(RepositoryFetchException.class, this::fetch).getKind();
	}

	@Test
	void 요청_네_번으로_커밋_기준_첫_화면을_받고_README는_원문_그대로다() {
		RepositoryFirstView view = fetch();

		assertThat(view.defaultBranch()).isEqualTo("main");
		assertThat(view.commitSha()).isEqualTo(SHA);
		assertThat(view.entries()).extracting(RepositoryEntry::name).containsExactly("app", "src", "LICENSE",
				"README.md");
		assertThat(view.entries().get(0)).isEqualTo(new RepositoryEntry("app", RepositoryEntryType.DIRECTORY, null));
		assertThat(view.entries().get(3)).isEqualTo(new RepositoryEntry("README.md", RepositoryEntryType.FILE, 12));
		assertThat(view.entriesTruncated()).isFalse();
		assertThat(view.licenseFileName()).isEqualTo("LICENSE");
		assertThat(view.readme()).isEqualTo(new RepositoryReadme("README.md", "# 안녕 <b>x</b>", false));
		assertThat(requests).containsExactly(REPO, REF, TREE, README + "?ref=" + SHA);
		assertThat(tokens).containsOnly("Bearer " + TOKEN);
		assertThat(CallCounts.of(callCounter)).isEqualTo("GRAPHQL 0 REST 4");
	}

	@Test
	void 비공개_남의_것_포크_여부가_다른_레포는_GONE이고_더_부르지_않는다() {
		for (Map<String, Object> change : List.<Map<String, Object>>of(Map.of("private", true),
				Map.of("visibility", "internal"), Map.of("owner", Map.of("id", 1)), Map.of("owner", Map.of()),
				Map.of("fork", true))) {
			requests.clear();
			reply(REPO, 200, repo(change));

			assertThat(failure()).as("%s", change).isEqualTo(Kind.GONE);
			assertThat(requests).containsExactly(REPO);
		}
	}

	@Test
	void 없거나_이름이_바뀐_레포는_GONE이고_리다이렉트를_따라가지_않는다() {
		for (int status : new int[] { 301, 404, 451 }) {
			requests.clear();
			replies.put(REPO, new Reply(status, "{}", Map.of("Location", "/repositories/1")));

			assertThat(failure()).isEqualTo(Kind.GONE);
			assertThat(requests).containsExactly(REPO);
		}
	}

	@Test
	void 한도와_토큰_문제는_STOP이고_그_밖은_FAILED다() {
		replies.put(REPO, new Reply(429, "{}", Map.of()));
		assertThat(failure()).isEqualTo(Kind.STOP);
		replies.put(REPO, new Reply(401, "{}", Map.of()));
		assertThat(failure()).isEqualTo(Kind.STOP);
		replies.put(REPO, new Reply(403, "{}", Map.of("x-ratelimit-remaining", "0")));
		assertThat(failure()).isEqualTo(Kind.STOP);
		replies.put(REPO, new Reply(403, "{}", Map.of("retry-after", "60")));
		assertThat(failure()).isEqualTo(Kind.STOP);
		replies.put(REPO, new Reply(403, "{}", Map.of("x-ratelimit-remaining", "10")));
		assertThat(failure()).isEqualTo(Kind.FAILED);
		replies.put(REPO, new Reply(502, "{}", Map.of()));
		assertThat(failure()).isEqualTo(Kind.FAILED);
	}

	@Test
	void 커밋이_없는_레포는_빈_첫_화면이다() {
		reply(REF, 409, Map.of());

		assertThat(fetch()).isEqualTo(RepositoryFirstView.empty("main"));
	}

	@Test
	void 슬래시와_중괄호가_있는_기본_브랜치도_경로로_부른다() {
		reply(REPO, 200, repo(Map.of("default_branch", "release/{v}#1")));
		reply(REPO + "/git/ref/heads/release/%7Bv%7D%231", 200, Map.of("object", Map.of("sha", SHA)));

		assertThat(fetch().defaultBranch()).isEqualTo("release/{v}#1");
	}

	@Test
	void README가_없으면_null이고_1MB를_넘어_내용이_없으면_빈_글에_잘림이다() {
		reply(README, 404, Map.of());
		assertThat(fetch().readme()).isNull();

		reply(README, 200, Map.of("type", "file", "path", "README.md", "encoding", "none", "content", ""));
		assertThat(fetch().readme()).isEqualTo(new RepositoryReadme("README.md", "", true));
	}

	@Test
	void README는_100KB에서_글자를_깨지_않고_자른다() {
		reply(README, 200, readme("README.md", "가".repeat(40_000)));

		RepositoryReadme readme = fetch().readme();

		assertThat(readme.truncated()).isTrue();
		assertThat(readme.text()).isEqualTo("가".repeat(RepositoryViewHttpClient.README_MAX_BYTES / 3));

		String exact = "a".repeat(RepositoryViewHttpClient.README_MAX_BYTES);
		reply(README, 200, readme("README.md", exact));
		assertThat(fetch().readme()).isEqualTo(new RepositoryReadme("README.md", exact, false));
	}

	@Test
	void 항목은_500개에서_자르고_LICENSE는_자르기_전에_찾는다() {
		List<Map<String, Object>> nodes = new ArrayList<>();
		for (int i = 0; i < 500; i++) {
			nodes.add(node("a%03d".formatted(i), "blob", 1));
		}
		nodes.add(node("LICENCE.md", "blob", 1));
		reply(TREE, 200, tree(nodes));

		RepositoryFirstView view = fetch();

		assertThat(view.entries()).hasSize(500);
		assertThat(view.entriesTruncated()).isTrue();
		assertThat(view.licenseFileName()).isEqualTo("LICENCE.md");
	}

	@Test
	void 심볼릭_링크와_서브모듈을_구분하고_LICENSE_폴더는_라이선스가_아니다() {
		Map<String, Object> link = node("link", "blob", 3);
		link.put("mode", "120000");
		reply(TREE, 200, tree(List.of(link, node("lib", "commit", null), node("LICENSES", "tree", null),
				node("license", "tree", null))));

		RepositoryFirstView view = fetch();

		assertThat(view.entries()).extracting(RepositoryEntry::type).containsExactly(RepositoryEntryType.DIRECTORY,
				RepositoryEntryType.DIRECTORY, RepositoryEntryType.SUBMODULE, RepositoryEntryType.SYMLINK);
		assertThat(view.licenseFileName()).isNull();
	}

	@Test
	void 응답이_2MB를_넘으면_TOO_LARGE이고_JSON이_아니면_FAILED다() {
		replies.put(TREE, new Reply(200, "x".repeat(RepositoryViewHttpClient.BODY_MAX_BYTES + 1), Map.of()));
		assertThat(failure()).isEqualTo(Kind.TOO_LARGE);
		replies.put(TREE, new Reply(200, "<html>", Map.of()));
		assertThat(failure()).isEqualTo(Kind.FAILED);
	}

	@Test
	void fork가_불리언이_아니면_0이_아닌_정수와_true_문자열만_포크로_본다() {
		for (Object fork : List.of(Map.of(), List.of(1), "", "abc", "1", 0, 1.5, "false")) {
			reply(REPO, 200, repo(Map.of("fork", fork)));
			assertThat(fetch().defaultBranch()).as("%s", fork).isEqualTo("main");
		}
		for (Object fork : List.of(1, "true")) {
			reply(REPO, 200, repo(Map.of("fork", fork)));
			assertThat(failure()).as("%s", fork).isEqualTo(Kind.GONE);
		}
	}

	@Test
	void 파일_mode가_문자열이_아니면_일반_파일이고_숫자는_글자로_읽는다() {
		for (Object mode : List.of(Map.of(), List.of("120000"), true)) {
			reply(TREE, 200, tree(List.of(nodeWithMode(mode))));
			assertThat(fetch().entries()).as("%s", mode).extracting(RepositoryEntry::type)
					.containsExactly(RepositoryEntryType.FILE);
		}
		reply(TREE, 200, tree(List.of(nodeWithMode(120000))));
		assertThat(fetch().entries()).extracting(RepositoryEntry::type).containsExactly(RepositoryEntryType.SYMLINK);
	}

	private static Map<String, Object> nodeWithMode(Object mode) {
		Map<String, Object> node = node("link", "blob", 3);
		node.put("mode", mode);
		return node;
	}

	@Test
	void README의_type이나_encoding이_문자열이_아니면_없음_또는_빈_글이다() {
		for (Object value : List.of(Map.of(), List.of("file"), 1)) {
			reply(README, 200, Map.of("type", value, "path", "README.md", "encoding", "base64", "content", ""));
			assertThat(fetch().readme()).as("type %s", value).isNull();

			reply(README, 200, Map.of("type", "file", "path", "README.md", "encoding", value, "content", ""));
			assertThat(fetch().readme()).as("encoding %s", value)
					.isEqualTo(new RepositoryReadme("README.md", "", true));
		}
	}

	@Test
	void 이름_형식이_틀리면_부르지_않는다() {
		for (String name : new String[] { "..", ".", "a/b", "a b", "" }) {
			RepositoryFetchException e = catchThrowableOfType(RepositoryFetchException.class,
					() -> client.fetch(GITHUB_ID, repository(name, false, null)));
			assertThat(e.getKind()).isEqualTo(Kind.GONE);
		}
		assertThat(requests).isEmpty();
	}

}
