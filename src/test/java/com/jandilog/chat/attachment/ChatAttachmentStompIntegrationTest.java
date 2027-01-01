package com.jandilog.chat.attachment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.lang.reflect.Type;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.messaging.converter.JacksonJsonMessageConverter;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;

import tools.jackson.databind.JsonNode;
import com.jandilog.chat.attachment.support.ChatAttachmentIntegrationTest;
import com.jandilog.chat.attachment.support.ChatImages;
import com.jandilog.chat.dto.ChatMessageView;
import com.jandilog.chat.realtime.ChatRealtimePublisher;
import com.jandilog.chat.realtime.ChatSessionRegistry;

// 채팅 첨부 실시간 방송: 채널 토픽의 새 메시지·수정·삭제 표시에 attachments가 실리고, 채널을 볼 수 없는 회원은 구독할 수 없다
class ChatAttachmentStompIntegrationTest extends ChatAttachmentIntegrationTest {

	private static final Duration WAIT = Duration.ofSeconds(10);

	@LocalServerPort
	private int port;

	@Autowired
	private ChatSessionRegistry sessionRegistry;

	private final List<Client> clients = new CopyOnWriteArrayList<>();

	@AfterEach
	void closeClients() {
		for (Client client : clients) {
			client.close();
		}
		clients.clear();
	}

	@Test
	void 새_메시지_방송에_첨부와_보기_주소가_실리고_삭제_표시_자리는_빈_목록이다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long teammate = joinedMember(team);
		long general = defaultChannel(leader, team);
		Client client = connected(teammate);
		BlockingQueue<JsonNode> received = client.subscribe(ChatRealtimePublisher.channelTopic(general));
		client.awaitSubscribed(teammate);
		String attachmentId = uploaded(leader, general, "image/jpeg", ChatImages.jpeg(321));

		ChatMessageView sent = sendWith(leader, general, "", List.of(attachmentId));

		JsonNode created = client.take(received);
		assertThat(created.path("type").asString()).isEqualTo("MESSAGE_CREATED");
		JsonNode attachment = created.path("message").path("attachments").path(0);
		assertThat(attachment.path("id").asString()).isEqualTo(attachmentId);
		assertThat(attachment.path("contentType").asString()).isEqualTo("image/jpeg");
		assertThat(attachment.path("size").asLong()).isEqualTo(321);
		assertThat(attachment.path("url").asString()).endsWith("&expires=3600");
		assertThat(attachment.path("downloadUrl").asString()).contains("disposition=attachment")
				.endsWith("&expires=3600");

		messageService.edit(leader, sent.id(), "설명 추가");
		JsonNode updated = client.take(received);
		assertThat(updated.path("type").asString()).isEqualTo("MESSAGE_UPDATED");
		assertThat(updated.path("message").path("attachments").path(0).path("id").asString()).isEqualTo(attachmentId);

		reply(teammate, general, sent.id(), "답글");
		client.take(received);
		client.take(received);
		messageService.delete(leader, sent.id());
		JsonNode deleted = client.take(received);
		assertThat(deleted.path("message").path("deleted").asBoolean()).isTrue();
		assertThat(deleted.path("message").path("attachments").isArray()).isTrue();
		assertThat(deleted.path("message").path("attachments")).isEmpty();
	}

	@Test
	void 팀원이_아니거나_추방된_회원은_첨부가_실리는_채널_토픽을_구독할_수_없다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		long kicked = joinedMember(team);
		leaveService.kick(leader, team.id(), kicked);

		for (long viewer : new long[] { member(), adminMember(), kicked }) {
			Client client = connected(viewer);
			client.subscribe(ChatRealtimePublisher.channelTopic(general));
			assertThat(client.awaitClosed()).isTrue();
		}
	}

	private Client connected(long memberId) {
		WebSocketStompClient stomp = new WebSocketStompClient(new StandardWebSocketClient());
		stomp.setMessageConverter(new JacksonJsonMessageConverter());
		StompHeaders connectHeaders = new StompHeaders();
		connectHeaders.add("Authorization", "Bearer " + bearerFor(memberId));
		Client client = new Client(stomp);
		clients.add(client);
		stomp.connectAsync(URI.create("ws://localhost:" + port + "/ws"), new WebSocketHttpHeaders(), connectHeaders,
				client.handler).whenComplete((session, error) -> {
					if (error != null) {
						client.closed = true;
					} else {
						client.session = session;
					}
				});
		await().atMost(WAIT).until(() -> client.session != null || client.closed);
		assertThat(client.session).as("STOMP 연결").isNotNull();
		return client;
	}

	private final class Client {

		private final WebSocketStompClient stomp;
		private volatile StompSession session;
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

		boolean awaitClosed() {
			await().atMost(WAIT).until(() -> closed || (session != null && !session.isConnected()));
			return true;
		}

		// 구독이 서버 브로커에 등록될 때까지 기다린다. 등록 순서를 알 길이 없어 잠깐 쉰다
		void awaitSubscribed(long memberId) {
			await().atMost(WAIT).until(() -> sessionRegistry.openSessionCount(memberId) > 0);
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
			try {
				JsonNode value = queue.poll(WAIT.toMillis(), TimeUnit.MILLISECONDS);
				assertThat(value).as("웹소켓 메시지").isNotNull();
				return value;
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
