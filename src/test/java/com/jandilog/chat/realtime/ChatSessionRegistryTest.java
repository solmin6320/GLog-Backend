package com.jandilog.chat.realtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

// 웹소켓 동시 연결·구독 상한 (기능명세서 12장 '실시간 연결 상한', C-02·C-03·S2-C01·S2-C05,
// IP당·CONNECT 전 상한 C-14·S2-C15, 구독 빈도 C-15·S2-C16)
class ChatSessionRegistryTest {

	private static final String IP = "192.0.2.1";

	private final ChatSessionRegistry registry = new ChatSessionRegistry();
	private int sequence;

	@AfterEach
	void shutdown() {
		registry.shutdown();
	}

	@Test
	void 서버_전체_2000개를_넘는_새_연결은_받지_않는다() throws Exception {
		List<WebSocketSession> opened = new ArrayList<>();
		for (int i = 0; i < ChatSessionRegistry.MAX_SESSIONS; i++) {
			WebSocketSession session = session();
			assertThat(registry.opened(session, ipOf(i))).isTrue();
			// CONNECT 전 상한에 걸리지 않게 회원에 묶는다 (회원당 10개)
			assertThat(registry.bind(session.getId(), 100_000L + i / 10, later())).isTrue();
			opened.add(session);
		}
		assertThat(registry.canAccept("198.51.100.1")).isFalse();
		assertThat(registry.opened(session(), "198.51.100.1")).isFalse();
		assertThat(registry.openSessionCount()).isEqualTo(ChatSessionRegistry.MAX_SESSIONS);

		// 거부한 연결이 닫혀도 수가 줄지 않는다
		registry.closed("not-opened");
		assertThat(registry.openSessionCount()).isEqualTo(ChatSessionRegistry.MAX_SESSIONS);

		registry.closed(opened.get(0).getId());
		assertThat(registry.canAccept("198.51.100.1")).isTrue();
		assertThat(registry.opened(session(), "198.51.100.1")).isTrue();
	}

	@Test
	void 같은_IP의_연결은_CONNECT_전후를_합쳐_20개까지다() {
		List<WebSocketSession> sessions = new ArrayList<>();
		for (int i = 0; i < ChatSessionRegistry.MAX_SESSIONS_PER_IP; i++) {
			WebSocketSession session = session();
			assertThat(registry.opened(session, "203.0.113.7")).isTrue();
			sessions.add(session);
		}
		// 절반은 로그인해도 IP 몫은 그대로다
		for (int i = 0; i < 10; i++) {
			assertThat(registry.bind(sessions.get(i).getId(), 1L, later())).isTrue();
		}

		assertThat(registry.canAccept("203.0.113.7")).isFalse();
		assertThat(registry.opened(session(), "203.0.113.7")).isFalse();
		assertThat(registry.openSessionCountOfIp("203.0.113.7")).isEqualTo(ChatSessionRegistry.MAX_SESSIONS_PER_IP);
		// 다른 IP는 따로 센다
		assertThat(registry.opened(session(), "203.0.113.8")).isTrue();

		registry.closed(sessions.get(0).getId());
		assertThat(registry.opened(session(), "203.0.113.7")).isTrue();
	}

	@Test
	void CONNECT_전_연결은_서버_전체_200개까지고_로그인하면_몫이_빈다() {
		List<WebSocketSession> sessions = new ArrayList<>();
		for (int i = 0; i < ChatSessionRegistry.MAX_UNAUTHENTICATED_SESSIONS; i++) {
			WebSocketSession session = session();
			assertThat(registry.opened(session, ipOf(i))).isTrue();
			sessions.add(session);
		}
		assertThat(registry.unauthenticatedSessionCount()).isEqualTo(ChatSessionRegistry.MAX_UNAUTHENTICATED_SESSIONS);
		assertThat(registry.canAccept("198.51.100.1")).isFalse();
		assertThat(registry.opened(session(), "198.51.100.1")).isFalse();

		// 로그인한 세션은 CONNECT 전 몫에서 빠진다
		registry.bind(sessions.get(0).getId(), 1L, later());
		assertThat(registry.unauthenticatedSessionCount()).isEqualTo(ChatSessionRegistry.MAX_UNAUTHENTICATED_SESSIONS - 1);
		assertThat(registry.opened(session(), "198.51.100.1")).isTrue();
		assertThat(registry.opened(session(), "198.51.100.2")).isFalse();

		// 로그인한 세션이 닫혀도 CONNECT 전 몫은 늘지 않고, CONNECT 전 세션이 닫히면 하나 빈다
		registry.closed(sessions.get(0).getId());
		assertThat(registry.opened(session(), "198.51.100.2")).isFalse();
		registry.closed(sessions.get(1).getId());
		assertThat(registry.opened(session(), "198.51.100.2")).isTrue();
		assertThat(registry.openSessionCount()).isEqualTo(ChatSessionRegistry.MAX_UNAUTHENTICATED_SESSIONS);
	}

	@Test
	void 닫힌_세션은_묶이지_않고_CONNECT_전_수도_다시_빼지_않는다() {
		WebSocketSession session = openedSession();
		registry.closed(session.getId());

		assertThat(registry.bind(session.getId(), 1L, later())).isFalse();
		assertThat(registry.unauthenticatedSessionCount()).isZero();
		assertThat(registry.openSessionCountOfIp(IP)).isZero();
	}

	@Test
	void 회원당_10개를_넘으면_가장_오래된_세션을_닫는다() throws Exception {
		List<WebSocketSession> sessions = new ArrayList<>();
		for (int i = 0; i < ChatSessionRegistry.MAX_SESSIONS_PER_MEMBER; i++) {
			WebSocketSession session = openedSession();
			assertThat(registry.bind(session.getId(), 7L, later())).isTrue();
			sessions.add(session);
		}
		WebSocketSession eleventh = openedSession();

		assertThat(registry.bind(eleventh.getId(), 7L, later())).isTrue();

		verify(sessions.get(0)).close(CloseStatus.POLICY_VIOLATION);
		verify(sessions.get(1), never()).close(any());
		verify(eleventh, never()).close(any());
		assertThat(registry.openSessionCount(7L)).isEqualTo(ChatSessionRegistry.MAX_SESSIONS_PER_MEMBER);
	}

	@Test
	void 다른_회원의_세션은_상한에_들어가지_않는다() throws Exception {
		for (int i = 0; i < ChatSessionRegistry.MAX_SESSIONS_PER_MEMBER; i++) {
			registry.bind(openedSession().getId(), 1L, later());
		}
		WebSocketSession other = openedSession();

		registry.bind(other.getId(), 2L, later());

		assertThat(registry.openSessionCount(1L)).isEqualTo(ChatSessionRegistry.MAX_SESSIONS_PER_MEMBER);
		assertThat(registry.openSessionCount(2L)).isEqualTo(1);
	}

	@Test
	void 이미_묶인_세션이나_닫힌_세션은_다시_묶지_않는다() {
		WebSocketSession session = openedSession();
		assertThat(registry.bind(session.getId(), 3L, later())).isTrue();
		assertThat(registry.bind(session.getId(), 4L, later())).isFalse();

		registry.closed(session.getId());
		assertThat(registry.bind(session.getId(), 3L, later())).isFalse();
		assertThat(registry.openSessionCount(3L)).isZero();
	}

	@Test
	void 같은_구독_id나_같은_목적지는_두_번_받지_않는다() {
		String sessionId = openedSession().getId();

		assertThat(registry.addSubscription(sessionId, "s1", "/topic/channels/1")).isTrue();
		assertThat(registry.addSubscription(sessionId, "s2", "/topic/channels/1")).isFalse();
		assertThat(registry.addSubscription(sessionId, "s1", "/topic/channels/2")).isFalse();

		registry.removeSubscription(sessionId, "s1");
		assertThat(registry.addSubscription(sessionId, "s2", "/topic/channels/1")).isTrue();
	}

	@Test
	void 세션당_구독은_60개까지다() {
		String sessionId = openedSession().getId();
		for (int i = 0; i < ChatSessionRegistry.MAX_SUBSCRIPTIONS_PER_SESSION; i++) {
			assertThat(registry.addSubscription(sessionId, "s" + i, "/topic/channels/" + (i + 1))).isTrue();
		}

		assertThat(registry.addSubscription(sessionId, "extra", "/topic/channels/999")).isFalse();
		// 다른 세션은 따로 센다
		assertThat(registry.addSubscription(openedSession().getId(), "s0", "/topic/channels/1")).isTrue();
	}

	@Test
	void SUBSCRIBE는_세션당_1분에_200번까지다() {
		String sessionId = openedSession().getId();
		for (int i = 0; i < ChatSessionRegistry.MAX_SUBSCRIBES_PER_WINDOW; i++) {
			assertThat(registry.addSubscription(sessionId, "z", "/topic/channels/" + (i % 50 + 1))).isTrue();
			registry.removeSubscription(sessionId, "z");
		}

		assertThat(registry.addSubscription(sessionId, "z", "/topic/channels/1")).isFalse();
		// 다른 세션은 따로 센다
		assertThat(registry.addSubscription(openedSession().getId(), "z", "/topic/channels/1")).isTrue();
	}

	@Test
	void 열리지_않았거나_닫힌_세션의_구독은_기록하지_않는다() {
		assertThat(registry.addSubscription("unknown", "s1", "/user/queue/notifications")).isFalse();
		String sessionId = openedSession().getId();
		registry.closed(sessionId);
		assertThat(registry.addSubscription(sessionId, "s1", "/user/queue/notifications")).isFalse();
	}

	private WebSocketSession openedSession() {
		WebSocketSession session = session();
		assertThat(registry.opened(session, IP)).isTrue();
		return session;
	}

	private WebSocketSession session() {
		WebSocketSession session = mock(WebSocketSession.class);
		when(session.getId()).thenReturn("session-" + (++sequence));
		return session;
	}

	// 서로 다른 IP
	private static String ipOf(int index) {
		return "10.0." + (index / 250) + "." + (index % 250);
	}

	private static Instant later() {
		return Instant.now().plusSeconds(3600);
	}

}
