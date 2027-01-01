package com.jandilog.profile.github;

import java.net.http.HttpClient;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.jandilog.common.config.GrassProperties;
import com.jandilog.common.github.GitHubCallCounter;
import com.jandilog.common.time.KstFormats;
import com.jandilog.profile.github.RepositoryFetchException.Kind;

// 회원 한 명에 GraphQL 한 번으로 레포 30개의 정보를 받는다. 프로필 조회와 따로 두어 실패해도 서로 영향이 없다.
// GitHub가 일부 필드만 못 주면 그 필드가 null로 오므로 그 구역만 못 받음(null)으로 남긴다
@Component
public class RepositoryInfoHttpClient implements RepositoryInfoClient {

	private static final Logger log = LoggerFactory.getLogger(RepositoryInfoHttpClient.class);
	private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

	static final int TOPIC_LIMIT = 20;
	static final int LANGUAGE_LIMIT = 5;
	// 초안을 세어 빼려고 받는 릴리스 수
	static final int RELEASE_FETCH = 100;

	private static final Pattern LOGIN = Pattern.compile("[A-Za-z0-9-]{1,39}");
	private static final String DEPLOYMENT = "first: 1, orderBy: {field: CREATED_AT, direction: DESC})"
			+ " { nodes { environment createdAt latestStatus { state createdAt } } }";

	private static final String FIELDS = " nameWithOwner isPrivate visibility homepageUrl stargazerCount forkCount pushedAt"
			+ " repositoryTopics(first: " + TOPIC_LIMIT + ") { nodes { topic { name } } }"
			+ " languages(first: " + LANGUAGE_LIMIT + ", orderBy: {field: SIZE, direction: DESC})"
			+ " { totalSize edges { size node { name color } } }"
			+ " latestRelease { tagName url publishedAt isDraft }"
			+ " releases(first: " + RELEASE_FETCH + ", orderBy: {field: CREATED_AT, direction: DESC})"
			+ " { totalCount nodes { tagName url publishedAt isDraft } }"
			+ " production: deployments(environments: [\"production\", \"Production\", \"PRODUCTION\"], " + DEPLOYMENT
			+ " pages: deployments(environments: [\"github-pages\"], " + DEPLOYMENT
			+ " recent: deployments(" + DEPLOYMENT;

	static final String QUERY = "query($login: String!) { user(login: $login) { databaseId"
			+ " repositories(first: " + GitHubProfileHttpClient.REPOSITORY_LIMIT
			+ ", privacy: PUBLIC, ownerAffiliations: [OWNER], orderBy: {field: PUSHED_AT, direction: DESC}) { nodes {"
			+ FIELDS + " } } } }";

	static final String ONE_QUERY = "query($owner: String!, $name: String!) { repository(owner: $owner, name: $name) {"
			+ " owner { ... on User { databaseId } }" + FIELDS + " } }";

	private final RestClient graphql;
	private final Clock clock;

	public RepositoryInfoHttpClient(GrassProperties properties, GitHubCallCounter callCounter, Clock clock) {
		JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(
				HttpClient.newBuilder().connectTimeout(properties.timeout()).build());
		requestFactory.setReadTimeout(properties.timeout());
		this.graphql = RestClient.builder()
				.baseUrl(properties.githubGraphqlUrl())
				.requestFactory(requestFactory)
				.requestInitializer(callCounter)
				.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + properties.githubApiToken())
				.defaultHeader(HttpHeaders.USER_AGENT, "jandilog")
				.defaultHeader(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE)
				.build();
		this.clock = clock;
	}

	@Override
	public Map<String, RepositoryInfo> fetch(Long githubId, String githubLogin) {
		if (githubLogin == null || !LOGIN.matcher(githubLogin).matches()) {
			throw new RepositoryFetchException(Kind.GONE, "GitHub 아이디가 올바르지 않아요");
		}
		return parse(post(QUERY, Map.of("login", githubLogin)), githubId, KstFormats.of(clock.instant()));
	}

	@Override
	public RepositoryInfo fetchOne(Long githubId, String nameWithOwner) {
		String[] parts = nameWithOwner.split("/", -1);
		if (parts.length != 2 || !LOGIN.matcher(parts[0]).matches()
				|| !RepositoryViewHttpClient.isRepositoryName(parts[1])) {
			throw new RepositoryFetchException(Kind.GONE, "레포 이름이 올바르지 않아요");
		}
		return parseOne(post(ONE_QUERY, Map.of("owner", parts[0], "name", parts[1])), githubId, nameWithOwner,
				KstFormats.of(clock.instant()));
	}

	private String post(String query, Map<String, Object> variables) {
		try {
			return graphql.post()
					.contentType(MediaType.APPLICATION_JSON)
					.body(Map.of("query", query, "variables", variables))
					.retrieve()
					.body(String.class);
		}
		catch (RestClientResponseException e) {
			int status = e.getStatusCode().value();
			// 401은 토큰, 403·429는 GitHub 한도
			throw new RepositoryFetchException(status == 401 || status == 403 || status == 429 ? Kind.STOP : Kind.FAILED,
					"GitHub 응답 상태 " + status, e);
		}
		catch (RestClientException e) {
			throw new RepositoryFetchException(Kind.FAILED, "GitHub 통신에 실패했어요", e);
		}
	}

	static Map<String, RepositoryInfo> parse(String body, Long githubId, String fetchedAt) {
		JsonNode root = readJson(body);
		JsonNode user = root.path("data").path("user");
		checkErrors(root.path("errors"), user, "GitHub에서 사용자를 찾지 못했어요");
		if (!GitHubProfileHttpClient.sameAccount(user, githubId)) {
			throw new RepositoryFetchException(Kind.GONE, "GitHub 아이디의 주인이 회원 계정과 달라요");
		}
		JsonNode nodes = user.path("repositories").path("nodes");
		if (!nodes.isArray()) {
			throw new RepositoryFetchException(Kind.FAILED, "GitHub 응답에 레포 목록이 없어요");
		}
		Map<String, RepositoryInfo> infos = new LinkedHashMap<>();
		for (JsonNode node : nodes) {
			String nameWithOwner = GitHubProfileHttpClient.text(node.path("nameWithOwner"));
			if (nameWithOwner != null && GitHubProfileHttpClient.isPublic(node)) {
				infos.put(nameWithOwner, info(node, fetchedAt));
			}
		}
		return infos;
	}

	// GitHub는 이름이 바뀐 레포를 새 이름으로 준다. 이름까지 같아야 그 레포로 본다
	static RepositoryInfo parseOne(String body, Long githubId, String nameWithOwner, String fetchedAt) {
		JsonNode root = readJson(body);
		JsonNode repository = root.path("data").path("repository");
		checkErrors(root.path("errors"), repository, "레포가 없어요");
		if (!GitHubProfileHttpClient.isPublic(repository)
				|| !GitHubProfileHttpClient.sameAccount(repository.path("owner"), githubId)
				|| !nameWithOwner.equals(GitHubProfileHttpClient.text(repository.path("nameWithOwner")))) {
			throw new RepositoryFetchException(Kind.GONE, "본인 소유 공개 레포가 아니에요");
		}
		return info(repository, fetchedAt);
	}

	// 사용자나 레포까지 왔으면 일부 필드만 실패한 것이라 이어서 읽는다
	private static void checkErrors(JsonNode errors, JsonNode target, String notFound) {
		if (GitHubProfileHttpClient.hasErrorType(errors, "RATE_LIMITED")
				|| GitHubProfileHttpClient.hasErrorType(errors, "RATE_LIMIT")) {
			throw new RepositoryFetchException(Kind.STOP, "GitHub 한도예요");
		}
		if (!target.isObject()) {
			throw GitHubProfileHttpClient.hasErrorType(errors, "NOT_FOUND")
					? new RepositoryFetchException(Kind.GONE, notFound)
					: new RepositoryFetchException(Kind.FAILED, "GitHub 응답에 찾는 정보가 없어요");
		}
		if (!errors.isEmpty()) {
			log.warn("레포 정보 일부를 받지 못했어요 count={} type={}", errors.size(),
					errors.get(0).path("type").asString("unknown"));
		}
	}

	private static RepositoryInfo info(JsonNode node, String fetchedAt) {
		String homepageUrl = GitHubProfileHttpClient.text(node.path("homepageUrl"));
		List<String> topics = new ArrayList<>();
		for (JsonNode topic : node.path("repositoryTopics").path("nodes")) {
			String name = GitHubProfileHttpClient.text(topic.path("topic").path("name"));
			if (name != null) {
				topics.add(name);
			}
		}
		return new RepositoryInfo(fetchedAt, homepageUrl == null || homepageUrl.isBlank() ? null : homepageUrl,
				topics, GitHubProfileHttpClient.count(node.path("stargazerCount")),
				GitHubProfileHttpClient.count(node.path("forkCount")),
				GitHubProfileHttpClient.time(node.path("pushedAt")), languages(node.path("languages")),
				releases(node), deployments(node));
	}

	private static RepositoryInfo.Languages languages(JsonNode languages) {
		if (!languages.path("edges").isArray() || !languages.path("totalSize").isIntegralNumber()) {
			return null;
		}
		List<RepositoryInfo.Language> items = new ArrayList<>();
		for (JsonNode edge : languages.path("edges")) {
			String name = GitHubProfileHttpClient.text(edge.path("node").path("name"));
			if (name != null && edge.path("size").isIntegralNumber()) {
				items.add(new RepositoryInfo.Language(name,
						GitHubProfileHttpClient.color(edge.path("node").path("color")), edge.path("size").asLong()));
			}
		}
		return new RepositoryInfo.Languages(languages.path("totalSize").asLong(), items);
	}

	// 토큰 주인의 레포에서는 초안도 오므로 수와 최신에서 뺀다. Latest가 없으면 가장 최근 공개 릴리스를 쓴다
	private static RepositoryInfo.Releases releases(JsonNode node) {
		JsonNode releases = node.path("releases");
		if (!releases.path("nodes").isArray() || !releases.path("totalCount").isIntegralNumber()) {
			return null;
		}
		int drafts = 0;
		RepositoryInfo.Release latest = release(node.path("latestRelease"));
		for (JsonNode release : releases.path("nodes")) {
			if (!isPublished(release)) {
				drafts++;
			}
			else if (latest == null) {
				latest = release(release);
			}
		}
		return new RepositoryInfo.Releases(Math.max(0, releases.path("totalCount").asInt() - drafts), latest);
	}

	// isDraft가 false일 때만 공개로 본다
	private static boolean isPublished(JsonNode release) {
		return release.path("isDraft").isBoolean() && !release.path("isDraft").asBoolean();
	}

	private static RepositoryInfo.Release release(JsonNode release) {
		String tagName = GitHubProfileHttpClient.text(release.path("tagName"));
		String url = GitHubProfileHttpClient.githubUrl(release.path("url"));
		return tagName == null || url == null || !isPublished(release) ? null
				: new RepositoryInfo.Release(tagName, url,
						GitHubProfileHttpClient.time(release.path("publishedAt")));
	}

	// production → github-pages → 가장 최근 순으로 하나. 앞 순서를 못 받았으면 뒤의 것으로 대신하지 않는다
	private static RepositoryInfo.Deployments deployments(JsonNode node) {
		for (String alias : List.of("production", "pages", "recent")) {
			JsonNode nodes = node.path(alias).path("nodes");
			if (!nodes.isArray()) {
				return null;
			}
			RepositoryInfo.Deployment deployment = deployment(nodes.path(0));
			if (deployment != null) {
				return new RepositoryInfo.Deployments(deployment);
			}
		}
		return new RepositoryInfo.Deployments(null);
	}

	private static RepositoryInfo.Deployment deployment(JsonNode node) {
		String environment = GitHubProfileHttpClient.text(node.path("environment"));
		JsonNode status = node.path("latestStatus");
		String updatedAt = GitHubProfileHttpClient.time(status.path("createdAt"));
		if (updatedAt == null) {
			updatedAt = GitHubProfileHttpClient.time(node.path("createdAt"));
		}
		return environment == null || updatedAt == null ? null
				: new RepositoryInfo.Deployment(environment,
						RepositoryDeploymentState.of(GitHubProfileHttpClient.text(status.path("state"))), updatedAt);
	}

	private static JsonNode readJson(String body) {
		if (body == null || body.isBlank()) {
			throw new RepositoryFetchException(Kind.FAILED, "GitHub 응답이 비었어요");
		}
		try {
			return OBJECT_MAPPER.readTree(body);
		}
		catch (JacksonException e) {
			throw new RepositoryFetchException(Kind.FAILED, "GitHub 응답을 읽지 못했어요", e);
		}
	}

}
