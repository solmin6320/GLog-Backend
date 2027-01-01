package com.jandilog.profile.github;

import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

import org.springframework.http.HttpHeaders;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.jandilog.common.config.GrassProperties;
import com.jandilog.common.github.GitHubCallCounter;
import com.jandilog.profile.github.RepositoryFetchException.Kind;

// 레포 하나에 REST 네 번: 레포 정보 → 기본 브랜치 커밋 → 그 커밋의 맨 위 트리 → 같은 커밋의 README.
// 리다이렉트(이름 변경)는 따라가지 않고 없는 레포로 본다
@Component
public class RepositoryViewHttpClient implements RepositoryViewClient {

	private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

	static final int ENTRY_LIMIT = 500;
	static final int README_MAX_BYTES = 100 * 1024;
	// 응답 본문 상한. GitHub README API는 1MB까지 base64로 준다
	static final int BODY_MAX_BYTES = 2 * 1024 * 1024;

	private static final Pattern OWNER = Pattern.compile("[A-Za-z0-9-]{1,39}");
	private static final Pattern NAME = Pattern.compile("[A-Za-z0-9._-]{1,100}");
	private static final Pattern SHA = Pattern.compile("[0-9a-f]{40,64}");
	private static final Pattern LICENSE = Pattern.compile("(?:UN)?LICEN[SC]E(?:[.-].*)?|COPYING(?:[.-].*)?",
			Pattern.CASE_INSENSITIVE);

	private final RestClient rest;

	public RepositoryViewHttpClient(GrassProperties properties, GitHubCallCounter callCounter) {
		JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(
				HttpClient.newBuilder().connectTimeout(properties.timeout()).build());
		requestFactory.setReadTimeout(properties.timeout());
		this.rest = RestClient.builder()
				.baseUrl(GitHubProfileHttpClient.restBaseUrl(properties.githubGraphqlUrl()))
				.requestFactory(requestFactory)
				.requestInitializer(callCounter)
				.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + properties.githubApiToken())
				.defaultHeader(HttpHeaders.USER_AGENT, "jandilog")
				.defaultHeader(HttpHeaders.ACCEPT, "application/vnd.github+json")
				.defaultHeader("X-GitHub-Api-Version", "2022-11-28")
				.build();
	}

	private record Reply(int status, byte[] body) {
	}

	@Override
	public RepositoryFirstView fetch(Long githubId, GitHubRepository repository) {
		String[] parts = repository.nameWithOwner().split("/", -1);
		if (parts.length != 2 || !OWNER.matcher(parts[0]).matches() || !isRepositoryName(parts[1])
				|| !parts[1].equals(repository.name())) {
			throw new RepositoryFetchException(Kind.GONE, "레포 이름이 올바르지 않아요");
		}
		String owner = parts[0];
		String name = parts[1];

		String branch = defaultBranch(get("/repos/{owner}/{name}", owner, name), githubId, repository);
		String sha = commitSha(getRef(owner, name, branch));
		if (sha == null) {
			return RepositoryFirstView.empty(branch);
		}
		Entries entries = entries(json(get("/repos/{owner}/{name}/git/trees/{sha}", owner, name, sha), "파일 목록"));
		RepositoryReadme readme = readme(get("/repos/{owner}/{name}/readme?ref={sha}", owner, name, sha));
		return new RepositoryFirstView(branch, sha, entries.items(), entries.truncated(), readme, entries.license());
	}

	static boolean isRepositoryName(String name) {
		return name != null && NAME.matcher(name).matches() && !name.equals(".") && !name.equals("..");
	}

	// 브랜치 이름의 /는 경로로 두고 나머지는 변수로 넣어 인코딩한다
	private Reply getRef(String owner, String name, String branch) {
		List<Object> variables = new ArrayList<>(List.of(owner, name));
		StringBuilder path = new StringBuilder("/repos/{owner}/{name}/git/ref/heads");
		for (String segment : branch.split("/", -1)) {
			path.append("/{b").append(variables.size()).append('}');
			variables.add(segment);
		}
		return get(path.toString(), variables.toArray());
	}

	private Reply get(String path, Object... variables) {
		try {
			return rest.get().uri(path, variables).exchange((request, response) -> {
				int status = response.getStatusCode().value();
				if (stops(status, response.getHeaders())) {
					throw new RepositoryFetchException(Kind.STOP, "GitHub 한도나 토큰 문제예요 status=" + status);
				}
				if (status != 200) {
					return new Reply(status, new byte[0]);
				}
				return new Reply(status, readLimited(response.getBody().readNBytes(BODY_MAX_BYTES + 1)));
			});
		}
		catch (RestClientException e) {
			throw new RepositoryFetchException(Kind.FAILED, "GitHub 통신에 실패했어요", e);
		}
	}

	private static byte[] readLimited(byte[] body) throws IOException {
		if (body.length > BODY_MAX_BYTES) {
			throw new RepositoryFetchException(Kind.TOO_LARGE, "GitHub 응답이 너무 커요");
		}
		return body;
	}

	// 401은 토큰, 429와 한도 표시가 있는 403은 GitHub 한도. 한도 표시가 없는 403은 그 레포만의 문제로 본다
	private static boolean stops(int status, HttpHeaders headers) {
		return status == 401 || status == 429 || status == 403
				&& ("0".equals(headers.getFirst("x-ratelimit-remaining")) || headers.getFirst("retry-after") != null);
	}

	// 공개·본인 소유·포크 여부가 프로필 캐시와 같을 때만 기본 브랜치를 준다
	private static String defaultBranch(Reply reply, Long githubId, GitHubRepository repository) {
		int status = reply.status();
		if (status == 301 || status == 302 || status == 307 || status == 308 || status == 404 || status == 451) {
			throw new RepositoryFetchException(Kind.GONE, "레포가 없어요 status=" + status);
		}
		JsonNode root = json(reply, "레포 정보");
		JsonNode isPrivate = root.path("private");
		JsonNode ownerId = root.path("owner").path("id");
		boolean isPublic = isPrivate.isBoolean() && !isPrivate.asBoolean()
				&& "public".equals(root.path("visibility").asString(null));
		boolean isOwner = githubId != null && ownerId.isIntegralNumber() && ownerId.asLong() == githubId;
		if (!isPublic || !isOwner || root.path("fork").asBoolean(false) != repository.isFork()) {
			throw new RepositoryFetchException(Kind.GONE, "본인 소유 공개 레포가 아니에요");
		}
		String branch = root.path("default_branch").asString("");
		if (branch.isEmpty()) {
			throw new RepositoryFetchException(Kind.FAILED, "기본 브랜치를 읽지 못했어요");
		}
		return branch;
	}

	// 커밋이 없는 레포는 GitHub가 409로 답한다. 이때 null
	private static String commitSha(Reply reply) {
		if (reply.status() == 409) {
			return null;
		}
		String sha = json(reply, "기본 브랜치").path("object").path("sha").asString("");
		if (!SHA.matcher(sha).matches()) {
			throw new RepositoryFetchException(Kind.FAILED, "기본 브랜치 커밋을 읽지 못했어요");
		}
		return sha;
	}

	record Entries(List<RepositoryEntry> items, boolean truncated, String license) {
	}

	// 폴더 먼저, 이름순(대소문자 무시). LICENSE는 자르기 전 목록에서 찾는다
	static Entries entries(JsonNode root) {
		if (!root.path("tree").isArray()) {
			throw new RepositoryFetchException(Kind.FAILED, "파일 목록을 읽지 못했어요");
		}
		List<RepositoryEntry> items = new ArrayList<>();
		for (JsonNode node : root.path("tree")) {
			String name = node.path("path").asString("");
			RepositoryEntryType type = entryType(node);
			if (name.isEmpty() || type == null) {
				continue;
			}
			JsonNode size = node.path("size");
			items.add(new RepositoryEntry(name, type,
					type == RepositoryEntryType.FILE && size.canConvertToInt() ? size.asInt() : null));
		}
		items.sort(Comparator.comparing((RepositoryEntry entry) -> entry.type() != RepositoryEntryType.DIRECTORY)
				.thenComparing(RepositoryEntry::name, String.CASE_INSENSITIVE_ORDER)
				.thenComparing(RepositoryEntry::name));
		String license = items.stream()
				.filter(entry -> entry.type() == RepositoryEntryType.FILE && LICENSE.matcher(entry.name()).matches())
				.map(RepositoryEntry::name)
				.findFirst()
				.orElse(null);
		boolean truncated = root.path("truncated").asBoolean(false) || items.size() > ENTRY_LIMIT;
		return new Entries(items.size() > ENTRY_LIMIT ? items.subList(0, ENTRY_LIMIT) : items, truncated, license);
	}

	private static RepositoryEntryType entryType(JsonNode node) {
		return switch (node.path("type").asString("")) {
			case "tree" -> RepositoryEntryType.DIRECTORY;
			case "commit" -> RepositoryEntryType.SUBMODULE;
			case "blob" -> "120000".equals(node.path("mode").asString("")) ? RepositoryEntryType.SYMLINK
					: RepositoryEntryType.FILE;
			default -> null;
		};
	}

	// README가 없으면 null. 1MB를 넘어 GitHub가 내용을 주지 않으면 빈 글 + truncated
	private static RepositoryReadme readme(Reply reply) {
		if (reply.status() == 404) {
			return null;
		}
		JsonNode root = json(reply, "README");
		String path = root.path("path").asString("");
		if (path.isEmpty() || !"file".equals(root.path("type").asString(""))) {
			return null;
		}
		if (!"base64".equals(root.path("encoding").asString(""))) {
			return new RepositoryReadme(path, "", true);
		}
		byte[] content;
		try {
			content = Base64.getMimeDecoder().decode(root.path("content").asString(""));
		}
		catch (IllegalArgumentException e) {
			throw new RepositoryFetchException(Kind.FAILED, "README를 읽지 못했어요", e);
		}
		boolean truncated = content.length > README_MAX_BYTES;
		return new RepositoryReadme(path, new String(truncated ? cut(content) : content, StandardCharsets.UTF_8),
				truncated);
	}

	// UTF-8 글자 가운데서 자르지 않는다
	static byte[] cut(byte[] content) {
		int end = README_MAX_BYTES;
		while (end > README_MAX_BYTES - 4 && (content[end] & 0xC0) == 0x80) {
			end--;
		}
		return Arrays.copyOf(content, end);
	}

	private static JsonNode json(Reply reply, String what) {
		if (reply.status() != 200) {
			throw new RepositoryFetchException(Kind.FAILED, what + " 조회 실패 status=" + reply.status());
		}
		try {
			return OBJECT_MAPPER.readTree(reply.body());
		}
		catch (JacksonException e) {
			throw new RepositoryFetchException(Kind.FAILED, what + " 응답을 읽지 못했어요", e);
		}
	}

}
