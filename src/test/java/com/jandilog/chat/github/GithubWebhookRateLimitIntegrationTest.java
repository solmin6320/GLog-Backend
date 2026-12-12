package com.jandilog.chat.github;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import com.jandilog.chat.github.service.GithubSignatureVerifier;
import com.jandilog.testsupport.chat.ChatNotifyIntegrationTest;

// GitHub 웹훅 레포 연결 하나당 1분 60건 (2026-12-13 사용자 결정, P-02).
// 서명이 맞는 요청만 세고, 넘으면 봇 메시지를 만들지 않고 본문 없이 429
@TestPropertySource(properties = "jandilog.write-limit.github-webhook=60")
class GithubWebhookRateLimitIntegrationTest extends ChatNotifyIntegrationTest {

	private static final String SECRET = "7a".repeat(32);
	private static final String REPO = "Jandi-Org/Limit";
	private static final String PING = "{\"zen\":\"Keep it logically awesome.\"}";

	private final List<String> deliveries = new ArrayList<>();
	private final List<Long> links = new ArrayList<>();

	private record Linked(long channelId, long linkId) {
	}

	@AfterEach
	void cleanKeys() {
		deliveries.forEach(id -> redis.delete("ghdelivery:" + id));
		deliveries.clear();
		links.forEach(id -> redis.delete("ratelimit:webhook:" + id));
		links.clear();
	}

	private Linked linked() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long channelId = channel(team.id(), "이슈");
		long linkId = link(team.id(), channelId, REPO, SECRET, leader);
		links.add(linkId);
		redis.delete("ratelimit:webhook:" + linkId);
		return new Linked(channelId, linkId);
	}

	private String delivery() {
		String id = newDeliveryId();
		deliveries.add(id);
		return id;
	}

	private WebhookResponse ping(Linked linked) {
		return webhook(linked.linkId(), "ping", SECRET, delivery(), PING);
	}

	private WebhookResponse forged(Linked linked) {
		byte[] body = issuesBody("opened", REPO, 1, "위조").getBytes(StandardCharsets.UTF_8);
		return webhook("/webhooks/github/" + linked.linkId(), Map.of(
				"X-GitHub-Event", "issues",
				"X-GitHub-Delivery", delivery(),
				"X-Hub-Signature-256", "sha256=" + GithubSignatureVerifier.sign("ab".repeat(32), body)), body);
	}

	@Test
	void 연결_하나에_60번째까지_받고_61번째는_429이며_메시지를_만들지_않는다() {
		Linked linked = linked();
		for (int i = 1; i <= 59; i++) {
			assertThat(ping(linked).status()).as("ping " + i).isEqualTo(200);
		}
		WebhookResponse sixtieth = webhook(linked.linkId(), "issues", SECRET, delivery(),
				issuesBody("opened", REPO, 60, "60번째"));
		assertThat(sixtieth.status()).isEqualTo(200);
		assertThat(messagesIn(linked.channelId())).hasSize(1);

		WebhookResponse limited = webhook(linked.linkId(), "issues", SECRET, delivery(),
				issuesBody("opened", REPO, 61, "61번째"));

		assertThat(limited.status()).isEqualTo(429);
		assertThat(limited.body()).isEmpty();
		assertThat(messagesIn(linked.channelId())).hasSize(1);
		assertThat(redis.getExpire("ratelimit:webhook:" + linked.linkId())).isBetween(1L, 60L);
	}

	@Test
	void 서명이_틀린_요청은_세지_않는다() {
		Linked linked = linked();
		for (int i = 1; i <= 100; i++) {
			assertThat(forged(linked).status()).isEqualTo(401);
		}
		assertThat(redis.hasKey("ratelimit:webhook:" + linked.linkId())).isFalse();

		for (int i = 1; i <= 60; i++) {
			assertThat(ping(linked).status()).as("ping " + i).isEqualTo(200);
		}
		assertThat(ping(linked).status()).isEqualTo(429);
		// 상한에 걸려도 서명이 틀리면 그대로 401
		assertThat(forged(linked).status()).isEqualTo(401);
	}

	@Test
	void 연결마다_따로_센다() {
		Linked first = linked();
		Linked second = linked();
		for (int i = 1; i <= 60; i++) {
			assertThat(ping(first).status()).isEqualTo(200);
		}
		assertThat(ping(first).status()).isEqualTo(429);

		assertThat(ping(second).status()).isEqualTo(200);
	}

	@Test
	void 창이_끝나면_다시_받는다() {
		Linked linked = linked();
		for (int i = 1; i <= 60; i++) {
			ping(linked);
		}
		assertThat(ping(linked).status()).isEqualTo(429);

		// 1분 창의 키가 만료된 것과 같다
		redis.delete("ratelimit:webhook:" + linked.linkId());

		assertThat(ping(linked).status()).isEqualTo(200);
	}

}
