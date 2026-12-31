package com.jandilog.chat.realtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

// 웹소켓 동시 연결·구독 상한 (기능명세서 12장 '실시간 연결 상한', C-02·C-03·S2-C01·S2-C05,
// IP당·CONNECT 전 상한 C-14·S2-C15, CONNECT 전 몫이 차면 가장 오래된 것을 닫음 S2-C15·C-19, 구독 빈도 C-15·S2-C16)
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
	void 같은_IP의_연결은_CONNECT_전후를_합쳐_200개까지다() {
		List<WebSocketSession> sessions = new ArrayList<>();
		for (int i = 0; i < ChatSessionRegistry.MAX_SESSIONS_PER_IP; i++) {
			WebSocketSession session = session();
			assertThat(registry.opened(session, "203.0.113.7")).isTrue();
			sessions.add(session);
			// 마지막 10개는 CONNECT 전으로 둔다. 로그인해도 IP 몫은 그대로다
			if (i < ChatSessionRegistry.MAX_SESSIONS_PER_IP - 10) {
				assertThat(registry.bind(session.getId(), i / 10 + 1L, later())).isTrue();
			}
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
	void 같은_IP의_CONNECT_전_연결은_20개까지이고_로그인하거나_닫히면_자리가_난다() {
		List<WebSocketSession> sessions = new ArrayList<>();
		for (int i = 0; i < ChatSessionRegistry.MAX_UNAUTHENTICATED_SESSIONS_PER_IP; i++) {
			WebSocketSession session = session();
			assertThat(registry.opened(session, "203.0.113.7")).isTrue();
			sessions.add(session);
		}
		assertThat(registry.canAccept("203.0.113.7")).isFalse();
		assertThat(registry.opened(session(), "203.0.113.7")).isFalse();
		assertThat(registry.canAccept("203.0.113.8")).isTrue();

		// 로그인한 만큼만 새로 받는다
		assertThat(registry.bind(sessions.get(0).getId(), 1L, later())).isTrue();
		assertThat(registry.opened(session(), "203.0.113.7")).isTrue();
		assertThat(registry.opened(session(), "203.0.113.7")).isFalse();

		// 로그인한 연결이 닫혀도 CONNECT 전 자리는 그대로고, CONNECT 전 연결이 닫히면 한 자리만 난다
		registry.closed(sessions.get(0).getId());
		assertThat(registry.canAccept("203.0.113.7")).isFalse();
		registry.closed(sessions.get(1).getId());
		registry.closed(sessions.get(1).getId());
		assertThat(registry.opened(session(), "203.0.113.7")).isTrue();
		assertThat(registry.opened(session(), "203.0.113.7")).isFalse();
		assertThat(registry.openSessionCountOfIp("203.0.113.7"))
				.isEqualTo(ChatSessionRegistry.MAX_UNAUTHENTICATED_SESSIONS_PER_IP);
	}

	@Test
	void 밀려난_CONNECT_전_연결의_IP는_한_자리만_돌려받는다() {
		for (int i = 0; i < ChatSessionRegistry.MAX_UNAUTHENTICATED_SESSIONS_PER_IP; i++) {
			assertThat(registry.opened(session(), "203.0.113.7")).isTrue();
		}
		int others = ChatSessionRegistry.MAX_UNAUTHENTICATED_SESSIONS
				- ChatSessionRegistry.MAX_UNAUTHENTICATED_SESSIONS_PER_IP;
		for (int i = 0; i < others; i++) {
			assertThat(registry.opened(session(), ipOf(i))).isTrue();
		}
		assertThat(registry.canAccept("203.0.113.7")).isFalse();

		assertThat(registry.opened(session(), "198.51.100.1")).isTrue();

		assertThat(registry.openSessionCountOfIp("203.0.113.7"))
				.isEqualTo(ChatSessionRegistry.MAX_UNAUTHENTICATED_SESSIONS_PER_IP - 1);
		assertThat(registry.canAccept("203.0.113.7")).isTrue();
	}

	@Test
	void CONNECT_전_몫이_차면_가장_오래된_CONNECT_전_연결을_1013으로_닫고_새_연결을_받는다() throws Exception {
		WebSocketSession member = session();
		assertThat(registry.opened(member, "198.51.100.200")).isTrue();
		assertThat(registry.bind(member.getId(), 1L, later())).isTrue();
		List<WebSocketSession> sessions = new ArrayList<>();
		for (int i = 0; i < ChatSessionRegistry.MAX_UNAUTHENTICATED_SESSIONS; i++) {
			WebSocketSession session = session();
			assertThat(registry.opened(session, ipOf(i))).isTrue();
			sessions.add(session);
		}
		assertThat(registry.unauthenticatedSessionCount()).isEqualTo(ChatSessionRegistry.MAX_UNAUTHENTICATED_SESSIONS);
		assertThat(registry.canAccept("198.51.100.1")).isTrue();

		WebSocketSession newcomer = session();
		assertThat(registry.opened(newcomer, "198.51.100.1")).isTrue();

		verify(sessions.get(0)).close(CloseStatus.SERVICE_OVERLOAD);
		verify(sessions.get(1), never()).close(any());
		verify(newcomer, never()).close(any());
		verify(member, never()).close(any());
		assertThat(registry.unauthenticatedSessionCount()).isEqualTo(ChatSessionRegistry.MAX_UNAUTHENTICATED_SESSIONS);
		assertThat(registry.openSessionCount()).isEqualTo(ChatSessionRegistry.MAX_UNAUTHENTICATED_SESSIONS + 1);
		assertThat(registry.openSessionCountOfIp(ipOf(0))).isZero();
		// 밀려난 연결은 CONNECT가 늦게 와도 묶이지 않고, 새 연결은 묶인다
		assertThat(registry.bind(sessions.get(0).getId(), 2L, later())).isFalse();
		assertThat(registry.bind(newcomer.getId(), 2L, later())).isTrue();
		assertThat(registry.unauthenticatedSessionCount()).isEqualTo(ChatSessionRegistry.MAX_UNAUTHENTICATED_SESSIONS - 1);

		// 다음 새 연결은 빈 자리를 쓰고, 그다음은 남은 것 중 가장 오래된 것을 민다
		WebSocketSession next = session();
		assertThat(registry.opened(next, "198.51.100.2")).isTrue();
		verify(sessions.get(1), never()).close(any());
		assertThat(registry.opened(session(), "198.51.100.3")).isTrue();
		verify(sessions.get(1)).close(CloseStatus.SERVICE_OVERLOAD);
		verify(sessions.get(2), never()).close(any());
		verify(next, never()).close(any());
	}

	@Test
	void CONNECT_전_몫이_차도_서버_전체와_IP당_상한은_그대로다() {
		for (int i = 0; i < ChatSessionRegistry.MAX_UNAUTHENTICATED_SESSIONS; i++) {
			assertThat(registry.opened(session(), ipOf(i))).isTrue();
		}
		// 몫이 찬 채로 같은 IP의 CONNECT 전 20개를 넘기면 밀어내지 않고 거부한다
		for (int i = 0; i < ChatSessionRegistry.MAX_UNAUTHENTICATED_SESSIONS_PER_IP; i++) {
			assertThat(registry.opened(session(), "203.0.113.9")).isTrue();
		}
		WebSocketSession rejected = session();
		assertThat(registry.canAccept("203.0.113.9")).isFalse();
		assertThat(registry.opened(rejected, "203.0.113.9")).isFalse();
		assertThat(registry.unauthenticatedSessionCount()).isEqualTo(ChatSessionRegistry.MAX_UNAUTHENTICATED_SESSIONS);
		assertThat(registry.openSessionCountOfIp("203.0.113.9"))
				.isEqualTo(ChatSessionRegistry.MAX_UNAUTHENTICATED_SESSIONS_PER_IP);
	}

	@Test
	void 동시에_들어와도_CONNECT_전_몫을_넘지_않고_한_연결을_두_번_닫지_않는다() throws Exception {
		List<WebSocketSession> initial = new ArrayList<>();
		for (int i = 0; i < ChatSessionRegistry.MAX_UNAUTHENTICATED_SESSIONS; i++) {
			WebSocketSession session = session();
			assertThat(registry.opened(session, ipOf(i))).isTrue();
			initial.add(session);
		}
		int threads = 8;
		int opensPerThread = 50;
		List<WebSocketSession> newcomers = new ArrayList<>();
		for (int i = 0; i < threads * opensPerThread; i++) {
			newcomers.add(session());
		}
		AtomicInteger maxSeen = new AtomicInteger();
		List<WebSocketSession> bound = java.util.Collections.synchronizedList(new ArrayList<>());
		ExecutorService pool = Executors.newFixedThreadPool(threads + 2);
		CountDownLatch start = new CountDownLatch(1);
		List<Future<?>> futures = new ArrayList<>();
		for (int t = 0; t < threads; t++) {
			int offset = t * opensPerThread;
			futures.add(pool.submit(() -> {
				start.await();
				for (int i = 0; i < opensPerThread; i++) {
					assertThat(registry.opened(newcomers.get(offset + i), ipOf(1000 + offset + i))).isTrue();
					maxSeen.accumulateAndGet(registry.unauthenticatedSessionCount(), Math::max);
				}
				return null;
			}));
		}
		// 밀려나는 중인 처음 연결들이 동시에 CONNECT를 마친다
		for (int t = 0; t < 2; t++) {
			int from = t * 50;
			futures.add(pool.submit(() -> {
				start.await();
				for (int i = from; i < from + 50; i++) {
					WebSocketSession session = initial.get(i);
					if (registry.bind(session.getId(), 500L + i, later())) {
						bound.add(session);
					}
				}
				return null;
			}));
		}
		start.countDown();
		for (Future<?> future : futures) {
			future.get(30, TimeUnit.SECONDS);
		}
		pool.shutdown();

		assertThat(maxSeen.get()).isLessThanOrEqualTo(ChatSessionRegistry.MAX_UNAUTHENTICATED_SESSIONS);
		assertThat(registry.unauthenticatedSessionCount()).isEqualTo(ChatSessionRegistry.MAX_UNAUTHENTICATED_SESSIONS);
		assertThat(registry.openSessionCount()).isEqualTo(ChatSessionRegistry.MAX_UNAUTHENTICATED_SESSIONS + bound.size());
		List<WebSocketSession> all = new ArrayList<>(initial);
		all.addAll(newcomers);
		int closedCount = 0;
		for (WebSocketSession session : all) {
			verify(session, atMost(1)).close(any());
			if (org.mockito.Mockito.mockingDetails(session).getInvocations().stream()
					.anyMatch(invocation -> invocation.getMethod().getName().equals("close"))) {
				verify(session).close(CloseStatus.SERVICE_OVERLOAD);
				closedCount++;
			}
		}
		for (WebSocketSession session : bound) {
			verify(session, never()).close(any());
		}
		assertThat(closedCount).isEqualTo(all.size() - ChatSessionRegistry.MAX_UNAUTHENTICATED_SESSIONS - bound.size());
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
