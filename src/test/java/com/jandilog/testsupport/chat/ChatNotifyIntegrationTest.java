package com.jandilog.testsupport.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;

import com.jandilog.chat.domain.ChatMessage;
import com.jandilog.chat.github.service.GithubSignatureVerifier;
import com.jandilog.notification.domain.Notification;
import com.jandilog.notification.service.ChatNotificationListener;
import com.jandilog.team.support.TeamIntegrationTest;

// 레포 연결·웹훅·알림 통합 테스트 공통 바탕. 이 테스트가 만든 팀의 채팅 데이터(채널·끄기·레포 연결·메시지·알림)만 지운다
public abstract class ChatNotifyIntegrationTest extends TeamIntegrationTest {

	@LocalServerPort
	private int serverPort;
	@Autowired
	private ChatNotificationListener notificationListener;

	private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
	private final List<Long> chatTeamIds = new ArrayList<>();

	public record WebhookResponse(int status, String body) {
	}

	@AfterEach
	protected void cleanChatData() {
		// 아직 돌고 있는 알림 작업이 정리 뒤에 알림을 남기지 않게 먼저 기다린다
		notificationListener.awaitIdle(Duration.ofSeconds(10));
		List<Long> teams;
		synchronized (this) {
			teams = List.copyOf(chatTeamIds);
			chatTeamIds.clear();
		}
		if (teams.isEmpty()) {
			return;
		}
		String t = in(teams);
		List<Long> channels = jdbc.queryForList("select id from chat_channel where team_id in (" + t + ")", Long.class);
		mongo.remove(Query.query(Criteria.where("teamId").in(teams)), Notification.class);
		mongo.remove(Query.query(Criteria.where("teamId").in(teams)), ChatMessage.class);
		if (!channels.isEmpty()) {
			mongo.remove(Query.query(Criteria.where("channelId").in(channels)), ChatMessage.class);
		}
		jdbc.update("delete from team_repo_link where team_id in (" + t + ")");
		jdbc.update("delete from chat_channel_mute where channel_id in (select id from chat_channel where team_id in (" + t + "))");
		jdbc.update("delete from chat_read_state where channel_id in (select id from chat_channel where team_id in (" + t + "))");
		jdbc.update("delete from chat_channel where team_id in (" + t + ")");
	}

	private static String in(Collection<Long> ids) {
		return ids.stream().map(String::valueOf).collect(Collectors.joining(","));
	}

	// 채팅 데이터를 지울 팀으로 기록하고 만든다
	protected CreatedTeam chatTeam(long leaderId) {
		CreatedTeam team = newTeam(leaderId);
		synchronized (this) {
			chatTeamIds.add(team.id());
		}
		return team;
	}

	protected long channel(long teamId, String name) {
		return jdbc.queryForObject("""
				insert into chat_channel (team_id, name, name_key, created_at) values (?, ?, lower(?), ?) returning id
				""", Long.class, teamId, name, name, LocalDateTime.now().withNano(0));
	}

	protected void mute(long channelId, long memberId) {
		jdbc.update("insert into chat_channel_mute (channel_id, member_id, created_at) values (?, ?, ?)", channelId,
				memberId, LocalDateTime.now().withNano(0));
	}

	protected long link(long teamId, long channelId, String repoFullName, String secret, long createdBy) {
		return jdbc.queryForObject("""
				insert into team_repo_link (team_id, channel_id, repo_full_name, webhook_secret, created_by, created_at)
				values (?, ?, ?, ?, ?, ?) returning id
				""", Long.class, teamId, channelId, repoFullName, secret, createdBy, LocalDateTime.now().withNano(0));
	}

	// 알림은 별도 실행기에서 만들므로(A-02) 지금까지 맡긴 작업이 끝날 때까지 기다린다
	protected void awaitNotifications() {
		assertThat(notificationListener.awaitIdle(Duration.ofSeconds(10))).as("알림 실행기 대기").isTrue();
	}

	protected List<Notification> notificationsOf(long memberId) {
		awaitNotifications();
		return mongo.find(Query.query(Criteria.where("memberId").is(memberId)), Notification.class);
	}

	protected List<ChatMessage> messagesIn(long channelId) {
		return mongo.find(Query.query(Criteria.where("channelId").is(channelId)), ChatMessage.class);
	}

	// ----- 웹훅 HTTP -----

	protected static String newDeliveryId() {
		return UUID.randomUUID().toString();
	}

	// 비밀값으로 서명한 정상 요청
	protected WebhookResponse webhook(long linkId, String event, String secret, String deliveryId, String body) {
		byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
		return webhook("/webhooks/github/" + linkId, Map.of(
				"X-GitHub-Event", event,
				"X-GitHub-Delivery", deliveryId,
				"X-Hub-Signature-256", "sha256=" + GithubSignatureVerifier.sign(secret, bytes)), bytes);
	}

	protected WebhookResponse webhook(String path, Map<String, String> headers, byte[] body) {
		try {
			HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + serverPort + path))
					.header("Content-Type", "application/json")
					.POST(HttpRequest.BodyPublishers.ofByteArray(body));
			headers.forEach(request::header);
			HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
			return new WebhookResponse(response.statusCode(), response.body());
		} catch (IOException e) {
			throw new IllegalStateException("웹훅 호출 실패", e);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("웹훅 호출 중단", e);
		}
	}

	// issues 이벤트 본문
	protected static String issuesBody(String action, String repoFullName, int number, String title) {
		return """
				{"action":"%s","repository":{"full_name":"%s"},"sender":{"login":"alice"},
				 "issue":{"number":%d,"title":"%s","html_url":"https://github.com/%s/issues/%d"},
				 "assignee":{"login":"bob"}}
				""".formatted(action, repoFullName, number, title, repoFullName, number);
	}

}
