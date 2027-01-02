package com.jandilog.chat.github.pull;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import tools.jackson.databind.JsonNode;
import com.jandilog.chat.domain.ChatMessage;
import com.jandilog.chat.domain.RepoNewsKind;
import com.jandilog.chat.github.pull.service.ReviewOverdueService;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.notification.domain.Notification;
import com.jandilog.notification.domain.NotificationType;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;

// 리뷰 기다리는 PR 모으기·목록·알림과 소식 종류 고르기 (기능명세서 12장, DB명세서 1-20 · 1-23 · 1-24)
class ReviewRequestIntegrationTest extends PullRequestIntegrationTest {

	private static final String PAGE = """
			{ items { id teamId teamName repoFullName number title url author { login member { id } } waitingSince overdue
			  reviewers { person { login member { id nickname githubLogin profileImageUrl } } githubTeam requestedAt overdue } }
			  nextCursor }""";
	private static final String TEAM = "query($teamId: ID!, $after: String) { teamReviewRequests(teamId: $teamId, after: $after) "
			+ PAGE + " }";
	private static final String MINE = "query($after: String) { myReviewRequests(after: $after) " + PAGE
			+ " myReviewRequestCount }";
	private static final String CHANGE_NEWS = """
			mutation($linkId: ID!, $kinds: [RepoNewsKind!]!) {
			  changeTeamRepoNews(linkId: $linkId, newsKinds: $kinds) { newsKinds pullRequestSeenAt } }""";

	@Autowired
	private ReviewOverdueService overdueService;

	private List<JsonNode> teamItems(long memberId, long teamId) {
		GraphQlResponse response = gql(memberId, TEAM, Map.of("teamId", teamId));
		assertGraphQlOk(response);
		return list(response.data().path("teamReviewRequests").path("items"));
	}

	private JsonNode mine(long memberId) {
		GraphQlResponse response = gql(memberId, MINE);
		assertGraphQlOk(response);
		return response.data();
	}

	private static List<JsonNode> list(JsonNode array) {
		List<JsonNode> items = new ArrayList<>();
		array.forEach(items::add);
		return items;
	}

	private List<Notification> reviewNotices(long memberId) {
		return notificationsOf(memberId).stream().filter(n -> n.getPullRequestId() != null).toList();
	}

	private void shiftRequests(Linked linked, int hours) {
		jdbc.update("""
				update github_pull_request_reviewer set requested_at = requested_at - make_interval(hours => ?)
				where pull_request_id in (select id from github_pull_request where link_id = ?)
				""", hours, linked.linkId());
	}

	// ----- 부탁받기 -----

	@Test
	void 리뷰를_부탁받으면_목록과_종에_나오고_리뷰하면_사라지고_읽음이_된다() {
		Linked linked = linked();
		long bob = joinedMember(linked.team());
		long bobGithub = githubIdOf(bob);

		assertThat(send(linked, "pull_request", pull(7).reviewers(bobGithub, OUTSIDER + 1).body("opened"))).isEqualTo(200);

		JsonNode item = teamItems(linked.leader(), linked.team().id()).get(0);
		assertThat(item.path("number").asInt()).isEqualTo(7);
		assertThat(item.path("url").asString()).isEqualTo("https://github.com/" + REPO + "/pull/7");
		assertThat(item.path("author").path("login").asString()).isEqualTo("octo");
		assertThat(item.path("author").path("member").isNull()).isTrue();
		assertThat(item.path("overdue").asBoolean()).isFalse();
		assertThat(item.path("reviewers")).hasSize(2);
		assertThat(item.path("reviewers").path(0).path("person").path("member").path("id").asLong()).isEqualTo(bob);
		assertThat(item.path("reviewers").path(1).path("person").path("member").isNull()).isTrue();
		assertThat(mine(bob).path("myReviewRequestCount").asInt()).isEqualTo(1);
		assertThat(mine(bob).path("myReviewRequests").path("items")).hasSize(1);
		assertThat(mine(linked.leader()).path("myReviewRequestCount").asInt()).isZero();
		Notification notice = reviewNotices(bob).get(0);
		assertThat(notice.getType()).isEqualTo(NotificationType.REVIEW_REQUESTED);
		assertThat(notice.getPreview()).isEqualTo("GLog PR #7 '로그인 고침'");
		assertThat(notice.getUrl()).isEqualTo("https://github.com/" + REPO + "/pull/7");
		assertThat(notice.getChannelId()).isNull();
		assertThat(reviewNotices(linked.leader())).isEmpty();

		send(linked, "pull_request_review", pull(7).reviewers(bobGithub, OUTSIDER + 1).review("commented", bobGithub));

		assertThat(mine(bob).path("myReviewRequestCount").asInt()).isZero();
		assertThat(teamItems(bob, linked.team().id()).get(0).path("reviewers")).hasSize(1);
		assertThat(reviewNotices(bob)).singleElement().satisfies(n -> assertThat(n.getReadAt()).isNotNull());
	}

	@Test
	void 종_알림_목록에서_PR_주소를_본다() {
		Linked linked = linked();
		long bob = joinedMember(linked.team());
		send(linked, "pull_request", pull(7).reviewers(githubIdOf(bob)).body("review_requested"));
		awaitNotifications();

		GraphQlResponse response = gql(bob,
				"{ myNotifications { items { type teamName channelId messageId actor { id } preview url accessible } } }");

		assertGraphQlOk(response);
		JsonNode notice = list(response.data().path("myNotifications").path("items")).stream()
				.filter(n -> "REVIEW_REQUESTED".equals(n.path("type").asString())).findFirst().orElseThrow();
		assertThat(notice.path("url").asString()).isEqualTo("https://github.com/" + REPO + "/pull/7");
		assertThat(notice.path("teamName").asString()).isNotBlank();
		assertThat(notice.path("channelId").isNull()).isTrue();
	}

	@Test
	void 같은_사람을_다시_실어_보내도_알림은_한_번이고_다시_부탁하면_또_온다() {
		Linked linked = linked();
		long bob = joinedMember(linked.team());
		Long github = githubIdOf(bob);
		send(linked, "pull_request", pull(7).reviewers(github).ago(50).body("opened"));
		send(linked, "pull_request", pull(7).reviewers(github).ago(40).body("review_requested"));
		send(linked, "pull_request", pull(7).reviewers(github).ago(30).body("synchronize"));
		assertThat(reviewNotices(bob)).hasSize(1);

		send(linked, "pull_request_review", pull(7).ago(20).review("changes_requested", github));
		send(linked, "pull_request", pull(7).reviewers(github).ago(10).body("review_requested"));

		assertThat(reviewNotices(bob)).hasSize(2);
		assertThat(mine(bob).path("myReviewRequestCount").asInt()).isEqualTo(1);
	}

	@Test
	void 늦게_도착한_옛_소식은_지금_상태를_바꾸지_않는다() {
		Linked linked = linked();
		long bob = joinedMember(linked.team());
		Long github = githubIdOf(bob);
		send(linked, "pull_request", pull(7).closed().ago(10).body("closed"));

		send(linked, "pull_request", pull(7).reviewers(github).ago(60).body("opened"));

		assertThat(teamItems(bob, linked.team().id())).isEmpty();
		assertThat(reviewNotices(bob)).isEmpty();
	}

	@Test
	void 초안은_풀_때_부탁한_것으로_보고_닫으면_사라진다() {
		Linked linked = linked();
		long bob = joinedMember(linked.team());
		Long github = githubIdOf(bob);
		send(linked, "pull_request", pull(7).asDraft().reviewers(github).ago(50).body("opened"));
		assertThat(teamItems(bob, linked.team().id())).isEmpty();
		assertThat(reviewNotices(bob)).isEmpty();
		assertThat(messagesIn(linked.channelId())).isEmpty();

		send(linked, "pull_request", pull(7).reviewers(github).ago(40).body("ready_for_review"));
		assertThat(teamItems(bob, linked.team().id())).hasSize(1);
		assertThat(reviewNotices(bob)).hasSize(1);

		send(linked, "pull_request", pull(7).closed().reviewers(github).ago(30).body("closed"));
		assertThat(teamItems(bob, linked.team().id())).isEmpty();
		assertThat(reviewNotices(bob)).allSatisfy(n -> assertThat(n.getReadAt()).isNotNull());
	}

	@Test
	void 리뷰할_사람이_없는_PR은_목록에만_있고_누가_리뷰하면_빠진다() {
		Linked linked = linked();
		long bob = joinedMember(linked.team());
		send(linked, "pull_request", pull(7).ago(20).body("opened"));

		JsonNode item = teamItems(bob, linked.team().id()).get(0);
		assertThat(item.path("reviewers")).isEmpty();
		assertThat(reviewNotices(bob)).isEmpty();

		send(linked, "pull_request_review", pull(7).ago(10).review("commented", OUTSIDER));
		assertThat(teamItems(bob, linked.team().id())).as("올린 사람의 답은 리뷰가 아니다").hasSize(1);
		send(linked, "pull_request_review", pull(7).review("approved", githubIdOf(bob)));
		assertThat(teamItems(bob, linked.team().id())).isEmpty();
	}

	// ----- 오래된 부탁 -----

	@Test
	void 하루가_지나면_한_번만_알린다() {
		Linked linked = linked();
		long bob = joinedMember(linked.team());
		send(linked, "pull_request", pull(7).reviewers(githubIdOf(bob)).body("opened"));
		shiftRequests(linked, 23);
		overdueService.notifyOverdue();
		assertThat(reviewNotices(bob)).hasSize(1);

		shiftRequests(linked, 2);
		overdueService.notifyOverdue();
		overdueService.notifyOverdue();

		assertThat(reviewNotices(bob)).extracting(Notification::getType)
				.containsExactlyInAnyOrder(NotificationType.REVIEW_REQUESTED, NotificationType.REVIEW_OVERDUE);
		assertThat(mine(bob).path("myReviewRequests").path("items").path(0).path("reviewers").path(0).path("overdue")
				.asBoolean()).isTrue();
	}

	@Test
	void 팀을_나간_사람에게는_알리지_않고_내_목록에서도_빠진다() {
		Linked linked = linked();
		long bob = joinedMember(linked.team());
		send(linked, "pull_request", pull(7).reviewers(githubIdOf(bob)).body("opened"));
		awaitNotifications();
		leaveService.leave(bob, linked.team().id());
		shiftRequests(linked, 25);

		overdueService.notifyOverdue();

		assertThat(reviewNotices(bob)).hasSize(1);
		assertThat(mine(bob).path("myReviewRequestCount").asInt()).isZero();
		assertGraphQlError(gql(bob, TEAM, Map.of("teamId", linked.team().id())), ErrorCode.FORBIDDEN);
		assertThat(teamItems(linked.leader(), linked.team().id()).get(0).path("reviewers").path(0).path("person")
				.path("member").isNull()).isTrue();
	}

	@Test
	void 한_달_동안_소식이_없으면_목록에서_빠지고_정리할_때_지운다() {
		Linked linked = linked();
		long bob = joinedMember(linked.team());
		send(linked, "pull_request", pull(7).reviewers(githubIdOf(bob)).body("opened"));
		send(linked, "pull_request", pull(8).body("opened"));
		jdbc.update("update github_pull_request set last_seen_at = last_seen_at - interval '31 days' where link_id = ? and number = 7",
				linked.linkId());

		assertThat(teamItems(bob, linked.team().id())).extracting(n -> n.path("number").asInt()).containsExactly(8);
		assertThat(mine(bob).path("myReviewRequestCount").asInt()).isZero();
		overdueService.deleteOld();
		assertThat(jdbc.queryForList("select number from github_pull_request where link_id = ?", Integer.class,
				linked.linkId())).containsExactly(8);
	}

	// ----- 목록 -----

	@Test
	void 오래_기다린_것부터_20개씩_이어_읽는다() {
		Linked linked = linked();
		for (int number = 1; number <= 22; number++) {
			send(linked, "pull_request", pull(number).body("opened"));
		}
		// 번호가 클수록 오래 기다린 것으로. 같은 시각이 두 개씩 있다
		jdbc.update("update github_pull_request set waiting_since = now()::timestamp(0) - make_interval(mins => number / 2) where link_id = ?",
				linked.linkId());

		List<Integer> numbers = new ArrayList<>();
		String cursor = null;
		int pages = 0;
		do {
			Map<String, Object> variables = cursor == null ? Map.of("teamId", linked.team().id())
					: Map.of("teamId", linked.team().id(), "after", cursor);
			JsonNode page = gql(linked.leader(), TEAM, variables).data().path("teamReviewRequests");
			page.path("items").forEach(n -> numbers.add(n.path("number").asInt()));
			cursor = page.path("nextCursor").isNull() ? null : page.path("nextCursor").asString();
			pages++;
		} while (cursor != null);

		assertThat(pages).isEqualTo(2);
		assertThat(numbers).containsExactlyInAnyOrderElementsOf(IntStream.rangeClosed(1, 22).boxed().toList());
		assertThat(numbers.get(0)).isEqualTo(22);
		assertThat(numbers.get(21)).isEqualTo(1);
		assertGraphQlError(gql(linked.leader(), TEAM, Map.of("teamId", linked.team().id(), "after", "!!")),
				ErrorCode.INVALID_INPUT);
	}

	@Test
	void 팀원이_아니면_관리자도_볼_수_없고_없는_팀은_찾을_수_없다() {
		Linked linked = linked();

		assertGraphQlError(gql(member(), TEAM, Map.of("teamId", linked.team().id())), ErrorCode.FORBIDDEN);
		assertGraphQlError(gql(adminMember(), TEAM, Map.of("teamId", linked.team().id())), ErrorCode.FORBIDDEN);
		assertGraphQlError(gql(linked.leader(), TEAM, Map.of("teamId", 999_999_999)), ErrorCode.NOT_FOUND);
		assertThat(graphQl.post(null, MINE).hasErrors()).isTrue();
	}

	@Test
	void 연결을_해제하면_PR도_함께_지운다() {
		Linked linked = linked();
		send(linked, "pull_request", pull(7).reviewers(OUTSIDER + 1).body("opened"));

		assertGraphQlOk(gql(linked.leader(), "mutation($id: ID!) { unlinkTeamRepo(linkId: $id) }",
				Map.of("id", linked.linkId())));

		assertThat(jdbc.queryForObject("select count(*) from github_pull_request where link_id = ?", Long.class,
				linked.linkId())).isZero();
		assertThat(teamItems(linked.leader(), linked.team().id())).isEmpty();
	}

	@Test
	void 비었을_때_레포_연결과_PR_소식이_있는지_가른다() {
		String query = "query($teamId: ID!) { teamReviewRequests(teamId: $teamId) { ...P } myReviewRequests { ...P } }"
				+ " fragment P on PullRequestPage { items { id } hasRepoLink hasSeenPullRequest }";
		long leader = member();
		CreatedTeam empty = chatTeam(leader);
		assertHints(gql(leader, query, Map.of("teamId", empty.id())), false, false);

		Linked linked = linked();
		long bob = joinedMember(linked.team());
		assertHints(gql(bob, query, Map.of("teamId", linked.team().id())), true, false);
		send(linked, "pull_request", pull(7).closed().body("closed"));
		assertHints(gql(bob, query, Map.of("teamId", linked.team().id())), true, true);
	}

	private void assertHints(GraphQlResponse response, boolean hasRepoLink, boolean hasSeenPullRequest) {
		assertGraphQlOk(response);
		for (String field : List.of("teamReviewRequests", "myReviewRequests")) {
			JsonNode page = response.data().path(field);
			assertThat(page.path("items")).isEmpty();
			assertThat(page.path("hasRepoLink").asBoolean()).as(field).isEqualTo(hasRepoLink);
			assertThat(page.path("hasSeenPullRequest").asBoolean()).as(field).isEqualTo(hasSeenPullRequest);
		}
	}

	// ----- 채팅방 소식 -----

	@Test
	void PR_릴리스_배포_소식이_채널에_올라간다() {
		Linked linked = linked();
		send(linked, "pull_request", pull(7).body("opened"));
		send(linked, "release", """
				{"action":"published","repository":{"full_name":"%s"},"sender":{"login":"octo"},
				 "release":{"name":"","tag_name":"v1.0","html_url":"https://github.com/%s/releases/tag/v1.0"}}
				""".formatted(REPO, REPO));
		send(linked, "deployment_status", """
				{"action":"created","repository":{"full_name":"%s"},"sender":{"login":"octo"},
				 "deployment_status":{"state":"success"},"deployment":{"environment":"production"}}
				""".formatted(REPO));

		List<ChatMessage> messages = messagesIn(linked.channelId());
		assertThat(messages).extracting(ChatMessage::getContent).containsExactlyInAnyOrder(
				"octo님이 PR #7 '로그인 고침'을 올렸어요", "octo님이 릴리스 'v1.0'을 냈어요", "운영 배포가 끝났어요");
		awaitNotifications();
		GraphQlResponse notices = gql(linked.leader(), "{ myNotifications { items { type newsKind } } }");
		assertGraphQlOk(notices);
		assertThat(list(notices.data().path("myNotifications").path("items"))).extracting(n -> n.path("newsKind").asString())
				.containsExactlyInAnyOrder("PULL_REQUEST", "RELEASE", "DEPLOYMENT");
		GraphQlResponse response = gql(linked.leader(), """
				query($id: ID!) { chatMessages(channelId: $id) { items { bot { kind number title url issueNumber issueUrl } } } }
				""", Map.of("id", linked.channelId()));
		assertGraphQlOk(response);
		JsonNode pull = list(response.data().path("chatMessages").path("items")).stream().map(n -> n.path("bot"))
				.filter(bot -> "PULL_REQUEST".equals(bot.path("kind").asString())).findFirst().orElseThrow();
		assertThat(pull.path("number").asInt()).isEqualTo(7);
		assertThat(pull.path("url").asString()).isEqualTo("https://github.com/" + REPO + "/pull/7");
		assertThat(pull.path("issueNumber").isNull()).isTrue();
	}

	@Test
	void 종류가_없는_옛_봇_메시지는_이슈_소식으로_보인다() {
		Linked linked = linked();
		send(linked, "issues", issuesBody("opened", REPO, 3, "옛 이슈"));
		mongo.getCollection("chat_messages").updateMany(new org.bson.Document("channelId", linked.channelId()),
				new org.bson.Document("$unset", new org.bson.Document("bot.kind", "").append("bot.number", "")
						.append("bot.title", "").append("bot.url", "")));

		ChatMessage message = messagesIn(linked.channelId()).get(0);

		assertThat(message.getBot().kind()).isEqualTo(RepoNewsKind.ISSUE);
		assertThat(message.getBot().number()).isEqualTo(3);
		assertThat(message.getBot().title()).isEqualTo("옛 이슈");
		assertThat(message.getBot().url()).isEqualTo(message.getBot().issueUrl());
	}

	@Test
	void 끈_종류는_채널에_올리지_않지만_목록과_알림은_그대로다() {
		Linked linked = linked();
		long bob = joinedMember(linked.team());
		GraphQlResponse changed = gql(linked.leader(), CHANGE_NEWS,
				Map.of("linkId", linked.linkId(), "kinds", List.of("ISSUE", "RELEASE", "ISSUE")));
		assertGraphQlOk(changed);
		assertThat(list(changed.data().path("changeTeamRepoNews").path("newsKinds"))).extracting(JsonNode::asString)
				.containsExactly("ISSUE", "RELEASE");
		assertThat(changed.data().path("changeTeamRepoNews").path("pullRequestSeenAt").isNull()).isTrue();

		send(linked, "pull_request", pull(7).reviewers(githubIdOf(bob)).body("opened"));
		send(linked, "issues", issuesBody("opened", REPO, 3, "이슈"));

		assertThat(messagesIn(linked.channelId())).hasSize(1);
		assertThat(teamItems(bob, linked.team().id())).hasSize(1);
		assertThat(reviewNotices(bob)).hasSize(1);
		GraphQlResponse empty = gql(linked.leader(), CHANGE_NEWS, Map.of("linkId", linked.linkId(), "kinds", List.of()));
		assertThat(empty.data().path("changeTeamRepoNews").path("newsKinds")).isEmpty();
		assertThat(empty.data().path("changeTeamRepoNews").path("pullRequestSeenAt").asString()).isNotBlank();
	}

	@Test
	void 소식_종류는_팀장만_바꾼다() {
		Linked linked = linked();
		long bob = joinedMember(linked.team());
		Map<String, Object> variables = Map.of("linkId", linked.linkId(), "kinds", List.of("ISSUE"));

		assertGraphQlError(gql(bob, CHANGE_NEWS, variables), ErrorCode.FORBIDDEN);
		assertGraphQlError(gql(adminMember(), CHANGE_NEWS, variables), ErrorCode.FORBIDDEN);
		assertGraphQlError(gql(bob, CHANGE_NEWS, Map.of("linkId", 999_999_999, "kinds", List.of())),
				ErrorCode.NOT_FOUND);
	}

	@Test
	void 잘못된_PR_본문은_400이고_저장하지_않는다() {
		Linked linked = linked();

		assertThat(send(linked, "pull_request", """
				{"action":"opened","repository":{"full_name":"%s"},"sender":{"login":"octo"},"pull_request":{"number":1}}
				""".formatted(REPO))).isEqualTo(400);
		assertThat(send(linked, "pull_request", pull(7).body("labeled"))).as("올리지 않는 동작도 저장").isEqualTo(200);

		assertThat(jdbc.queryForList("select number from github_pull_request where link_id = ?", Integer.class,
				linked.linkId())).containsExactly(7);
		assertThat(messagesIn(linked.channelId())).isEmpty();
	}

}
