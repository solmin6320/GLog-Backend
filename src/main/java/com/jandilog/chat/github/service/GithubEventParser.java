package com.jandilog.chat.github.service;

import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;

// 웹훅 이벤트를 봇 메시지로 바꾼다 (기능명세서 12장 알리는 사건)
// issues: opened·closed·reopened·assigned, issue_comment: created. 그 밖은 무시
public final class GithubEventParser {

	static final int TITLE_MAX_LENGTH = 100;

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
		return name != null && name.isTextual() ? name.asText() : null;
	}

	private static Result parseIssues(JsonNode payload) {
		String action = payload.path("action").asText("");
		String verb = ISSUE_VERBS.get(action);
		if (verb == null && !"assigned".equals(action)) {
			return new Ignored();
		}
		Issue issue = issue(payload);
		String actor = requiredText(payload.path("sender").path("login"));
		String content;
		if (verb != null) {
			content = actor + "님이 이슈 #" + issue.number() + " '" + issue.title() + "'" + objectParticle(issue.title())
					+ " " + verb;
		} else {
			String assignee = requiredText(payload.path("assignee").path("login"));
			content = actor + "님이 이슈 #" + issue.number() + " '" + issue.title() + "'의 담당자로 "
					+ assignee + "님을 지정했어요";
		}
		return accepted(payload, "issues." + action, issue, actor, content);
	}

	private static Result parseIssueComment(JsonNode payload) {
		if (!"created".equals(payload.path("action").asText(""))) {
			return new Ignored();
		}
		// PR 댓글도 issue_comment로 온다. 이슈 댓글만 알린다
		if (payload.path("issue").has("pull_request")) {
			return new Ignored();
		}
		Issue issue = issue(payload);
		String actor = requiredText(payload.path("comment").path("user").path("login"));
		String content = actor + "님이 이슈 #" + issue.number() + " '" + issue.title() + "'에 댓글을 달았어요";
		return accepted(payload, "issue_comment.created", issue, actor, content);
	}

	private static Result accepted(JsonNode payload, String event, Issue issue, String actor, String content) {
		String repo = repoFullName(payload);
		if (repo == null) {
			throw new IllegalArgumentException("repository.full_name 없음");
		}
		return new Accepted(new GithubIssueEvent(repo, event, issue.number(), issue.title(), issue.url(), actor, content));
	}

	private record Issue(long number, String title, String url) {
	}

	private static Issue issue(JsonNode payload) {
		JsonNode issue = payload.path("issue");
		JsonNode number = issue.path("number");
		if (!number.canConvertToLong() || number.asLong() <= 0) {
			throw new IllegalArgumentException("issue.number 없음");
		}
		return new Issue(number.asLong(), title(issue.path("title").asText("")), httpsUrl(issue.path("html_url")));
	}

	// 이슈 제목은 줄바꿈을 빈 칸으로 바꾸고 앞 100자만
	static String title(String raw) {
		String flat = raw.replaceAll("[\\r\\n\\t]+", " ").strip();
		if (flat.codePointCount(0, flat.length()) <= TITLE_MAX_LENGTH) {
			return flat;
		}
		return flat.substring(0, flat.offsetByCodePoints(0, TITLE_MAX_LENGTH));
	}

	// 화면 링크로 쓰므로 https 주소만 남긴다
	private static String httpsUrl(JsonNode node) {
		String url = node.asText("");
		return url.startsWith("https://") ? url : null;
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

	private static String requiredText(JsonNode node) {
		String value = node.asText("");
		if (value.isBlank()) {
			throw new IllegalArgumentException("필수 값 없음");
		}
		return value;
	}

}
