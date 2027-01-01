package com.jandilog.profile.github;

import java.net.http.HttpClient;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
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
import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.service.GrassFetchException;

// 프로필 GitHub 공개 정보 조회. 서버 토큰으로 요청 세 번:
// 1) GraphQL 레포(본인 소유 공개, 최근 푸시순 30개)·고정 레포(6개)
// 2) GraphQL Projects(v2, 최근 갱신순 100개를 받아 공개만 세고 앞 20개를 둔다. 100개도 연결 요청 1번이라 1포인트)
// 3) REST GET /users/{login}/orgs (인증과 상관없이 공개 멤버십만 주는 곳, 30개, login 오름차순으로 다시 정렬).
// Projects는 따로 불러 read:project 권한 오류가 레포까지 실패시키지 않게 한다.
// 비공개 레포(isPrivate·visibility)와 비공개 프로젝트(public)는 응답 값으로 한 번 더 거른다
@Component
public class GitHubProfileHttpClient implements GitHubProfileClient {

	private static final Logger log = LoggerFactory.getLogger(GitHubProfileHttpClient.class);
	private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

	static final int REPOSITORY_LIMIT = 30;
	static final int PINNED_LIMIT = 6;
	static final int ORGANIZATION_LIMIT = 30;
	static final int PROJECT_LIMIT = 20;
	// 공개 프로젝트 수를 세려고 받는 개수. totalCount는 토큰 주인이 볼 수 있는 비공개까지 세서 쓰지 않는다
	static final int PROJECT_FETCH = 100;

	static final String GITHUB_URL_PREFIX = "https://github.com/";
	static final String AVATAR_URL_PREFIX = "https://avatars.githubusercontent.com/";
	// GitHub 아이디 규칙(영문·숫자·하이픈 39자). REST 경로에 넣기 전에 확인한다
	private static final Pattern LOGIN = Pattern.compile("[A-Za-z0-9-]{1,39}");
	// 언어 색. 화면이 style에 쓰므로 #rrggbb만 받는다
	private static final Pattern COLOR = Pattern.compile("#[0-9A-Fa-f]{6}");

	private static final String REPOSITORY_FIELDS = "name nameWithOwner url description isPrivate visibility isFork"
			+ " stargazerCount forkCount pushedAt primaryLanguage { name color } owner { __typename }";

	static final String REPOSITORY_QUERY = "query($login: String!) { user(login: $login) { databaseId"
			+ " repositories(first: " + REPOSITORY_LIMIT + ", privacy: PUBLIC, ownerAffiliations: [OWNER],"
			+ " orderBy: {field: PUSHED_AT, direction: DESC}) { totalCount nodes { " + REPOSITORY_FIELDS + " } }"
			+ " pinnedItems(first: " + PINNED_LIMIT + ", types: [REPOSITORY]) { nodes { ... on Repository { "
			+ REPOSITORY_FIELDS + " } } } } }";

	static final String PROJECT_QUERY = "query($login: String!) { user(login: $login) { databaseId"
			+ " projectsV2(first: " + PROJECT_FETCH + ", orderBy: {field: UPDATED_AT, direction: DESC}) {"
			+ " nodes { title url shortDescription closed updatedAt public } } } }";

	private final RestClient graphql;
	private final RestClient rest;

	public GitHubProfileHttpClient(GrassProperties properties, GitHubCallCounter callCounter) {
		JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(
				HttpClient.newBuilder().connectTimeout(properties.timeout()).build());
		requestFactory.setReadTimeout(properties.timeout());
		// 토큰은 헤더로만 보낸다. 리다이렉트는 따라가지 않는다(JDK 기본)
		this.graphql = RestClient.builder()
				.baseUrl(properties.githubGraphqlUrl())
				.requestFactory(requestFactory)
				.requestInitializer(callCounter)
				.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + properties.githubApiToken())
				.defaultHeader(HttpHeaders.USER_AGENT, "jandilog")
				.defaultHeader(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE)
				.build();
		this.rest = RestClient.builder()
				.baseUrl(restBaseUrl(properties.githubGraphqlUrl()))
				.requestFactory(requestFactory)
				.requestInitializer(callCounter)
				.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + properties.githubApiToken())
				.defaultHeader(HttpHeaders.USER_AGENT, "jandilog")
				.defaultHeader(HttpHeaders.ACCEPT, "application/vnd.github+json")
				.defaultHeader("X-GitHub-Api-Version", "2022-11-28")
				.build();
	}

	// https://api.github.com/graphql → https://api.github.com
	static String restBaseUrl(String graphqlUrl) {
		String base = graphqlUrl.endsWith("/") ? graphqlUrl.substring(0, graphqlUrl.length() - 1) : graphqlUrl;
		return base.endsWith("/graphql") ? base.substring(0, base.length() - "/graphql".length()) : base;
	}

	@Override
	public GitHubProfileData fetch(Long githubId, String githubLogin) {
		if (githubLogin == null || !LOGIN.matcher(githubLogin).matches()) {
			throw new GrassFetchException(HoldReason.IDENTITY_MISMATCH, "GitHub 아이디가 올바르지 않아요");
		}
		Repositories repositories = parseRepositories(postGraphql(REPOSITORY_QUERY, githubLogin), githubId);
		Section<GitHubProject> projects = fetchProjects(githubId, githubLogin);
		Section<GitHubOrganization> organizations = fetchOrganizations(githubLogin);
		return new GitHubProfileData(repositories.items(), repositories.totalCount(), repositories.pinned(),
				organizations.status(), organizations.items(), projects.status(), projects.items(),
				projects.count());
	}

	record Repositories(List<GitHubRepository> items, int totalCount, List<GitHubRepository> pinned) {
	}

	// count는 Projects의 공개 수. 조직과 실패 때는 null
	record Section<T>(GitHubSectionStatus status, List<T> items, Integer count) {

		Section(GitHubSectionStatus status, List<T> items) {
			this(status, items, null);
		}

		static <T> Section<T> failed(GitHubSectionStatus status) {
			return new Section<>(status, List.of());
		}

	}

	private String postGraphql(String query, String githubLogin) {
		try {
			return graphql.post()
					.contentType(MediaType.APPLICATION_JSON)
					.body(Map.of("query", query, "variables", Map.of("login", githubLogin)))
					.retrieve()
					.body(String.class);
		}
		catch (RestClientResponseException e) {
			int status = e.getStatusCode().value();
			log.warn("GitHub 프로필 조회 HTTP 오류 status={}", status);
			throw new GrassFetchException(HoldReason.API_ERROR, status, "GitHub 응답 상태 " + status, e);
		}
		catch (RestClientException e) {
			log.warn("GitHub 프로필 조회 통신 실패 type={}", e.getClass().getSimpleName());
			throw new GrassFetchException(HoldReason.API_ERROR, "GitHub 통신에 실패했어요", e);
		}
	}

	// 레포·고정 레포. 사용자 없음·다른 계정이면 IDENTITY_MISMATCH
	static Repositories parseRepositories(String body, Long githubId) {
		JsonNode root = readJson(body);
		JsonNode errors = root.path("errors");
		if (errors.isArray() && !errors.isEmpty()) {
			if (hasErrorType(errors, "NOT_FOUND")) {
				throw new GrassFetchException(HoldReason.IDENTITY_MISMATCH, "GitHub에서 사용자를 찾지 못했어요");
			}
			log.warn("GitHub 프로필 조회 GraphQL 오류 type={}", errors.get(0).path("type").asString("unknown"));
			throw new GrassFetchException(HoldReason.API_ERROR, "GitHub가 오류를 돌려줬어요");
		}
		JsonNode user = root.path("data").path("user");
		if (!user.isObject()) {
			throw new GrassFetchException(HoldReason.API_ERROR, "GitHub 응답에 사용자 정보가 없어요");
		}
		if (!sameAccount(user, githubId)) {
			throw new GrassFetchException(HoldReason.IDENTITY_MISMATCH, "GitHub 아이디의 주인이 회원 계정과 달라요");
		}
		JsonNode repositories = user.path("repositories");
		JsonNode totalCount = repositories.path("totalCount");
		if (!repositories.path("nodes").isArray() || !totalCount.isIntegralNumber()
				|| !user.path("pinnedItems").path("nodes").isArray()) {
			throw new GrassFetchException(HoldReason.API_ERROR, "GitHub 응답에 레포 목록이 없어요");
		}
		return new Repositories(repositoriesOf(repositories.path("nodes"), REPOSITORY_LIMIT),
				Math.max(0, totalCount.asInt()), repositoriesOf(user.path("pinnedItems").path("nodes"), PINNED_LIMIT));
	}

	private Section<GitHubProject> fetchProjects(Long githubId, String githubLogin) {
		try {
			return parseProjects(postGraphql(PROJECT_QUERY, githubLogin), githubId);
		}
		catch (GrassFetchException e) {
			// 401·403은 토큰 권한 문제로 본다(read:project 없음)
			Integer status = e.getHttpStatus();
			if (status != null && (status == 401 || status == 403)) {
				return Section.failed(GitHubSectionStatus.NO_PERMISSION);
			}
			return Section.failed(GitHubSectionStatus.ERROR);
		}
	}

	// 권한 오류(INSUFFICIENT_SCOPES·FORBIDDEN)는 NO_PERMISSION, 나머지 오류는 ERROR. 공개(public=true)만 세고 앞 20개를 둔다.
	// 받은 100개 안의 공개 수를 count로 준다(100개를 넘는 프로젝트는 세지 않는다)
	static Section<GitHubProject> parseProjects(String body, Long githubId) {
		JsonNode root;
		try {
			root = readJson(body);
		}
		catch (GrassFetchException e) {
			return Section.failed(GitHubSectionStatus.ERROR);
		}
		JsonNode errors = root.path("errors");
		if (errors.isArray() && !errors.isEmpty()) {
			if (hasErrorType(errors, "INSUFFICIENT_SCOPES") || hasErrorType(errors, "FORBIDDEN")) {
				log.warn("GitHub Projects 조회 권한이 없어요(서버 토큰에 read:project 필요)");
				return Section.failed(GitHubSectionStatus.NO_PERMISSION);
			}
			log.warn("GitHub Projects 조회 GraphQL 오류 type={}", errors.get(0).path("type").asString("unknown"));
			return Section.failed(GitHubSectionStatus.ERROR);
		}
		JsonNode user = root.path("data").path("user");
		JsonNode nodes = user.path("projectsV2").path("nodes");
		if (!user.isObject() || !sameAccount(user, githubId) || !nodes.isArray()) {
			return Section.failed(GitHubSectionStatus.ERROR);
		}
		List<GitHubProject> projects = new ArrayList<>();
		int publicCount = 0;
		int seen = 0;
		for (JsonNode node : nodes) {
			if (seen++ >= PROJECT_FETCH) {
				break;
			}
			// 토큰 주인이 볼 수 있는 남의 비공개 프로젝트를 거른다
			if (!node.path("public").isBoolean() || !node.path("public").asBoolean()) {
				continue;
			}
			String url = githubUrl(node.path("url"));
			String title = text(node.path("title"));
			String updatedAt = time(node.path("updatedAt"));
			if (url == null || title == null || updatedAt == null || !node.path("closed").isBoolean()) {
				continue;
			}
			publicCount++;
			if (projects.size() < PROJECT_LIMIT) {
				projects.add(new GitHubProject(title, url, text(node.path("shortDescription")),
						node.path("closed").asBoolean(), updatedAt));
			}
		}
		return new Section<>(GitHubSectionStatus.OK, projects, publicCount);
	}

	private Section<GitHubOrganization> fetchOrganizations(String githubLogin) {
		String body;
		try {
			body = rest.get()
					.uri("/users/{login}/orgs?per_page={limit}", githubLogin, ORGANIZATION_LIMIT)
					.retrieve()
					.body(String.class);
		}
		catch (RestClientResponseException e) {
			log.warn("GitHub 조직 조회 HTTP 오류 status={}", e.getStatusCode().value());
			return Section.failed(GitHubSectionStatus.ERROR);
		}
		catch (RestClientException e) {
			log.warn("GitHub 조직 조회 통신 실패 type={}", e.getClass().getSimpleName());
			return Section.failed(GitHubSectionStatus.ERROR);
		}
		return parseOrganizations(body);
	}

	// REST 응답 배열. 주소는 login으로 만든다(응답의 url은 API 주소). login 오름차순(대소문자 무시)으로 준다
	static Section<GitHubOrganization> parseOrganizations(String body) {
		JsonNode root;
		try {
			root = readJson(body);
		}
		catch (GrassFetchException e) {
			return Section.failed(GitHubSectionStatus.ERROR);
		}
		if (!root.isArray()) {
			return Section.failed(GitHubSectionStatus.ERROR);
		}
		List<GitHubOrganization> organizations = new ArrayList<>();
		for (JsonNode node : root) {
			if (organizations.size() >= ORGANIZATION_LIMIT) {
				break;
			}
			String login = text(node.path("login"));
			if (login == null || !LOGIN.matcher(login).matches()) {
				continue;
			}
			organizations.add(new GitHubOrganization(login, GITHUB_URL_PREFIX + login,
					prefixed(node.path("avatar_url"), AVATAR_URL_PREFIX)));
		}
		organizations.sort(Comparator.comparing(GitHubOrganization::login, String.CASE_INSENSITIVE_ORDER)
				.thenComparing(GitHubOrganization::login));
		return new Section<>(GitHubSectionStatus.OK, organizations);
	}

	// 공개 레포만. 주소가 GitHub가 아니거나 필수 값이 빠진 항목은 버린다. 고정 목록의 레포가 아닌 항목(빈 객체)도 버린다
	private static List<GitHubRepository> repositoriesOf(JsonNode nodes, int limit) {
		List<GitHubRepository> repositories = new ArrayList<>();
		for (JsonNode node : nodes) {
			if (repositories.size() >= limit) {
				break;
			}
			if (!isPublic(node)) {
				continue;
			}
			String name = text(node.path("name"));
			String nameWithOwner = text(node.path("nameWithOwner"));
			String url = githubUrl(node.path("url"));
			if (name == null || nameWithOwner == null || url == null) {
				continue;
			}
			JsonNode language = node.path("primaryLanguage");
			repositories.add(new GitHubRepository(nameWithOwner, name, url, text(node.path("description")),
					text(language.path("name")), color(language.path("color")), count(node.path("stargazerCount")),
					count(node.path("forkCount")), node.path("isFork").asBoolean(false),
					time(node.path("pushedAt")), ownerIsOrganization(node)));
		}
		return repositories;
	}

	// isPrivate가 false이고 visibility가 PUBLIC일 때만 공개로 본다. 둘 중 하나라도 없으면 버린다
	static boolean isPublic(JsonNode repository) {
		JsonNode isPrivate = repository.path("isPrivate");
		return isPrivate.isBoolean() && !isPrivate.asBoolean()
				&& "PUBLIC".equals(repository.path("visibility").asString(null));
	}

	// 레포 주인이 조직일 때만 true. 없거나 모르는 값은 false
	private static boolean ownerIsOrganization(JsonNode repository) {
		return "Organization".equals(text(repository.path("owner").path("__typename")));
	}

	// 확인할 수 없으면(회원 숫자 id나 응답 databaseId가 없음) 다른 계정으로 본다(fail-closed)
	static boolean sameAccount(JsonNode user, Long githubId) {
		JsonNode databaseId = user.path("databaseId");
		return githubId != null && databaseId.isIntegralNumber() && databaseId.asLong() == githubId;
	}

	static String color(JsonNode node) {
		String value = text(node);
		return value != null && COLOR.matcher(value).matches() ? value : null;
	}

	static boolean hasErrorType(JsonNode errors, String type) {
		for (JsonNode error : errors) {
			if (type.equals(error.path("type").asString(""))) {
				return true;
			}
		}
		return false;
	}

	private static JsonNode readJson(String body) {
		if (body == null || body.isBlank()) {
			throw new GrassFetchException(HoldReason.API_ERROR, "GitHub 응답이 비었어요");
		}
		try {
			return OBJECT_MAPPER.readTree(body);
		}
		catch (JacksonException e) {
			throw new GrassFetchException(HoldReason.API_ERROR, "GitHub 응답을 읽지 못했어요", e);
		}
	}

	static String text(JsonNode node) {
		return node.isString() ? node.asString() : null;
	}

	static String githubUrl(JsonNode node) {
		return prefixed(node, GITHUB_URL_PREFIX);
	}

	// 화면이 링크·이미지로 바로 쓰는 값이라 정한 주소로 시작할 때만 받는다
	static String prefixed(JsonNode node, String prefix) {
		String value = text(node);
		return value != null && value.startsWith(prefix) && value.length() > prefix.length() ? value : null;
	}

	static int count(JsonNode node) {
		return node.isIntegralNumber() && node.asLong() >= 0 && node.asLong() <= Integer.MAX_VALUE ? node.asInt() : 0;
	}

	// GitHub 시각(UTC ISO-8601)을 KST ISO-8601로. 없거나 읽지 못하면 null
	static String time(JsonNode node) {
		String value = text(node);
		if (value == null) {
			return null;
		}
		try {
			Instant instant = OffsetDateTime.parse(value).toInstant();
			return KstFormats.of(instant);
		}
		catch (DateTimeParseException e) {
			return null;
		}
	}

}
