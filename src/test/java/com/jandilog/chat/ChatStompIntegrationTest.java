package com.jandilog.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;
import java.net.Socket;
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
import org.springframework.messaging.converter.JacksonJsonMessageConverter;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.socket.messaging.WebSocketStompClient;

import tools.jackson.databind.JsonNode;
import com.jandilog.chat.dto.ChatMessageView;
import com.jandilog.chat.realtime.ChatRealtimePublisher;
import com.jandilog.chat.realtime.ChatSessionRegistry;
import com.jandilog.chat.support.ChatIntegrationTest;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.service.MemberAdminService;
import com.jandilog.testsupport.auth.TestTokens;

// 팀 채팅 STOMP 웹소켓: CONNECT 인증, 구독 권한, 실시간 전달, 팀 탈퇴·추방·삭제 때 세션 종료 (기능명세서 12장, DB명세서 4-7)
class ChatStompIntegrationTest extends ChatIntegrationTest {

	private static final Duration WAIT = Duration.ofSeconds(10);
	// CONNECT 전 연결 서버 전체 몫
	private static final int UNAUTHENTICATED_LIMIT = 200;

	@LocalServerPort
	private int port;

	@Autowired
	private ChatSessionRegistry sessionRegistry;
	@Autowired
	private ChatRealtimePublisher publisher;
	@Autowired
	private MemberAdminService memberAdminService;

	private final List<Client> clients = new CopyOnWriteArrayList<>();
	private final List<RawClient> rawClients = new CopyOnWriteArrayList<>();
	private final StandardWebSocketClient rawSocketClient = new StandardWebSocketClient();
	private final List<Socket> sockets = new CopyOnWriteArrayList<>();

	@AfterEach
	void closeClients() {
		for (Client client : clients) {
			client.close();
		}
		clients.clear();
		for (RawClient client : rawClients) {
			client.close();
		}
		rawClients.clear();
		for (Socket socket : sockets) {
			try {
				socket.close();
			} catch (IOException e) {
				// 테스트 정리
			}
		}
		sockets.clear();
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
		assertThat(created.path("type").asString()).isEqualTo("MESSAGE_CREATED");
		assertThat(created.path("message").path("id").asString()).isEqualTo(sent.id());
		// 회원 id도 GraphQL처럼 문자열이다
		assertThat(created.path("message").path("author").path("id").isString()).isTrue();
		assertThat(created.path("message").path("author").path("id").asString()).isEqualTo(Long.toString(leader));
		assertThat(created.path("message").path("mentions").path(0).path("id").isString()).isTrue();
		assertThat(created.path("message").path("mentions").path(0).path("id").asString())
				.isEqualTo(Long.toString(teammate));
		assertThat(created.path("message").path("content").asString()).startsWith("실시간");

		reply(leader, general, sent.id(), "답글");
		JsonNode replyCreated = client.take(received);
		JsonNode threadUpdated = client.take(received);
		assertThat(replyCreated.path("message").path("parentId").asString()).isEqualTo(sent.id());
		assertThat(threadUpdated.path("type").asString()).isEqualTo("THREAD_UPDATED");
		assertThat(threadUpdated.path("replyCount").asInt()).isEqualTo(1);

		messageService.edit(leader, sent.id(), "고친 글");
		JsonNode updated = client.take(received);
		assertThat(updated.path("type").asString()).isEqualTo("MESSAGE_UPDATED");
		assertThat(updated.path("message").path("editedAt").isString()).isTrue();

		messageService.delete(leader, sent.id());
		JsonNode deleted = client.take(received);
		assertThat(deleted.path("type").asString()).isEqualTo("MESSAGE_UPDATED");
		assertThat(deleted.path("message").path("deleted").asBoolean()).isTrue();
		assertThat(deleted.path("message").path("content").asString()).isEmpty();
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
		assertThat(created.path("type").asString()).isEqualTo("CHANNEL_CREATED");
		assertThat(created.path("name").asString()).isEqualTo("새채널");
		assertThat(renamed.path("type").asString()).isEqualTo("CHANNEL_RENAMED");
		assertThat(renamed.path("name").asString()).isEqualTo("바뀐채널");
		assertThat(deleted.path("type").asString()).isEqualTo("CHANNEL_DELETED");
		assertThat(deleted.path("channelId").asString()).isEqualTo(channelId);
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

		assertThat(mine.take(myQueue).path("type").asString()).isEqualTo("TEST");
		assertThat(others.poll(otherQueue, Duration.ofMillis(500))).isNull();
	}

	// ----- 명령 허용 목록 (C-01) -----

	@Test
	void 클라이언트가_보낸_MESSAGE_프레임은_구독자에게_가지_않고_연결이_닫힌다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long victim = joinedMember(team);
		long general = defaultChannel(leader, team);
		Client victimClient = connected(victim);
		BlockingQueue<JsonNode> channelQueue = victimClient.subscribe(ChatRealtimePublisher.channelTopic(general));
		BlockingQueue<JsonNode> teamQueue = victimClient.subscribe(ChatRealtimePublisher.teamChannelsTopic(team.id()));
		BlockingQueue<JsonNode> myQueue = victimClient.subscribe("/user/queue/notifications");
		victimClient.awaitSubscribed(sessionRegistry, victim);

		String[] destinations = {ChatRealtimePublisher.channelTopic(general),
				ChatRealtimePublisher.teamChannelsTopic(team.id()), "/user/" + victim + "/queue/notifications"};
		for (String destination : destinations) {
			RawClient attacker = rawConnected(member());
			attacker.send("MESSAGE\ndestination:" + destination + "\ncontent-type:application/json\nsubscription:x\n"
					+ "message-id:forged\n\n{\"type\":\"MESSAGE_CREATED\",\"channelId\":\"" + general + "\"}\0");
			attacker.awaitClosed();
		}

		assertThat(victimClient.poll(channelQueue, Duration.ofMillis(700))).isNull();
		assertThat(victimClient.poll(teamQueue, Duration.ofMillis(100))).isNull();
		assertThat(victimClient.poll(myQueue, Duration.ofMillis(100))).isNull();
		assertThat(victimClient.session.isConnected()).isTrue();
	}

	@Test
	void 팀원이_보낸_MESSAGE_프레임도_자기_채널에_퍼지지_않는다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long teammate = joinedMember(team);
		long general = defaultChannel(leader, team);
		Client leaderClient = connected(leader);
		BlockingQueue<JsonNode> queue = leaderClient.subscribe(ChatRealtimePublisher.channelTopic(general));
		leaderClient.awaitSubscribed(sessionRegistry, leader);

		RawClient forger = rawConnected(teammate);
		forger.send("SUBSCRIBE\nid:s1\ndestination:" + ChatRealtimePublisher.channelTopic(general) + "\n\n\0");
		forger.send("MESSAGE\ndestination:" + ChatRealtimePublisher.channelTopic(general) + "\n\n{}\0");

		forger.awaitClosed();
		assertThat(leaderClient.poll(queue, Duration.ofMillis(700))).isNull();
	}

	@Test
	void 하트비트는_받는다() {
		long member = member();
		RawClient client = rawConnected(member);

		client.send("\n");
		client.send("SUBSCRIBE\nid:s1\ndestination:/user/queue/notifications\n\n\0");
		client.awaitUserMessage(publisher, member);

		assertThat(client.closed).isFalse();
	}

	// 서버는 10초 간격으로 보내고 클라이언트에게는 요구하지 않는다. 받겠다고 하지 않은 연결에는 보내지 않는다
	@Test
	void 하트비트를_받겠다는_클라이언트에만_보낸다() {
		RawClient silent = rawConnected(member());
		RawClient client = raw();
		client.send("CONNECT\naccept-version:1.2\nhost:localhost\nheart-beat:0,1000\nAuthorization:Bearer "
				+ bearerFor(member()) + "\n\n\0");
		await().atMost(WAIT).until(() -> client.frames.stream().anyMatch(f -> f.startsWith("CONNECTED")));

		assertThat(client.frames.getFirst()).contains("heart-beat:10000,0");
		await().atMost(Duration.ofSeconds(25)).until(() -> client.frames.contains("\n"));
		assertThat(silent.frames).doesNotContain("\n");
		assertThat(client.closed).isFalse();
		assertThat(silent.closed).isFalse();
	}

	// ----- 구독 상한 (S2-C01, C-03) -----

	@Test
	void 같은_목적지를_두_번_구독하면_연결이_닫힌다() {
		long member = member();
		Client client = connected(member);

		client.subscribe("/user/queue/notifications");
		client.subscribe("/user/queue/notifications");

		assertThat(client.awaitClosed()).isTrue();
	}

	@Test
	void 같은_구독_id를_다시_쓰면_연결이_닫힌다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		RawClient client = rawConnected(leader);

		client.send("SUBSCRIBE\nid:same\ndestination:/user/queue/notifications\n\n\0");
		client.send("SUBSCRIBE\nid:same\ndestination:" + ChatRealtimePublisher.teamChannelsTopic(team.id())
				+ "\n\n\0");

		client.awaitClosed();
	}

	@Test
	void 세션당_구독은_60개까지이고_구독을_풀면_다시_할_수_있다() {
		long leader = member();
		CreatedTeam first = chatTeam(leader);
		CreatedTeam second = chatTeam(leader);
		for (int i = 2; i <= 50; i++) {
			channelService.create(leader, first.id(), "가" + i);
		}
		for (int i = 2; i <= 12; i++) {
			channelService.create(leader, second.id(), "나" + i);
		}
		List<String> destinations = new java.util.ArrayList<>();
		destinations.add("/user/queue/notifications");
		for (CreatedTeam team : List.of(first, second)) {
			destinations.add(ChatRealtimePublisher.teamChannelsTopic(team.id()));
			channelService.teamChannels(leader, team.id())
					.forEach(c -> destinations.add(ChatRealtimePublisher.channelTopic(Long.parseLong(c.id()))));
		}
		assertThat(destinations.size()).isGreaterThan(61);
		RawClient client = rawConnected(leader);
		StringBuilder frames = new StringBuilder();
		for (int i = 0; i < 60; i++) {
			frames.append("SUBSCRIBE\nid:s").append(i).append("\ndestination:").append(destinations.get(i))
					.append("\n\n\0");
		}
		client.send(frames.toString());
		client.send("UNSUBSCRIBE\nid:s59\n\n\0");
		client.send("SUBSCRIBE\nid:again\ndestination:" + destinations.get(60) + "\n\n\0");
		client.awaitUserMessage(publisher, leader);
		assertThat(client.closed).isFalse();

		client.send("SUBSCRIBE\nid:over\ndestination:" + destinations.get(61) + "\n\n\0");

		client.awaitClosed();
	}

	@Test
	void SUBSCRIBE를_1분에_200번_넘게_보내면_연결이_닫힌다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		String topic = ChatRealtimePublisher.teamChannelsTopic(team.id());
		RawClient client = rawConnected(leader);
		StringBuilder pairs = new StringBuilder();
		// 199번 + 아래 알림 큐 구독 1번 = 200번
		for (int i = 0; i < 199; i++) {
			pairs.append("SUBSCRIBE\nid:z\ndestination:").append(topic).append("\n\n\0UNSUBSCRIBE\nid:z\n\n\0");
		}
		// 받는 메시지 16KB 상한 아래로 나눠 보낸다
		int half = pairs.length() / 2;
		int cut = pairs.indexOf("SUBSCRIBE", half);
		client.send(pairs.substring(0, cut));
		client.send(pairs.substring(cut));
		client.send("SUBSCRIBE\nid:n\ndestination:/user/queue/notifications\n\n\0");
		client.awaitUserMessage(publisher, leader);
		assertThat(client.closed).isFalse();
		client.send("UNSUBSCRIBE\nid:n\n\n\0");

		client.send("SUBSCRIBE\nid:z\ndestination:" + topic + "\n\n\0");

		client.awaitClosed();
	}

	// ----- 동시 연결 상한 (C-02, S2-C05) -----

	@Test
	void 같은_IP의_CONNECT_전_연결은_20개까지이고_로그인한_연결은_그보다_많이_받는다() {
		// 테스트 서버에는 루프백으로 붙어 X-Forwarded-For 맨 뒤 값을 접속 IP로 본다
		for (int i = 0; i < 20; i++) {
			raw("198.51.100.77");
		}
		await().atMost(WAIT).until(() -> sessionRegistry.openSessionCountOfIp("198.51.100.77") == 20);

		assertThatThrownBy(() -> raw("198.51.100.77")).isInstanceOf(IllegalStateException.class);
		// 앞쪽 값을 바꿔도 맨 뒤 값으로 센다
		assertThatThrownBy(() -> raw("10.1.1.1, 198.51.100.77")).isInstanceOf(IllegalStateException.class);
		Client other = connect(bearerFor(member()), forwardedFor("198.51.100.78"));
		assertThat(other.awaitConnected()).isTrue();

		// 로그인한 연결은 20개를 넘어도 받는다
		for (int i = 0; i < 25; i++) {
			assertThat(connect(bearerFor(member()), forwardedFor("198.51.100.79")).awaitConnected()).isTrue();
		}
		assertThat(sessionRegistry.openSessionCountOfIp("198.51.100.79")).isEqualTo(25);
	}

	@Test
	void CONNECT_전_몫이_차면_가장_오래된_CONNECT_전_연결이_1013으로_닫히고_새_회원은_연결된다() throws IOException {
		await().atMost(WAIT).until(() -> sessionRegistry.unauthenticatedSessionCount() == 0);
		Client before = connected(member());
		// IP 10개 × 20개 = CONNECT 전 200개. 닫기 코드를 그대로 읽으려고 TCP로 직접 업그레이드한다
		// (Tomcat 웹소켓 클라이언트는 1013을 1002로 바꿔 알린다)
		for (int i = 0; i < UNAUTHENTICATED_LIMIT; i++) {
			tcpUpgraded("198.51.101." + (i / 20));
			if (i == 0) {
				await().atMost(WAIT).until(() -> sessionRegistry.unauthenticatedSessionCount() == 1);
			}
		}
		await().atMost(WAIT).until(() -> sessionRegistry.unauthenticatedSessionCount() == UNAUTHENTICATED_LIMIT);

		Client newcomer = connect(bearerFor(member()), forwardedFor("198.51.101.200"));

		assertThat(newcomer.awaitConnected()).isTrue();
		assertThat(closeCode(sockets.get(0))).isEqualTo(CloseStatus.SERVICE_OVERLOAD.getCode());
		await().atMost(WAIT).until(() -> sessionRegistry.openSessionCountOfIp("198.51.101.0") == 19);
		for (int ip = 1; ip < 10; ip++) {
			assertThat(sessionRegistry.openSessionCountOfIp("198.51.101." + ip)).isEqualTo(20);
		}
		assertThat(before.session.isConnected()).isTrue();
		assertThat(sessionRegistry.unauthenticatedSessionCount()).isEqualTo(UNAUTHENTICATED_LIMIT - 1);
	}

	@Test
	void 회원당_연결이_10개를_넘으면_가장_오래된_연결을_닫는다() {
		long member = member();
		List<Client> sessions = new java.util.ArrayList<>();
		for (int i = 0; i < 10; i++) {
			sessions.add(connected(member));
			int expected = i + 1;
			await().atMost(WAIT).until(() -> sessionRegistry.openSessionCount(member) == expected);
		}

		Client eleventh = connected(member);

		assertThat(sessions.get(0).awaitClosed()).isTrue();
		assertThat(eleventh.session.isConnected()).isTrue();
		await().atMost(WAIT).until(() -> sessionRegistry.openSessionCount(member) == 10);
		for (int i = 1; i < 10; i++) {
			assertThat(sessions.get(i).session.isConnected()).isTrue();
		}
	}

	@Test
	void CONNECT를_보내지_않은_연결은_10초_뒤_닫힌다() {
		RawClient idle = raw();
		long started = System.nanoTime();

		await().atMost(Duration.ofSeconds(20)).until(() -> idle.closed);

		assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThan(Duration.ofSeconds(8));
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

	// ----- 이용 정지 (기능명세서 9장 '회원 관리') -----

	@Test
	void 이용_정지되면_그_회원의_모든_웹소켓_세션이_1008로_닫히고_다시_연결할_수_없다() {
		long admin = adminMember();
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long suspended = joinedMember(team);
		long stays = joinedMember(team);
		RawClient first = rawConnected(suspended);
		RawClient second = rawConnected(suspended);
		Client staysClient = connected(stays);

		memberAdminService.suspend(admin, Long.toString(suspended), "정지");

		await().atMost(WAIT).until(() -> first.closed && second.closed);
		assertThat(first.closeStatus.getCode()).isEqualTo(CloseStatus.POLICY_VIOLATION.getCode());
		assertThat(second.closeStatus.getCode()).isEqualTo(CloseStatus.POLICY_VIOLATION.getCode());
		assertThat(staysClient.session.isConnected()).isTrue();
		assertThat(connect(bearerFor(suspended)).awaitConnectFailedOrClosed()).isTrue();

		memberAdminService.unsuspend(admin, Long.toString(suspended));
		assertThat(connected(suspended).session.isConnected()).isTrue();
	}

	@Test
	void 정지된_회원의_남은_세션은_채널_팀_개인_알림_구독이_모두_거부된다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		long target = joinedMember(team);
		String[] destinations = {ChatRealtimePublisher.channelTopic(general),
				ChatRealtimePublisher.teamChannelsTopic(team.id()), "/user/queue/notifications"};

		for (String destination : destinations) {
			members.setStatus(target, MemberStatus.ACTIVE);
			RawClient client = rawConnected(target);
			// 정지 이벤트 없이 상태만 바꿔 정지와 구독이 엇갈린 경우를 만든다
			members.setStatus(target, MemberStatus.SUSPENDED);

			client.send("SUBSCRIBE\nid:s1\ndestination:" + destination + "\n\n\0");

			client.awaitClosed();
		}
		members.setStatus(target, MemberStatus.ACTIVE);
	}

	// ----- 도우미 -----

	// 원시 STOMP 프레임을 보내는 웹소켓 클라이언트
	private RawClient raw() {
		return raw(null);
	}

	private RawClient raw(String forwardedFor) {
		RawClient client = new RawClient();
		rawClients.add(client);
		try {
			client.session = rawSocketClient
					.execute(client, forwardedFor(forwardedFor), URI.create("ws://localhost:" + port + "/ws"))
					.get(10, TimeUnit.SECONDS);
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
		return client;
	}

	private RawClient rawConnected(long memberId) {
		RawClient client = raw();
		client.send("CONNECT\naccept-version:1.2\nhost:localhost\nAuthorization:Bearer " + bearerFor(memberId)
				+ "\n\n\0");
		await().atMost(WAIT).until(() -> client.frames.stream().anyMatch(f -> f.startsWith("CONNECTED")));
		return client;
	}

	private static final class RawClient extends TextWebSocketHandler {

		private final List<String> frames = new CopyOnWriteArrayList<>();
		private volatile WebSocketSession session;
		private volatile boolean closed;
		private volatile CloseStatus closeStatus;

		@Override
		protected void handleTextMessage(WebSocketSession session, TextMessage message) {
			frames.add(message.getPayload());
		}

		@Override
		public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
			closeStatus = status;
			closed = true;
		}

		void send(String payload) {
			try {
				session.sendMessage(new TextMessage(payload));
			} catch (IOException | IllegalStateException e) {
				closed = true;
			}
		}

		// 개인 큐 구독이 브로커에 등록될 때까지 소식을 다시 보내며 받기를 기다린다
		void awaitUserMessage(ChatRealtimePublisher publisher, long memberId) {
			await().atMost(WAIT).pollInterval(Duration.ofMillis(200)).until(() -> {
				if (closed) {
					return true;
				}
				publisher.toUser(memberId, Map.of("type", "ALIVE"));
				return frames.stream().anyMatch(f -> f.startsWith("MESSAGE") && f.contains("ALIVE"));
			});
		}

		// ERROR 프레임을 받거나 연결이 닫힐 때까지 기다린다
		void awaitClosed() {
			await().atMost(WAIT).until(() -> closed || frames.stream().anyMatch(f -> f.startsWith("ERROR")));
		}

		void close() {
			try {
				if (session != null && session.isOpen()) {
					session.close();
				}
			} catch (IOException e) {
				// 테스트 정리
			}
		}

	}

	// 웹소켓 업그레이드만 하고 아무것도 보내지 않는 TCP 연결
	private Socket tcpUpgraded(String forwardedFor) throws IOException {
		Socket socket = new Socket("localhost", port);
		sockets.add(socket);
		socket.setSoTimeout((int) WAIT.toMillis());
		String request = "GET /ws HTTP/1.1\r\nHost: localhost:" + port + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
				+ "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n"
				+ "Sec-WebSocket-Protocol: v12.stomp\r\nX-Forwarded-For: " + forwardedFor + "\r\n\r\n";
		socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
		socket.getOutputStream().flush();
		StringBuilder head = new StringBuilder();
		InputStream in = socket.getInputStream();
		while (!head.toString().endsWith("\r\n\r\n")) {
			int b = in.read();
			if (b < 0) {
				break;
			}
			head.append((char) b);
		}
		assertThat(head.toString()).startsWith("HTTP/1.1 101");
		return socket;
	}

	// 서버가 보낸 첫 프레임이 닫기 프레임이면 그 코드
	private static int closeCode(Socket socket) throws IOException {
		InputStream in = socket.getInputStream();
		int opcode = in.read() & 0x0F;
		int length = in.read() & 0x7F;
		assertThat(opcode).isEqualTo(0x8);
		assertThat(length).isGreaterThanOrEqualTo(2);
		return (in.read() << 8) | in.read();
	}

	private static WebSocketHttpHeaders forwardedFor(String value) {
		WebSocketHttpHeaders headers = new WebSocketHttpHeaders();
		if (value != null) {
			headers.add("X-Forwarded-For", value);
		}
		return headers;
	}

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
		stomp.setMessageConverter(new JacksonJsonMessageConverter());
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
