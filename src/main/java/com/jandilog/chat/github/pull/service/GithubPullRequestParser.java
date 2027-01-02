package com.jandilog.chat.github.pull.service;

import static com.jandilog.common.time.TimeZones.KST;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import tools.jackson.databind.JsonNode;

import com.jandilog.chat.github.pull.service.PullRequestSnapshot.Reviewer;
import com.jandilog.chat.github.service.GithubEventParser;

// pull_request · pull_request_review 본문에서 PR의 지금 상태를 읽는다 (기능명세서 12장 '리뷰 기다리는 PR').
// 동작이 무엇이든 본문에 PR 전체가 실리므로 모두 읽는다
public final class GithubPullRequestParser {

	// 한 PR에서 저장할 리뷰어 상한
	static final int REVIEWER_LIMIT = 100;
	static final int TEAM_NAME_MAX_LENGTH = 100;
	// 지운 GitHub 계정의 이름
	private static final String GHOST = "ghost";
	private static final int MIN_YEAR = 2000;

	private GithubPullRequestParser() {
	}

	public static boolean supports(String eventType) {
		return "pull_request".equals(eventType) || "pull_request_review".equals(eventType);
	}

	// 필요한 값이 빠진 본문이면 IllegalArgumentException
	public static PullRequestSnapshot parse(String eventType, JsonNode payload, Instant now) {
		JsonNode pull = payload.path("pull_request");
		int number = GithubEventParser.number(pull.path("number"));
		String action = payload.path("action").asString("");
		Map<String, Reviewer> reviewers = new LinkedHashMap<>();
		pull.path("requested_reviewers").forEach(node -> add(reviewers, person(node)));
		pull.path("requested_teams").forEach(node -> add(reviewers, team(node)));
		// 부탁하거나 푼 사람은 본문에 따로 실린다. 목록과 어긋나면 이 값을 따른다
		Reviewer one = payload.has("requested_reviewer") ? person(payload.path("requested_reviewer"))
				: team(payload.path("requested_team"));
		if (one != null && "review_requested".equals(action)) {
			add(reviewers, one);
		} else if (one != null && "review_request_removed".equals(action)) {
			reviewers.remove(key(one));
		}
		long author = githubId(pull.path("user"));
		Long reviewedBy = null;
		if ("pull_request_review".equals(eventType) && "submitted".equals(action)) {
			long reviewer = githubId(payload.path("review").path("user"));
			// 올린 사람이 답하며 남긴 것은 리뷰로 보지 않는다
			if (reviewer > 0 && reviewer != author) {
				reviewedBy = reviewer;
				reviewers.remove(key(new Reviewer(false, reviewer, "")));
			}
		}
		boolean reviewable = "open".equals(pull.path("state").asString(""))
				&& !pull.path("draft").asBoolean(false);
		return new PullRequestSnapshot(number, GithubEventParser.title(pull.path("title").asString("")),
				name(pull.path("user").path("login"), GithubEventParser.LOGIN_MAX_LENGTH), author, reviewable,
				time(pull.path("created_at"), now), time(pull.path("updated_at"), now),
				List.copyOf(reviewers.values()), reviewedBy);
	}

	private static void add(Map<String, Reviewer> reviewers, Reviewer reviewer) {
		if (reviewer != null && reviewers.size() < REVIEWER_LIMIT) {
			reviewers.putIfAbsent(key(reviewer), reviewer);
		}
	}

	private static String key(Reviewer reviewer) {
		return (reviewer.githubTeam() ? "t" : "p") + reviewer.githubId();
	}

	private static Reviewer person(JsonNode node) {
		long id = githubId(node);
		return id <= 0 ? null : new Reviewer(false, id, name(node.path("login"), GithubEventParser.LOGIN_MAX_LENGTH));
	}

	private static Reviewer team(JsonNode node) {
		long id = githubId(node);
		return id <= 0 ? null : new Reviewer(true, id, name(node.path("name"), TEAM_NAME_MAX_LENGTH));
	}

	// 없으면 0
	private static long githubId(JsonNode node) {
		JsonNode id = node.path("id");
		return id.canConvertToLong() ? id.asLong() : 0;
	}

	private static String name(JsonNode node, int maxLength) {
		String name = GithubEventParser.truncate(GithubEventParser.clean(node.asString("")), maxLength);
		return name.isEmpty() ? GHOST : name;
	}

	private static LocalDateTime time(JsonNode node, Instant now) {
		try {
			Instant at = OffsetDateTime.parse(node.asString("")).toInstant();
			LocalDateTime time = LocalDateTime.ofInstant(at, KST).truncatedTo(ChronoUnit.SECONDS);
			if (time.getYear() >= MIN_YEAR && at.isBefore(now.plus(1, ChronoUnit.DAYS))) {
				return time;
			}
		} catch (DateTimeException e) {
			// 아래에서 같은 오류로 처리
		}
		throw new IllegalArgumentException("PR 시각이 잘못됨");
	}

}
