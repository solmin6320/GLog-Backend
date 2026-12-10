package com.jandilog.chat.github;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.jandilog.chat.domain.ChatMessage;
import com.jandilog.chat.github.service.GithubSignatureVerifier;
import com.jandilog.notification.domain.Notification;
import com.jandilog.notification.domain.NotificationType;
import com.jandilog.testsupport.chat.ChatNotifyIntegrationTest;

// GitHub 웹훅 받기: 서명·레포 이름·삭제된 팀·중복 전달·이벤트 종류, 봇 메시지 알림 (기능명세서 12장, DB명세서 1-20)
class GithubWebhookIntegrationTest extends ChatNotifyIntegrationTest {

	private static final String SECRET = "5e".repeat(32);
	private static final String REPO = "Jandi-Org/GLog";

	private final java.util.List<String> deliveries = new java.util.ArrayList<>();

	private record Linked(long leader, CreatedTeam team, long channelId, long linkId) {
	}

	@AfterEach
	void cleanDeliveries() {
		deliveries.forEach(id -> redis.delete("ghdelivery:" + id));
		deliveries.clear();
	}

	private Linked linked() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long channelId = channel(team.id(), "이슈");
		return new Linked(leader, team, channelId, link(team.id(), channelId, REPO, SECRET, leader));
	}

	private String delivery() {
		String id = newDeliveryId();
		deliveries.add(id);
		return id;
	}

	private WebhookResponse send(Linked linked, String event, String body) {
		return webhook(linked.linkId(), event, SECRET, delivery(), body);
	}

	private static Map<String, String> headers(String event, String delivery, String signature) {
		return signature == null ? Map.of("X-GitHub-Event", event, "X-GitHub-Delivery", delivery)
				: Map.of("X-GitHub-Event", event, "X-GitHub-Delivery", delivery, "X-Hub-Signature-256", signature);
	}

	@Test
	void 이슈가_열리면_지정_채널에_봇_메시지가_올라간다() {
		Linked linked = linked();

		WebhookResponse response = send(linked, "issues", issuesBody("opened", REPO, 12, "로그인 오류"));

		assertThat(response.status()).isEqualTo(200);
		List<ChatMessage> messages = messagesIn(linked.channelId());
		assertThat(messages).hasSize(1);
		ChatMessage message = messages.get(0);
		assertThat(message.getAuthorId()).isNull();
		assertThat(message.getTeamId()).isEqualTo(linked.team().id());
		assertThat(message.getContent()).isEqualTo("alice님이 이슈 #12 '로그인 오류'를 열었어요");
		assertThat(message.getBot().repo()).isEqualTo(REPO);
		assertThat(message.getBot().event()).isEqualTo("issues.opened");
		assertThat(message.getBot().issueNumber()).isEqualTo(12);
		assertThat(message.getBot().issueUrl()).isEqualTo("https://github.com/" + REPO + "/issues/12");
		assertThat(message.getBot().actorLogin()).isEqualTo("alice");
	}

	@Test
	void 담당자_지정과_이슈_댓글도_올라간다() {
		Linked linked = linked();

		assertThat(send(linked, "issues", issuesBody("assigned", REPO, 3, "배포")).status()).isEqualTo(200);
		String comment = """
				{"action":"created","repository":{"full_name":"%s"},"sender":{"login":"bob"},
				 "issue":{"number":3,"title":"배포","html_url":"https://github.com/x/y/issues/3"},
				 "comment":{"user":{"login":"bob"}}}
				""".formatted(REPO);
		assertThat(send(linked, "issue_comment", comment).status()).isEqualTo(200);

		assertThat(messagesIn(linked.channelId())).extracting(ChatMessage::getContent).containsExactlyInAnyOrder(
				"alice님이 이슈 #3 '배포'의 담당자로 bob님을 지정했어요", "bob님이 이슈 #3 '배포'에 댓글을 달았어요");
	}

	@Test
	void 레포_이름은_대소문자를_가리지_않는다() {
		Linked linked = linked();

		assertThat(send(linked, "issues", issuesBody("closed", "jandi-org/glog", 1, "x")).status()).isEqualTo(200);
		assertThat(messagesIn(linked.channelId())).hasSize(1);
	}

	// ----- 서명 -----

	@Test
	void 위조_서명은_401이고_메시지를_올리지_않는다() {
		Linked linked = linked();
		byte[] body = issuesBody("opened", REPO, 1, "x").getBytes(StandardCharsets.UTF_8);
		byte[] other = issuesBody("opened", REPO, 2, "y").getBytes(StandardCharsets.UTF_8);

		WebhookResponse response = webhook("/webhooks/github/" + linked.linkId(), headers("issues", delivery(),
				"sha256=" + GithubSignatureVerifier.sign(SECRET, other)), body);

		assertThat(response.status()).isEqualTo(401);
		assertThat(messagesIn(linked.channelId())).isEmpty();
	}

	@Test
	void 서명이_없으면_401() {
		Linked linked = linked();
		byte[] body = issuesBody("opened", REPO, 1, "x").getBytes(StandardCharsets.UTF_8);

		WebhookResponse response = webhook("/webhooks/github/" + linked.linkId(), headers("issues", delivery(), null),
				body);

		assertThat(response.status()).isEqualTo(401);
		assertThat(messagesIn(linked.channelId())).isEmpty();
	}

	@Test
	void 다른_비밀값으로_서명하면_401() {
		Linked linked = linked();

		WebhookResponse response = webhook(linked.linkId(), "issues", "ab".repeat(32), delivery(),
				issuesBody("opened", REPO, 1, "x"));

		assertThat(response.status()).isEqualTo(401);
		assertThat(messagesIn(linked.channelId())).isEmpty();
	}

	@Test
	void 다른_연결의_비밀값으로는_이_연결에_보낼_수_없다() {
		Linked mine = linked();
		Linked other = linked();
		String otherSecret = jdbc.queryForObject("select webhook_secret from team_repo_link where id = ?",
				String.class, other.linkId());
		jdbc.update("update team_repo_link set webhook_secret = ? where id = ?", "cd".repeat(32), other.linkId());

		WebhookResponse response = webhook(mine.linkId(), "issues", "cd".repeat(32), delivery(),
				issuesBody("opened", REPO, 1, "x"));

		assertThat(otherSecret).isEqualTo(SECRET);
		assertThat(response.status()).isEqualTo(401);
	}

	// ----- 거부 조건 -----

	@Test
	void 본문의_레포가_연결과_다르면_400() {
		Linked linked = linked();

		WebhookResponse response = send(linked, "issues", issuesBody("opened", "someone/else", 1, "x"));

		assertThat(response.status()).isEqualTo(400);
		assertThat(messagesIn(linked.channelId())).isEmpty();
	}

	@Test
	void 없는_연결은_404() {
		assertThat(webhook(Long.MAX_VALUE, "issues", SECRET, delivery(), issuesBody("opened", REPO, 1, "x"))
				.status()).isEqualTo(404);
		assertThat(webhook("/webhooks/github/abc", headers("issues", delivery(), "sha256=00"), new byte[0])
				.status()).isEqualTo(404);
	}

	@Test
	void 팀이_삭제됐으면_404() {
		Linked linked = linked();
		jdbc.update("update team set deleted_at = now() where id = ?", linked.team().id());

		WebhookResponse response = send(linked, "issues", issuesBody("opened", REPO, 1, "x"));

		assertThat(response.status()).isEqualTo(404);
		assertThat(messagesIn(linked.channelId())).isEmpty();
	}

	@Test
	void 연결을_해제하면_404() {
		Linked linked = linked();
		jdbc.update("delete from team_repo_link where id = ?", linked.linkId());

		assertThat(send(linked, "issues", issuesBody("opened", REPO, 1, "x")).status()).isEqualTo(404);
	}

	@Test
	void JSON이_아닌_본문은_400() {
		Linked linked = linked();

		assertThat(send(linked, "issues", "payload=%7B%7D").status()).isEqualTo(400);
	}

	@Test
	void 본문이_1MB를_넘으면_거부한다() {
		Linked linked = linked();
		String big = "{\"pad\":\"" + "x".repeat(1024 * 1024) + "\"}";

		assertThat(send(linked, "issues", big).status()).isEqualTo(400);
	}

	// ----- 중복 전달 -----

	@Test
	void 같은_전달_id가_다시_오면_무시하고_24시간_기록한다() {
		Linked linked = linked();
		String deliveryId = delivery();
		String body = issuesBody("opened", REPO, 7, "x");

		assertThat(webhook(linked.linkId(), "issues", SECRET, deliveryId, body).status()).isEqualTo(200);
		assertThat(webhook(linked.linkId(), "issues", SECRET, deliveryId, body).status()).isEqualTo(200);

		assertThat(messagesIn(linked.channelId())).hasSize(1);
		Long ttl = redis.getExpire("ghdelivery:" + deliveryId, TimeUnit.SECONDS);
		assertThat(ttl).isNotNull().isBetween(23L * 3600, 24L * 3600);
	}

	@Test
	void 서명이_틀린_요청은_전달_id를_기록하지_않는다() {
		Linked linked = linked();
		String deliveryId = delivery();
		String body = issuesBody("opened", REPO, 7, "x");

		assertThat(webhook(linked.linkId(), "issues", "ff".repeat(32), deliveryId, body).status()).isEqualTo(401);
		assertThat(webhook(linked.linkId(), "issues", SECRET, deliveryId, body).status()).isEqualTo(200);

		assertThat(messagesIn(linked.channelId())).hasSize(1);
	}

	// ----- 이벤트 종류 -----

	@Test
	void ping은_200이고_메시지를_올리지_않는다() {
		Linked linked = linked();

		assertThat(send(linked, "ping", "{\"zen\":\"hi\",\"hook_id\":1}").status()).isEqualTo(200);
		assertThat(messagesIn(linked.channelId())).isEmpty();
	}

	@Test
	void 다루지_않는_이벤트와_동작은_204() {
		Linked linked = linked();

		assertThat(send(linked, "push", "{\"repository\":{\"full_name\":\"" + REPO + "\"}}").status()).isEqualTo(204);
		assertThat(send(linked, "issues", issuesBody("labeled", REPO, 1, "x")).status()).isEqualTo(204);
		assertThat(messagesIn(linked.channelId())).isEmpty();
	}

	// ----- 봇 메시지 알림 -----

	@Test
	void 봇_메시지는_알림을_켠_팀원에게_BOT_알림을_만든다() {
		Linked linked = linked();
		long on = joinedMember(linked.team());
		long off = joinedMember(linked.team());
		mute(linked.channelId(), off);

		assertThat(send(linked, "issues", issuesBody("opened", REPO, 5, "@all 긴급")).status()).isEqualTo(200);

		List<Notification> leaderNotifications = notificationsOf(linked.leader());
		assertThat(leaderNotifications).hasSize(1);
		assertThat(leaderNotifications.get(0).getType()).isEqualTo(NotificationType.BOT);
		assertThat(leaderNotifications.get(0).getActorId()).isNull();
		assertThat(notificationsOf(on)).extracting(Notification::getType).containsExactly(NotificationType.BOT);
		// 이슈 제목의 @all은 멘션이 아니어서 끈 사람에게는 가지 않는다
		assertThat(notificationsOf(off)).isEmpty();
	}

}
