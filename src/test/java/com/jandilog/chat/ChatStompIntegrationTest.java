package com.jandilog.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.lang.reflect.Type;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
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
import org.springframework.messaging.converter.MappingJackson2MessageConverter;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;

import com.fasterxml.jackson.databind.JsonNode;
import com.jandilog.chat.dto.ChatMessageView;
import com.jandilog.chat.realtime.ChatRealtimePublisher;
import com.jandilog.chat.realtime.ChatSessionRegistry;
import com.jandilog.chat.support.ChatIntegrationTest;
import com.jandilog.testsupport.auth.TestTokens;

// 팀 채팅 STOMP 웹소켓: CONNECT 인증, 구독 권한, 실시간 전달, 팀 탈퇴·추방·삭제 때 세션 종료 (기능명세서 12장, DB명세서 4-7)
class ChatStompIntegrationTest extends ChatIntegrationTest {

	private static final Duration WAIT = Duration.ofSeconds(10);

	@LocalServerPort
	private int port;

	@Autowired
	private ChatSessionRegistry sessionRegistry;
	@Autowired
	private ChatRealtimePublisher publisher;

	private final List<Client> clients = new CopyOnWriteArrayList<>();

	@AfterEach
	void closeClients() {
		for (Client client : clients) {
			client.close();
		}
		clients.clear();
	}

	// ----- CONNECT 인증 -----

	@Test
	void 토큰_없이_연결하면_거부되고_연결이_닫힌다() {
		Client client = connect(null);

		assertThat(client.awaitConnectFailedOrClosed()).isTrue();
	}

	@Test
	void 서명이_틀리거나_만료된_토큰은_거부된다() {
		long member = member();
		Instant now = Instant.now();
		String forged = TestTokens.hs256("wrong-secret-wrong-secret-wrong-secret-0123".getBytes(StandardCharsets.UTF_8),
				TestTokens.claims(Long.toString(member), authProperties.jwt().issuer(), now, now.plusSeconds(600)));
		String expired = TestTokens.hs256(authProperties.jwt().secret().getBytes(StandardCharsets.UTF_8),
				TestTokens.claims(Long.toString(member), authProperties.jwt().issuer(), now.minusSeconds(7200),
						now.minusSeconds(3600)));

		assertThat(connect(forged).awaitConnectFailedOrClosed()).isTrue();
		assertThat(connect(expired).awaitConnectFailedOrClosed()).isTrue();
	}

	@Test
	void 승인_대기와_거절_계정은_연결할_수_없다() {
		assertThat(connect(bearerFor(pendingMember())).awaitConnectFailedOrClosed()).isTrue();
		assertThat(connect(bearerFor(rejectedMember())).awaitConnectFailedOrClosed()).isTrue();
	}

	@Test
	void 허용하지_않은_Origin의_핸드셰이크는_거부된다() {
		long member = member();
		WebSocketHttpHeaders headers = new WebSocketHttpHeaders();
		headers.setOrigin("https://evil.example");

		Client client = connect(bearerFor(member), headers);

		assertThat(client.awaitConnectFailedOrClosed()).isTrue();
	}

	@Test
	void 웹_주소_Origin으로는_연결된다() {
		long member = member();
		WebSocketHttpHeaders headers = new WebSocketHttpHeaders();
		headers.setOrigin(authProperties.webBaseUrl());

		Client client = connect(bearerFor(member), headers);

		assertThat(client.awaitConnected()).isTrue();
	}

	// ----- 구독 권한과 실시간 전달 -----

	@Test
	void 팀원은_채널을_구독해_새_메시지와_답글_수_변화를_바로_받는다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long teammate = joinedMember(team);
		long general = defaultChannel(leader, team);
		Client client = connected(teammate);
		BlockingQueue<JsonNode> received = client.subscribe(ChatRealtimePublisher.channelTopic(general));
		client.awaitSubscribed(sessionRegistry, teammate);

		ChatMessageView sent = send(leader, general, "실시간 @" + loginOf(teammate));
		JsonNode created = client.take(received);
		assertThat(created.path("type").asText()).isEqualTo("MESSAGE_CREATED");
		assertThat(created.path("message").path("id").asText()).isEqualTo(sent.id());
		assertThat(created.path("message").path("author").path("id").asLong()).isEqualTo(leader);
		assertThat(created.path("message").path("content").asText()).startsWith("실시간");

		reply(leader, general, sent.id(), "답글");
		JsonNode replyCreated = client.take(received);
		JsonNode threadUpdated = client.take(received);
		assertThat(replyCreated.path("message").path("parentId").asText()).isEqualTo(sent.id());
		assertThat(threadUpdated.path("type").asText()).isEqualTo("THREAD_UPDATED");
		assertThat(threadUpdated.path("replyCount").asInt()).isEqualTo(1);

		messageService.edit(leader, sent.id(), "고친 글");
		JsonNode updated = client.take(received);
		assertThat(updated.path("type").asText()).isEqualTo("MESSAGE_UPDATED");
		assertThat(updated.path("message").path("editedAt").isTextual()).isTrue();

		messageService.delete(leader, sent.id());
		JsonNode deleted = client.take(received);
		assertThat(deleted.path("type").asText()).isEqualTo("MESSAGE_UPDATED");
		assertThat(deleted.path("message").path("deleted").asBoolean()).isTrue();
		assertThat(deleted.path("message").path("content").asText()).isEmpty();
	}

	@Test
	void 팀원은_팀_채널_소식을_구독해_채널_생성_이름_변경_삭제를_받는다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long teammate = joinedMember(team);
		Client client = connected(teammate);
		BlockingQueue<JsonNode> received = client.subscribe(ChatRealtimePublisher.teamChannelsTopic(team.id()));
		client.awaitSubscribed(sessionRegistry, teammate);

		String channelId = channelService.create(leader, team.id(), "새채널").id();
		channelService.rename(leader, Long.parseLong(channelId), "바뀐채널");
		channelService.delete(leader, Long.parseLong(channelId));

		JsonNode created = client.take(received);
		JsonNode renamed = client.take(received);
		JsonNode deleted = client.take(received);
		assertThat(created.path("type").asText()).isEqualTo("CHANNEL_CREATED");
		assertThat(created.path("name").asText()).isEqualTo("새채널");
		assertThat(renamed.path("type").asText()).isEqualTo("CHANNEL_RENAMED");
		assertThat(renamed.path("name").asText()).isEqualTo("바뀐채널");
		assertThat(deleted.path("type").asText()).isEqualTo("CHANNEL_DELETED");
		assertThat(deleted.path("channelId").asText()).isEqualTo(channelId);
	}

	@Test
	void 남의_팀_채널을_구독하면_거부되고_연결이_닫힌다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		long outsider = member();
		Client client = connected(outsider);

		client.subscribe(ChatRealtimePublisher.channelTopic(general));

		assertThat(client.awaitClosed()).isTrue();
	}

	@Test
	void 팀원이_아닌_관리자와_다른_팀_소식_구독도_거부된다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long admin = adminMember();

		Client adminClient = connected(admin);
		adminClient.subscribe(ChatRealtimePublisher.teamChannelsTopic(team.id()));
		assertThat(adminClient.awaitClosed()).isTrue();

		Client leaderClient = connected(leader);
		leaderClient.subscribe("/topic/channels/987654321");
		assertThat(leaderClient.awaitClosed()).isTrue();
	}

	@Test
	void 남의_개인_알림_큐나_정해지지_않은_목적지는_구독할_수_없다() {
		long member = member();
		Client client = connected(member);

		client.subscribe("/queue/notifications-user123");

		assertThat(client.awaitClosed()).isTrue();
	}

	@Test
	void 클라이언트가_보낸_SEND는_받지_않는다() {
		long member = member();
		Client client = connected(member);

		client.session.send("/app/anything", Map.of("content", "안녕"));

		assertThat(client.awaitClosed()).isTrue();
	}

	@Test
	void 개인_알림은_본인_세션으로만_간다() {
		long me = member();
		long other = member();
		Client mine = connected(me);
		Client others = connected(other);
		BlockingQueue<JsonNode> myQueue = mine.subscribe("/user/queue/notifications");
		BlockingQueue<JsonNode> otherQueue = others.subscribe("/user/queue/notifications");
		mine.awaitSubscribed(sessionRegistry, me);
		others.awaitSubscribed(sessionRegistry, other);

		publisher.toUser(me, Map.of("type", "TEST"));

		assertThat(mine.take(myQueue).path("type").asText()).isEqualTo("TEST");
		assertThat(others.poll(otherQueue, Duration.ofMillis(500))).isNull();
	}

	// ----- 소속이 끝나면 세션 종료 -----

	@Test
	void 추방되면_그_회원의_웹소켓_세션이_닫힌다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long kicked = joinedMember(team);
		long stays = joinedMember(team);
		Client kickedClient = connected(kicked);
		Client staysClient = connected(stays);

		leaveService.kick(leader, team.id(), kicked);

		assertThat(kickedClient.awaitClosed()).isTrue();
		assertThat(staysClient.session.isConnected()).isTrue();
		// 다시 연결하면 그 팀 채널 구독에서 막힌다
		Client again = connected(kicked);
		again.subscribe(ChatRealtimePublisher.channelTopic(defaultChannel(leader, team)));
		assertThat(again.awaitClosed()).isTrue();
	}

	@Test
	void 탈퇴하면_세션이_닫히고_팀을_삭제하면_모든_팀원의_세션이_닫힌다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long leaving = joinedMember(team);
		long member = joinedMember(team);
		Client leavingClient = connected(leaving);
		Client memberClient = connected(member);
		Client leaderClient = connected(leader);

		leaveService.leave(leaving, team.id());
		assertThat(leavingClient.awaitClosed()).isTrue();
		assertThat(memberClient.session.isConnected()).isTrue();

		leaveService.kick(leader, team.id(), member);
		assertThat(memberClient.awaitClosed()).isTrue();

		Client rejoined = connected(joinedMember(team));
		leaveService.delete(leader, team.id());
		assertThat(leaderClient.awaitClosed()).isTrue();
		assertThat(rejoined.awaitClosed()).isTrue();
	}

	// ----- 도우미 -----

	private Client connected(long memberId) {
		Client client = connect(bearerFor(memberId));
		assertThat(client.awaitConnected()).as("STOMP 연결").isTrue();
		return client;
	}

	private Client connect(String token) {
		return connect(token, new WebSocketHttpHeaders());
	}

	private Client connect(String token, WebSocketHttpHeaders handshakeHeaders) {
		WebSocketStompClient stomp = new WebSocketStompClient(new StandardWebSocketClient());
		stomp.setMessageConverter(new MappingJackson2MessageConverter());
		StompHeaders connectHeaders = new StompHeaders();
		if (token != null) {
			connectHeaders.add("Authorization", "Bearer " + token);
		}
		Client client = new Client(stomp);
		clients.add(client);
		stomp.connectAsync(URI.create("ws://localhost:" + port + "/ws"), handshakeHeaders, connectHeaders,
				client.handler).whenComplete((session, error) -> {
					if (error != null) {
						client.failed = true;
					} else {
						client.session = session;
					}
				});
		return client;
	}

	private static final class Client {

		private final WebSocketStompClient stomp;
		private volatile StompSession session;
		private volatile boolean failed;
		private volatile boolean closed;

		private final StompSessionHandlerAdapter handler = new StompSessionHandlerAdapter() {

			@Override
			public void handleFrame(StompHeaders headers, Object payload) {
				closed = true;
			}

			@Override
			public void handleTransportError(StompSession session, Throwable exception) {
				closed = true;
			}

			@Override
			public void handleException(StompSession session, StompCommand command, StompHeaders headers,
					byte[] payload, Throwable exception) {
				closed = true;
			}

		};

		Client(WebSocketStompClient stomp) {
			this.stomp = stomp;
		}

		boolean awaitConnected() {
			await().atMost(WAIT).until(() -> session != null || failed || closed);
			return session != null && session.isConnected();
		}

		boolean awaitConnectFailedOrClosed() {
			await().atMost(WAIT).until(() -> failed || closed || (session != null && !session.isConnected()));
			return true;
		}

		boolean awaitClosed() {
			await().atMost(WAIT).until(() -> closed || (session != null && !session.isConnected()));
			return true;
		}

		// 구독이 서버 브로커에 등록될 때까지 기다린다. 등록 순서를 알 길이 없어 잠깐 쉰다
		void awaitSubscribed(ChatSessionRegistry registry, long memberId) {
			await().atMost(WAIT).until(() -> registry.openSessionCount(memberId) > 0);
			await().pollDelay(Duration.ofMillis(300)).atMost(WAIT).until(() -> true);
		}

		BlockingQueue<JsonNode> subscribe(String destination) {
			BlockingQueue<JsonNode> queue = new LinkedBlockingQueue<>();
			session.subscribe(destination, new StompFrameHandler() {

				@Override
				public Type getPayloadType(StompHeaders headers) {
					return JsonNode.class;
				}

				@Override
				public void handleFrame(StompHeaders headers, Object payload) {
					queue.add((JsonNode) payload);
				}

			});
			return queue;
		}

		JsonNode take(BlockingQueue<JsonNode> queue) {
			JsonNode value = poll(queue, WAIT);
			assertThat(value).as("웹소켓 메시지").isNotNull();
			return value;
		}

		JsonNode poll(BlockingQueue<JsonNode> queue, Duration timeout) {
			try {
				return queue.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException(e);
			}
		}

		void close() {
			StompSession current = session;
			if (current != null && current.isConnected()) {
				current.disconnect();
			}
			stomp.stop();
		}

	}

}
