package com.jandilog.chat.github.service;

import java.util.Locale;
import java.util.Map;

import tools.jackson.databind.JsonNode;

// 웹훅 이벤트를 봇 메시지로 바꾼다 (기능명세서 12장 알리는 사건)
// issues: opened·closed·reopened·assigned, issue_comment: created. 그 밖은 무시
public final class GithubEventParser {

	static final int TITLE_MAX_LENGTH = 100;
	// GitHub 아이디 상한. 앱 봇 아이디(이름[bot])도 이 안에 든다
	static final int LOGIN_MAX_LENGTH = 39;
	// 채팅 메시지 상한과 같다 (기능명세서 12장 메시지 4000자)
	static final int CONTENT_MAX_LENGTH = 4000;
	private static final String ISSUE_URL_PREFIX = "https://github.com/";

	private static final Map<String, String> ISSUE_VERBS = Map.of(
			"opened", "열었어요",
			"closed", "닫았어요",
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

	public record Accepted(GithubIssueEvent event) implements Result {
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

	private static Result accepted(JsonNode payload, String event, Issue issue, String actor, String content) {
		String repo = repoFullName(payload);
		if (repo == null) {
			throw new IllegalArgumentException("repository.full_name 없음");
		}
		String url = issueUrl(issue.url(), repo, issue.number());
		return new Accepted(new GithubIssueEvent(repo, event, issue.number(), issue.title(), url, actor,
				truncate(content, CONTENT_MAX_LENGTH)));
	}

	private record Issue(long number, String title, String url) {
	}

	private static Issue issue(JsonNode payload) {
		JsonNode issue = payload.path("issue");
		JsonNode number = issue.path("number");
		if (!number.canConvertToInt() || number.asInt() <= 0) {
			throw new IllegalArgumentException("issue.number 없음");
		}
		return new Issue(number.asLong(), title(issue.path("title").asString("")), issue.path("html_url").asString(""));
	}

	// 이슈 제목은 제어·서식 글자를 정리하고 앞 100자만 (S2-C02)
	static String title(String raw) {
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
		if (raw == null || !isAscii(raw)) {
			return null;
		}
		String expected = ISSUE_URL_PREFIX + repo + "/issues/" + number;
		return raw.toLowerCase(Locale.ROOT).equals(expected.toLowerCase(Locale.ROOT)) ? raw : null;
	}

	private static boolean isAscii(String value) {
		return value.chars().allMatch(c -> c < 0x80);
	}

	// 줄바꿈·탭은 빈 칸으로, 그 밖의 제어 문자(Cc)·서식 문자(Cf, 방향 바꾸기·제로폭)·줄/문단 구분자와
	// 짝이 없는 서로게이트(MongoDB가 거부)는 지우고 빈 칸을 하나로 모은다
	static String clean(String raw) {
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

	static String truncate(String value, int maxLength) {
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
