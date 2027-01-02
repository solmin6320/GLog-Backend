package com.jandilog.chat.github.pull;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalDateTime;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import com.jandilog.chat.github.pull.service.GithubPullRequestParser;
import com.jandilog.chat.github.pull.service.PullRequestSnapshot;
import com.jandilog.chat.github.pull.service.PullRequestSnapshot.Reviewer;

// 웹훅 본문에서 PR의 지금 상태 읽기 (기능명세서 12장 '리뷰 기다리는 PR')
class GithubPullRequestParserTest {

	private static final ObjectMapper JSON = new ObjectMapper();
	private static final Instant NOW = Instant.parse("2027-01-02T12:00:00Z");

	private static ObjectNode payload(String action) {
		ObjectNode payload = JSON.createObjectNode();
		payload.put("action", action);
		ObjectNode pull = payload.putObject("pull_request");
		pull.put("number", 7).put("title", "로그인\n고침").put("state", "open").put("draft", false)
				.put("created_at", "2027-01-01T00:00:00Z").put("updated_at", "2027-01-02T01:02:03Z");
		pull.putObject("user").put("login", "alice").put("id", 1);
		ArrayNode reviewers = pull.putArray("requested_reviewers");
		reviewers.addObject().put("login", "bob").put("id", 2);
		pull.putArray("requested_teams").addObject().put("name", "백엔드").put("id", 2);
		return payload;
	}

	private static ObjectNode pull(ObjectNode payload) {
		return (ObjectNode) payload.get("pull_request");
	}

	private static PullRequestSnapshot parse(String event, ObjectNode payload) {
		return GithubPullRequestParser.parse(event, payload, NOW);
	}

	@Test
	void 상태와_리뷰어를_읽고_시각은_KST로_바꾼다() {
		PullRequestSnapshot snapshot = parse("pull_request", payload("synchronize"));

		assertThat(snapshot.number()).isEqualTo(7);
		assertThat(snapshot.title()).isEqualTo("로그인 고침");
		assertThat(snapshot.authorLogin()).isEqualTo("alice");
		assertThat(snapshot.authorGithubId()).isEqualTo(1);
		assertThat(snapshot.reviewable()).isTrue();
		assertThat(snapshot.createdAt()).isEqualTo(LocalDateTime.of(2027, 1, 1, 9, 0));
		assertThat(snapshot.updatedAt()).isEqualTo(LocalDateTime.of(2027, 1, 2, 10, 2, 3));
		assertThat(snapshot.reviewers()).containsExactly(new Reviewer(false, 2, "bob"), new Reviewer(true, 2, "백엔드"));
		assertThat(snapshot.reviewedBy()).isNull();
	}

	@Test
	void 닫혔거나_초안이면_리뷰할_수_없다() {
		ObjectNode closed = payload("closed");
		pull(closed).put("state", "closed");
		ObjectNode draft = payload("converted_to_draft");
		pull(draft).put("draft", true);

		assertThat(parse("pull_request", closed).reviewable()).isFalse();
		assertThat(parse("pull_request", draft).reviewable()).isFalse();
	}

	@Test
	void 부탁하거나_푼_사람은_목록과_어긋나도_따른다() {
		ObjectNode requested = payload("review_requested");
		requested.putObject("requested_reviewer").put("login", "carol").put("id", 3);
		ObjectNode removed = payload("review_request_removed");
		removed.putObject("requested_reviewer").put("login", "bob").put("id", 2);
		ObjectNode team = payload("review_request_removed");
		team.putObject("requested_team").put("name", "백엔드").put("id", 2);

		assertThat(parse("pull_request", requested).reviewers()).contains(new Reviewer(false, 3, "carol")).hasSize(3);
		assertThat(parse("pull_request", removed).reviewers()).containsExactly(new Reviewer(true, 2, "백엔드"));
		assertThat(parse("pull_request", team).reviewers()).containsExactly(new Reviewer(false, 2, "bob"));
	}

	@Test
	void 리뷰한_사람은_목록에서_빼고_올린_사람의_답은_리뷰가_아니다() {
		ObjectNode reviewed = payload("submitted");
		reviewed.putObject("review").putObject("user").put("login", "bob").put("id", 2);
		ObjectNode reply = payload("submitted");
		reply.putObject("review").putObject("user").put("login", "alice").put("id", 1);
		ObjectNode dismissed = payload("dismissed");
		dismissed.putObject("review").putObject("user").put("login", "bob").put("id", 2);

		assertThat(parse("pull_request_review", reviewed).reviewedBy()).isEqualTo(2);
		assertThat(parse("pull_request_review", reviewed).reviewers()).containsExactly(new Reviewer(true, 2, "백엔드"));
		assertThat(parse("pull_request_review", reply).reviewedBy()).isNull();
		assertThat(parse("pull_request_review", reply).reviewers()).hasSize(2);
		assertThat(parse("pull_request_review", dismissed).reviewedBy()).isNull();
	}

	@Test
	void 지운_계정은_ghost로_보고_리뷰어는_100명까지만_읽는다() {
		ObjectNode payload = payload("edited");
		pull(payload).putNull("user");
		ArrayNode reviewers = pull(payload).putArray("requested_reviewers");
		for (int i = 1; i <= 150; i++) {
			reviewers.addObject().put("login", "u" + i).put("id", i);
		}

		PullRequestSnapshot snapshot = parse("pull_request", payload);

		assertThat(snapshot.authorLogin()).isEqualTo("ghost");
		assertThat(snapshot.reviewers()).hasSize(100);
	}

	@Test
	void 번호나_시각이_잘못된_본문은_거절한다() {
		ObjectNode noNumber = payload("opened");
		pull(noNumber).remove("number");
		assertThatThrownBy(() -> parse("pull_request", noNumber)).isInstanceOf(IllegalArgumentException.class);
		for (String time : new String[] { "", "어제", "1999-12-30T00:00:00Z", "2027-01-04T00:00:00Z",
				"+999999999-01-01T00:00:00Z" }) {
			ObjectNode payload = payload("opened");
			pull(payload).put("updated_at", time);
			assertThatThrownBy(() -> parse("pull_request", payload)).as(time)
					.isInstanceOf(IllegalArgumentException.class);
		}
	}

}
