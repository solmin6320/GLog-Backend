package com.jandilog.chat.github.pull;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;

import com.jandilog.testsupport.chat.ChatNotifyIntegrationTest;

// PR 웹훅 통합 테스트 공통 바탕
abstract class PullRequestIntegrationTest extends ChatNotifyIntegrationTest {

	protected static final String SECRET = "3c".repeat(32);
	protected static final String REPO = "Jandi-Org/GLog";
	protected static final long OUTSIDER = 9_000_000_001L;

	private final List<String> deliveries = new ArrayList<>();

	protected record Linked(long leader, CreatedTeam team, long channelId, long linkId) {
	}

	@AfterEach
	void cleanDeliveries() {
		deliveries.forEach(id -> redis.delete("ghdelivery:" + id));
		deliveries.clear();
	}

	protected Linked linked() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long channelId = channel(team.id(), "소식");
		return new Linked(leader, team, channelId, link(team.id(), channelId, REPO, SECRET, leader));
	}

	protected int send(Linked linked, String event, String body) {
		String delivery = newDeliveryId();
		deliveries.add(delivery);
		return webhook(linked.linkId(), event, SECRET, delivery, body).status();
	}

	protected long githubIdOf(long memberId) {
		return jdbc.queryForObject("select github_id from member where id = ?", Long.class, memberId);
	}

	// 지금부터 secondsAgo초 전에 바뀐 PR
	protected static Pull pull(int number) {
		return new Pull(number, "로그인 고침", "open", false, 0, List.of());
	}

	protected record Pull(int number, String title, String state, boolean draft, int secondsAgo, List<Long> reviewers) {

		Pull reviewers(Long... ids) {
			return new Pull(number, title, state, draft, secondsAgo, Arrays.asList(ids));
		}

		Pull closed() {
			return new Pull(number, title, "closed", draft, secondsAgo, reviewers);
		}

		Pull asDraft() {
			return new Pull(number, title, state, true, secondsAgo, reviewers);
		}

		Pull ago(int seconds) {
			return new Pull(number, title, state, draft, seconds, reviewers);
		}

		String body(String action) {
			return body(action, "");
		}

		// extra는 본문 맨 바깥에 더할 값
		String body(String action, String extra) {
			Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
			return """
					{"action":"%s","repository":{"full_name":"%s"},"sender":{"login":"octo"},%s
					 "pull_request":{"number":%d,"title":"%s","state":"%s","draft":%s,
					  "html_url":"https://github.com/%s/pull/%d","created_at":"%s","updated_at":"%s",
					  "user":{"login":"octo","id":%d},"requested_teams":[],"requested_reviewers":[%s]}}
					""".formatted(action, REPO, extra, number, title, state, draft, REPO, number,
					now.minus(3, ChronoUnit.HOURS), now.minusSeconds(secondsAgo), OUTSIDER,
					reviewers.stream().map(id -> "{\"login\":\"gh" + id + "\",\"id\":" + id + "}")
							.collect(Collectors.joining(",")));
		}

		String review(String state, long reviewer) {
			return body("submitted", "\"review\":{\"state\":\"" + state + "\",\"user\":{\"login\":\"gh" + reviewer
					+ "\",\"id\":" + reviewer + "}},");
		}

	}

}
