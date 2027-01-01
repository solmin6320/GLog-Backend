package com.jandilog.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.lang.reflect.Type;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.messaging.converter.JacksonJsonMessageConverter;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;

import tools.jackson.databind.JsonNode;
import com.jandilog.chat.realtime.ChatSessionRegistry;
import com.jandilog.chat.service.ChatMessageService;
import com.jandilog.testsupport.chat.ChatNotifyIntegrationTest;

// STOMP /user/queue/notifications 로 새 알림과 안 읽은 수를 받는다 (DB명세서 4-7)
class NotificationStompIntegrationTest extends ChatNotifyIntegrationTest {

	private static final Duration WAIT = Duration.ofSeconds(10);
	private static final String QUEUE = "/user/queue/notifications";
	private static final String SECRET = "7a".repeat(32);

	@LocalServerPort
	private int port;

	@Autowired
	private ChatMessageService messageService;
	@Autowired
	private ChatSessionRegistry sessionRegistry;

	private final List<StompSession> sessions = new CopyOnWriteArrayList<>();
	private final List<String> deliveries = new CopyOnWriteArrayList<>();

	@AfterEach
	void closeSessions() {
		sessions.forEach(session -> {
			if (session.isConnected()) {
				session.disconnect();
			}
		});
		sessions.clear();
		deliveries.forEach(id -> redis.delete("ghdelivery:" + id));
		deliveries.clear();
	}

	@Test
	void 알림을_켠_팀원은_새_메시지_알림과_안_읽은_수를_바로_받는다() {
		long leader = memberWithLogin("ldr" + members.tag());
		CreatedTeam team = chatTeam(leader);
		long channelId = channel(team.id(), "실시간");
		long listener = joinedMember(team);
		long muted = joinedMember(team);
		mute(channelId, muted);
		BlockingQueue<JsonNode> listenerQueue = subscribed(listener);
		BlockingQueue<JsonNode> mutedQueue = subscribed(muted);
		BlockingQueue<JsonNode> leaderQueue = subscribed(leader);

		String messageId = messageService.send(leader, channelId, "배포 끝났어요", null).id();

		JsonNode push = take(listenerQueue);
		assertThat(push.path("unreadCount").asLong()).isEqualTo(1);
		JsonNode notification = push.path("notification");
		assertThat(notification.path("type").asString()).isEqualTo("CHANNEL_MESSAGE");
		assertThat(notification.path("accessible").asBoolean()).isTrue();
		assertThat(notification.path("messageId").asString()).isEqualTo(messageId);
		// GraphQL Notification과 같은 모양: id는 문자열이고 보낸 사람은 객체다
		assertThat(notification.path("channelId").isString()).isTrue();
		assertThat(notification.path("channelId").asString()).isEqualTo(Long.toString(channelId));
		assertThat(notification.path("teamId").isString()).isTrue();
		assertThat(notification.path("teamId").asString()).isEqualTo(Long.toString(team.id()));
		assertThat(notification.path("channelName").asString()).isEqualTo("실시간");
		assertThat(notification.path("actor").path("id").isString()).isTrue();
		assertThat(notification.path("actor").path("id").asString()).isEqualTo(Long.toString(leader));
		assertThat(notification.path("actor").path("nickname").isString()).isTrue();
		assertThat(notification.has("actorId")).isFalse();
		assertThat(notification.path("preview").asString()).isEqualTo("배포 끝났어요");
		assertThat(notification.path("read").asBoolean()).isFalse();
		// 끈 사람과 보낸 사람은 받지 않는다
		assertThat(poll(mutedQueue, Duration.ofMillis(500))).isNull();
		assertThat(poll(leaderQueue, Duration.ofMillis(200))).isNull();
	}

	@Test
	void 끈_채널에서도_나를_부른_멘션은_바로_온다() {
		long leader = memberWithLogin("ldr" + members.tag());
		CreatedTeam team = chatTeam(leader);
		long channelId = channel(team.id(), "멘션");
		long muted = memberWithLogin("mut" + members.tag());
		inviteAndAccept(leader, team, muted);
		mute(channelId, muted);
		BlockingQueue<JsonNode> queue = subscribed(muted);

		messageService.send(leader, channelId, "@" + loginOf(muted) + " 봐 주세요", null);

		JsonNode push = take(queue);
		assertThat(push.path("notification").path("type").asString()).isEqualTo("MENTION");
		assertThat(push.path("unreadCount").asLong()).isEqualTo(1);
	}

	@Test
	void 웹훅_봇_메시지는_BOT_알림으로_온다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long channelId = channel(team.id(), "이슈");
		long linkId = link(team.id(), channelId, "owner/repo", SECRET, leader);
		BlockingQueue<JsonNode> queue = subscribed(leader);
		String deliveryId = newDeliveryId();
		deliveries.add(deliveryId);

		assertThat(webhook(linkId, "issues", SECRET, deliveryId, issuesBody("opened", "owner/repo", 9, "로그인 오류"))
				.status()).isEqualTo(200);

		JsonNode notification = take(queue).path("notification");
		assertThat(notification.path("type").asString()).isEqualTo("BOT");
		assertThat(notification.path("actor").isNull()).isTrue();
		assertThat(notification.path("preview").asString()).isEqualTo("alice님이 이슈 #9 '로그인 오류'를 열었어요");
	}

	@Test
	void 종에서_읽으면_같은_회원의_모든_화면에_남은_안_읽은_수가_온다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long channelId = channel(team.id(), "읽음");
		long reader = joinedMember(team);
		long other = joinedMember(team);
		for (int i = 0; i < 3; i++) {
			messageService.send(leader, channelId, "소식 " + i, null);
		}
		String first = notificationsOf(reader).get(0).getId().toHexString();
		String others = notificationsOf(other).get(0).getId().toHexString();
		BlockingQueue<JsonNode> pc = subscribed(reader);
		BlockingQueue<JsonNode> phone = subscribed(reader);
		BlockingQueue<JsonNode> otherQueue = subscribed(other);

		assertThat(markRead(reader, first)).isEqualTo(2);
		for (BlockingQueue<JsonNode> queue : List.of(pc, phone)) {
			JsonNode push = take(queue);
			assertThat(push.path("notification").isNull()).isTrue();
			assertThat(push.path("unreadCount").asLong()).isEqualTo(2);
		}

		// 이미 읽은 것, 남의 것, 빈 목록은 바뀐 것이 없어 보내지 않는다
		assertThat(markRead(reader, first)).isEqualTo(2);
		assertThat(markRead(reader, others)).isEqualTo(2);
		assertThat(markRead(reader)).isEqualTo(2);
		assertThat(poll(pc, Duration.ofMillis(500))).isNull();

		assertThat(markAllRead(reader)).isZero();
		assertThat(take(pc).path("unreadCount").asLong()).isZero();
		assertThat(take(phone).path("unreadCount").asLong()).isZero();
		assertThat(markAllRead(reader)).isZero();
		assertThat(poll(pc, Duration.ofMillis(500))).isNull();
		assertThat(poll(otherQueue, Duration.ofMillis(200))).isNull();
	}

	// ----- 도우미 -----

	private long markRead(long memberId, String... ids) {
		return gql(memberId, "mutation($ids: [ID!]!) { markNotificationsRead(ids: $ids) }",
				Map.of("ids", List.of(ids))).data().path("markNotificationsRead").asLong();
	}

	private long markAllRead(long memberId) {
		return gql(memberId, "mutation { markAllNotificationsRead }", Map.of()).data()
				.path("markAllNotificationsRead").asLong();
	}

	// 연결해 개인 알림 큐를 구독하고, 구독이 서버에 등록될 때까지 기다린다
	private BlockingQueue<JsonNode> subscribed(long memberId) {
		WebSocketStompClient stomp = new WebSocketStompClient(new StandardWebSocketClient());
		stomp.setMessageConverter(new JacksonJsonMessageConverter());
		StompHeaders connectHeaders = new StompHeaders();
		connectHeaders.add("Authorization", "Bearer " + bearerFor(memberId));
		StompSession session = stomp.connectAsync(URI.create("ws://localhost:" + port + "/ws"),
				new WebSocketHttpHeaders(), connectHeaders, new StompSessionHandlerAdapter() {
				}).orTimeout(WAIT.toSeconds(), TimeUnit.SECONDS).join();
		sessions.add(session);
		BlockingQueue<JsonNode> queue = new LinkedBlockingQueue<>();
		session.subscribe(QUEUE, new StompFrameHandler() {

			@Override
			public Type getPayloadType(StompHeaders headers) {
				return JsonNode.class;
			}

			@Override
			public void handleFrame(StompHeaders headers, Object payload) {
				queue.add((JsonNode) payload);
			}

		});
		await().atMost(WAIT).until(() -> sessionRegistry.openSessionCount(memberId) > 0);
		// 구독 등록 순서를 알 길이 없어 잠깐 쉰다
		await().pollDelay(Duration.ofMillis(300)).atMost(WAIT).until(() -> true);
		return queue;
	}

	private static JsonNode take(BlockingQueue<JsonNode> queue) {
		JsonNode value = poll(queue, WAIT);
		assertThat(value).as("웹소켓 알림").isNotNull();
		return value;
	}

	private static JsonNode poll(BlockingQueue<JsonNode> queue, Duration timeout) {
		try {
			return queue.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(e);
		}
	}

}
