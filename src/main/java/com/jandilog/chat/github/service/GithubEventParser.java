package com.jandilog.chat.github.service;

import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import tools.jackson.databind.JsonNode;

import com.jandilog.chat.domain.RepoNewsKind;

// 웹훅 이벤트를 봇 메시지로 바꾼다 (기능명세서 12장 알리는 사건)
// issues: opened·closed·reopened·assigned, issue_comment: created, pull_request: opened·ready_for_review·closed·reopened,
// pull_request_review: 승인·고칠 점, release: published, deployment_status: 운영 배포의 성공·실패. 그 밖은 무시
public final class GithubEventParser {

	static final int TITLE_MAX_LENGTH = 100;
	// GitHub 아이디 상한. 앱 봇 아이디(이름[bot])도 이 안에 든다
	public static final int LOGIN_MAX_LENGTH = 39;
	// 채팅 메시지 상한과 같다 (기능명세서 12장 메시지 4000자)
	static final int CONTENT_MAX_LENGTH = 4000;
	private static final String GITHUB_URL_PREFIX = "https://github.com/";

	private static final int RELEASE_URL_MAX_LENGTH = 500;
	private static final Pattern RELEASE_URL = Pattern.compile("[A-Za-z0-9:/._~%+@-]+");

	private static final Map<String, String> ISSUE_VERBS = Map.of(
			"opened", "열었어요",
			"closed", "닫았어요",
			"reopened", "다시 열었어요");
	// 초안은 알리지 않으므로 초안을 풀 때도 올렸다고 알린다
	private static final Map<String, String> PULL_REQUEST_VERBS = Map.of(
			"opened", "올렸어요",
			"ready_for_review", "올렸어요",
			"reopened", "다시 열었어요");

	private GithubEventParser() {
	}

	// 처리 결과
	public sealed interface Result permits Ping, Ignored, Accepted {
	}

	public record Ping() implements Result {
	}

	public record Ignored() implements Result {
	}

	public record Accepted(GithubNewsEvent event) implements Result {
	}

	// 필요한 값이 빠진 본문이면 IllegalArgumentException
	public static Result parse(String eventType, JsonNode payload) {
		if ("ping".equals(eventType)) {
			return new Ping();
		}
		if ("issues".equals(eventType)) {
			return parseIssues(payload);
		}
		if ("issue_comment".equals(eventType)) {
			return parseIssueComment(payload);
		}
		if ("pull_request".equals(eventType)) {
			return parsePullRequest(payload);
		}
		if ("pull_request_review".equals(eventType)) {
			return parsePullRequestReview(payload);
		}
		if ("release".equals(eventType)) {
			return parseRelease(payload);
		}
		if ("deployment_status".equals(eventType)) {
			return parseDeploymentStatus(payload);
		}
		return new Ignored();
	}

	// 본문의 repository.full_name. 없으면 null
	public static String repoFullName(JsonNode payload) {
		JsonNode name = payload == null ? null : payload.path("repository").path("full_name");
		return name != null && name.isString() ? name.asString() : null;
	}

	private static Result parseIssues(JsonNode payload) {
		String action = payload.path("action").asString("");
		String verb = ISSUE_VERBS.get(action);
		if (verb == null && !"assigned".equals(action)) {
			return new Ignored();
		}
		Issue issue = issue(payload);
		String actor = login(payload.path("sender").path("login"));
		String content;
		if (verb != null) {
			content = actor + "님이 이슈 #" + issue.number() + " '" + issue.title() + "'" + objectParticle(issue.title())
					+ " " + verb;
		} else {
			String assignee = login(payload.path("assignee").path("login"));
			content = actor + "님이 이슈 #" + issue.number() + " '" + issue.title() + "'의 담당자로 "
					+ assignee + "님을 지정했어요";
		}
		return accepted(payload, "issues." + action, issue, actor, content);
	}

	private static Result parseIssueComment(JsonNode payload) {
		if (!"created".equals(payload.path("action").asString(""))) {
			return new Ignored();
		}
		// PR 댓글도 issue_comment로 온다. 이슈 댓글만 알린다
		if (payload.path("issue").has("pull_request")) {
			return new Ignored();
		}
		Issue issue = issue(payload);
		String actor = login(payload.path("comment").path("user").path("login"));
		String content = actor + "님이 이슈 #" + issue.number() + " '" + issue.title() + "'에 댓글을 달았어요";
		return accepted(payload, "issue_comment.created", issue, actor, content);
	}

	private static Result parsePullRequest(JsonNode payload) {
		JsonNode pull = payload.path("pull_request");
		String action = payload.path("action").asString("");
		String verb = PULL_REQUEST_VERBS.get(action);
		if ("closed".equals(action)) {
			boolean merged = pull.path("merged").asBoolean(false);
			action = merged ? "merged" : "closed";
			verb = merged ? "병합했어요" : "병합하지 않고 닫았어요";
		}
		if (verb == null || pull.path("draft").asBoolean(false)) {
			return new Ignored();
		}
		String actor = login(payload.path("sender").path("login"));
		return pullRequest(payload, "pull_request." + action, actor, "", " " + verb);
	}

	// 고칠 점 없이 글만 남긴 리뷰는 올리지 않는다
	private static Result parsePullRequestReview(JsonNode payload) {
		String state = payload.path("review").path("state").asString("").toLowerCase(Locale.ROOT);
		if (!"submitted".equals(payload.path("action").asString(""))
				|| !("approved".equals(state) || "changes_requested".equals(state))) {
			return new Ignored();
		}
		String actor = login(payload.path("review").path("user").path("login"));
		return "approved".equals(state) ? pullRequest(payload, "pull_request_review.approved", actor, "", " 승인했어요")
				: pullRequest(payload, "pull_request_review.changes_requested", actor, "에", " 고칠 점을 남겼어요");
	}

	// particle이 비었으면 제목 끝 글자에 맞는 을/를을 붙인다
	private static Result pullRequest(JsonNode payload, String event, String actor, String particle, String verb) {
		JsonNode pull = payload.path("pull_request");
		int number = number(pull.path("number"));
		String title = title(pull.path("title").asString(""));
		String repo = repo(payload);
		String content = actor + "님이 PR #" + number + " '" + title + "'"
				+ (particle.isEmpty() ? objectParticle(title) : particle) + verb;
		return accepted(RepoNewsKind.PULL_REQUEST, repo, event, number, title,
				githubUrl(pull.path("html_url").asString(""), repo, "/pull/" + number), actor, content);
	}

	private static Result parseRelease(JsonNode payload) {
		if (!"published".equals(payload.path("action").asString(""))) {
			return new Ignored();
		}
		JsonNode release = payload.path("release");
		String title = title(release.path("name").asString(""));
		if (title.isEmpty()) {
			title = title(release.path("tag_name").asString(""));
		}
		if (title.isEmpty()) {
			throw new IllegalArgumentException("release.tag_name 없음");
		}
		String repo = repo(payload);
		String actor = login(payload.path("sender").path("login"));
		String url = releaseUrl(release.path("html_url").asString(""), repo);
		return accepted(RepoNewsKind.RELEASE, repo, "release.published", null, title, url, actor,
				actor + "님이 릴리스 '" + title + "'" + objectParticle(title) + " 냈어요");
	}

	private static Result parseDeploymentStatus(JsonNode payload) {
		String state = payload.path("deployment_status").path("state").asString("");
		boolean success = "success".equals(state);
		if (!(success || "failure".equals(state) || "error".equals(state)) || !isProduction(payload)) {
			return new Ignored();
		}
		String repo = repo(payload);
		return accepted(RepoNewsKind.DEPLOYMENT, repo, "deployment_status." + (success ? "success" : "failure"), null,
				null, isAscii(repo) ? GITHUB_URL_PREFIX + repo + "/deployments" : null,
				login(payload.path("sender").path("login")), success ? "운영 배포가 끝났어요" : "운영 배포가 실패했어요");
	}

	// GitHub의 운영 표시(production_environment)는 켜지 않고 쓰는 곳이 많아 환경 이름도 본다.
	// Vercel은 프로젝트가 여럿이면 'Production – 이름'으로 보낸다. 곧 지울 환경은 운영이 아니다
	private static boolean isProduction(JsonNode payload) {
		JsonNode deployment = payload.path("deployment");
		if (deployment.path("transient_environment").asBoolean(false)) {
			return false;
		}
		String environment = deployment.path("environment").asString("").strip().toLowerCase(Locale.ROOT);
		return deployment.path("production_environment").asBoolean(false) || environment.equals("prod")
				|| environment.equals("production") || environment.startsWith("production ");
	}

	private static Result accepted(JsonNode payload, String event, Issue issue, String actor, String content) {
		String repo = repo(payload);
		return accepted(RepoNewsKind.ISSUE, repo, event, issue.number(), issue.title(),
				issueUrl(issue.url(), repo, issue.number()), actor, content);
	}

	private static Result accepted(RepoNewsKind kind, String repo, String event, Integer number, String title,
			String url, String actor, String content) {
		return new Accepted(new GithubNewsEvent(kind, repo, event, number, title, url, actor,
				truncate(content, CONTENT_MAX_LENGTH)));
	}

	private static String repo(JsonNode payload) {
		String repo = repoFullName(payload);
		if (repo == null) {
			throw new IllegalArgumentException("repository.full_name 없음");
		}
		return repo;
	}

	private record Issue(int number, String title, String url) {
	}

	private static Issue issue(JsonNode payload) {
		JsonNode issue = payload.path("issue");
		return new Issue(number(issue.path("number")), title(issue.path("title").asString("")),
				issue.path("html_url").asString(""));
	}

	// 이슈 · PR 번호. 없거나 1보다 작으면 잘못된 본문
	public static int number(JsonNode node) {
		if (!node.canConvertToInt() || node.asInt() <= 0) {
			throw new IllegalArgumentException("번호 없음");
		}
		return node.asInt();
	}

	// 제목은 제어·서식 글자를 정리하고 앞 100자만 (S2-C02)
	public static String title(String raw) {
		return truncate(clean(raw), TITLE_MAX_LENGTH);
	}

	// GitHub 아이디는 제어·서식 글자를 정리하고 39자까지. 비었으면 잘못된 본문 (S2-C02)
	static String login(JsonNode node) {
		String login = truncate(clean(node.asString("")), LOGIN_MAX_LENGTH);
		if (login.isEmpty()) {
			throw new IllegalArgumentException("필수 값 없음");
		}
		return login;
	}

	// 화면 링크는 연결한 레포의 그 이슈 주소(https://github.com/{레포}/issues/{번호}, 대소문자 무시)만 남긴다 (S2-C03).
	// 비교는 ASCII만: 비ASCII 글자가 있으면 버리고 Locale.ROOT로 소문자를 맞춘다. ı·İ·ſ가 i·s와 같게 보이던 우회 (S2-C13)
	static String issueUrl(String raw, String repo, long number) {
		return githubUrl(raw, repo, "/issues/" + number);
	}

	// 레포 주소 뒤에 path가 붙은 주소와 같을 때만 남긴다
	private static String githubUrl(String raw, String repo, String path) {
		if (raw == null || !isAscii(raw)) {
			return null;
		}
		String expected = GITHUB_URL_PREFIX + repo + path;
		return raw.toLowerCase(Locale.ROOT).equals(expected.toLowerCase(Locale.ROOT)) ? raw : null;
	}

	// 태그 이름에는 여러 글자가 들어가 앞부분과 쓸 수 있는 글자만 본다. 아니면 그 레포의 릴리스 목록
	private static String releaseUrl(String raw, String repo) {
		if (!isAscii(repo)) {
			return null;
		}
		String releases = GITHUB_URL_PREFIX + repo + "/releases";
		String prefix = (releases + "/tag/").toLowerCase(Locale.ROOT);
		return raw.length() <= RELEASE_URL_MAX_LENGTH && RELEASE_URL.matcher(raw).matches() && !raw.contains("..")
				&& raw.toLowerCase(Locale.ROOT).startsWith(prefix) ? raw : releases;
	}

	private static boolean isAscii(String value) {
		return value.chars().allMatch(c -> c < 0x80);
	}

	// 줄바꿈·탭은 빈 칸으로, 그 밖의 제어 문자(Cc)·서식 문자(Cf, 방향 바꾸기·제로폭)·줄/문단 구분자와
	// 짝이 없는 서로게이트(MongoDB가 거부)는 지우고 빈 칸을 하나로 모은다
	public static String clean(String raw) {
		StringBuilder out = new StringBuilder(Math.min(raw.length(), 4 * CONTENT_MAX_LENGTH));
		boolean space = false;
		for (int i = 0; i < raw.length() && out.length() < 4 * CONTENT_MAX_LENGTH;) {
			int cp = raw.codePointAt(i);
			i += Character.charCount(cp);
			int type = Character.getType(cp);
			if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
				space = true;
				continue;
			}
			if (type == Character.CONTROL || type == Character.FORMAT || type == Character.LINE_SEPARATOR
					|| type == Character.PARAGRAPH_SEPARATOR || type == Character.SURROGATE) {
				continue;
			}
			if (space && !out.isEmpty()) {
				out.append(' ');
			}
			space = false;
			out.appendCodePoint(cp);
		}
		return out.toString();
	}

	public static String truncate(String value, int maxLength) {
		if (value.codePointCount(0, value.length()) <= maxLength) {
			return value;
		}
		return value.substring(0, value.offsetByCodePoints(0, maxLength));
	}

	// 제목 끝 글자의 받침으로 을/를을 고른다. 한글·숫자가 아니면 을(를)
	static String objectParticle(String title) {
		if (title.isEmpty()) {
			return "을(를)";
		}
		int last = title.codePointBefore(title.length());
		if (last >= 0xAC00 && last <= 0xD7A3) {
			return (last - 0xAC00) % 28 == 0 ? "를" : "을";
		}
		if (last >= '0' && last <= '9') {
			// 영·일·삼·육·칠·팔은 받침이 있다
			return "013678".indexOf(last) >= 0 ? "을" : "를";
		}
		return "을(를)";
	}

}
