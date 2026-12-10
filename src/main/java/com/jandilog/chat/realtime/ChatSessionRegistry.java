package com.jandilog.chat.realtime;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

import com.jandilog.team.service.TeamMembershipEndedEvent;

import jakarta.annotation.PreDestroy;

// 열린 채팅 웹소켓 세션을 회원별로 들고 있다가 닫는다: 토큰 만료 시각, 팀 탈퇴·추방·팀 삭제 (DB명세서 4-7).
// 동시 연결 상한(기능명세서 12장 '실시간 연결 상한'): 서버 전체 2000개(비인증 포함, 넘으면 새 연결 거부),
// 회원당 10개(넘으면 가장 오래된 세션을 닫음), CONNECT 없는 연결은 10초 뒤 닫음. 세션당 구독은 60개까지
@Component
public class ChatSessionRegistry {

	private static final Logger log = LoggerFactory.getLogger(ChatSessionRegistry.class);

	static final int MAX_SESSIONS = 2000;
	static final int MAX_SESSIONS_PER_MEMBER = 10;
	static final Duration CONNECT_DEADLINE = Duration.ofSeconds(10);
	// 한 팀의 채널 전부(50) + 팀 채널 소식(1) + 개인 알림 큐(1) = 52, 팀을 바꿀 때 겹치는 몫을 더해 60
	static final int MAX_SUBSCRIPTIONS_PER_SESSION = 60;

	private final Map<String, WebSocketSession> sessions = new ConcurrentHashMap<>();
	private final AtomicInteger openCount = new AtomicInteger();
	private final Map<String, Long> memberOfSession = new ConcurrentHashMap<>();
	// 회원별 세션, 묶인 순서(오래된 것부터). memberLock으로 지킨다
	private final Map<Long, LinkedHashSet<String>> sessionsOfMember = new HashMap<>();
	private final Object memberLock = new Object();
	// 세션별 구독 id → 목적지. 세션 맵 자체로 동기화한다
	private final Map<String, Map<String, String>> subscriptions = new ConcurrentHashMap<>();
	private final Map<String, ScheduledFuture<?>> connectTimers = new ConcurrentHashMap<>();
	private final Map<String, ScheduledFuture<?>> expiryTimers = new ConcurrentHashMap<>();
	private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
		Thread thread = new Thread(runnable, "chat-session-expiry");
		thread.setDaemon(true);
		return thread;
	});

	// 서버 전체 상한에 닿았는가 (핸드셰이크 전 빠른 거부용)
	public boolean isFull() {
		return openCount.get() >= MAX_SESSIONS;
	}

	// 새 연결을 센다. 상한을 넘으면 세지 않고 false. 받은 연결은 CONNECT 마감 타이머를 건다
	public boolean opened(WebSocketSession session) {
		if (openCount.incrementAndGet() > MAX_SESSIONS) {
			openCount.decrementAndGet();
			return false;
		}
		String sessionId = session.getId();
		sessions.put(sessionId, session);
		connectTimers.put(sessionId, scheduler.schedule(() -> {
			if (!memberOfSession.containsKey(sessionId)) {
				close(sessionId, CloseStatus.POLICY_VIOLATION);
			}
		}, CONNECT_DEADLINE.toMillis(), TimeUnit.MILLISECONDS));
		return true;
	}

	// CONNECT 인증이 끝난 세션을 회원에 묶고 토큰 만료 시각에 닫도록 걸어 둔다.
	// 이미 묶인 세션(CONNECT 두 번)은 false. 회원 세션이 상한을 넘으면 가장 오래된 세션을 닫는다
	public boolean bind(String sessionId, long memberId, Instant expiresAt) {
		String oldest = null;
		synchronized (memberLock) {
			if (!sessions.containsKey(sessionId) || memberOfSession.putIfAbsent(sessionId, memberId) != null) {
				return false;
			}
			LinkedHashSet<String> ids = sessionsOfMember.computeIfAbsent(memberId, id -> new LinkedHashSet<>());
			ids.add(sessionId);
			if (ids.size() > MAX_SESSIONS_PER_MEMBER) {
				oldest = ids.iterator().next();
			}
		}
		cancel(connectTimers.remove(sessionId));
		long delayMillis = Math.max(0, Duration.between(Instant.now(), expiresAt).toMillis());
		cancel(expiryTimers.put(sessionId,
				scheduler.schedule(() -> close(sessionId, CloseStatus.POLICY_VIOLATION), delayMillis,
						TimeUnit.MILLISECONDS)));
		if (oldest != null) {
			close(oldest, CloseStatus.POLICY_VIOLATION);
		}
		return true;
	}

	// 구독을 기록한다. 같은 구독 id·같은 목적지가 이미 있거나 세션 구독 상한에 닿았으면 false
	public boolean addSubscription(String sessionId, String subscriptionId, String destination) {
		if (!sessions.containsKey(sessionId)) {
			return false;
		}
		Map<String, String> subs = subscriptions.computeIfAbsent(sessionId, id -> new HashMap<>());
		synchronized (subs) {
			if (subs.size() >= MAX_SUBSCRIPTIONS_PER_SESSION || subs.containsKey(subscriptionId)
					|| subs.containsValue(destination)) {
				return false;
			}
			subs.put(subscriptionId, destination);
			return true;
		}
	}

	public void removeSubscription(String sessionId, String subscriptionId) {
		Map<String, String> subs = subscriptions.get(sessionId);
		if (subs != null && subscriptionId != null) {
			synchronized (subs) {
				subs.remove(subscriptionId);
			}
		}
	}

	public void closed(String sessionId) {
		if (sessions.remove(sessionId) != null) {
			openCount.decrementAndGet();
		}
		cancel(connectTimers.remove(sessionId));
		cancel(expiryTimers.remove(sessionId));
		subscriptions.remove(sessionId);
		synchronized (memberLock) {
			Long memberId = memberOfSession.remove(sessionId);
			if (memberId != null) {
				Set<String> ids = sessionsOfMember.get(memberId);
				if (ids != null) {
					ids.remove(sessionId);
					if (ids.isEmpty()) {
						sessionsOfMember.remove(memberId);
					}
				}
			}
		}
	}

	// 그 회원의 세션을 모두 닫는다. 다시 연결하면 구독 권한 검사에서 막힌다
	public void closeMember(long memberId) {
		Set<String> ids;
		synchronized (memberLock) {
			Set<String> current = sessionsOfMember.get(memberId);
			ids = current == null ? Set.of() : Set.copyOf(current);
		}
		for (String sessionId : ids) {
			close(sessionId, CloseStatus.POLICY_VIOLATION);
		}
	}

	public int openSessionCount(long memberId) {
		synchronized (memberLock) {
			Set<String> ids = sessionsOfMember.get(memberId);
			return ids == null ? 0 : ids.size();
		}
	}

	// 서버 전체 열린 연결 수 (비인증 포함)
	public int openSessionCount() {
		return openCount.get();
	}

	@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
	public void onMembershipEnded(TeamMembershipEndedEvent event) {
		for (Long memberId : event.memberIds()) {
			closeMember(memberId);
		}
	}

	private void close(String sessionId, CloseStatus status) {
		WebSocketSession session = sessions.get(sessionId);
		if (session == null) {
			return;
		}
		try {
			session.close(status);
		} catch (IOException | RuntimeException e) {
			log.debug("채팅 세션을 닫지 못했어요. (sessionId={})", sessionId, e);
		} finally {
			closed(sessionId);
		}
	}

	private static void cancel(ScheduledFuture<?> timer) {
		if (timer != null) {
			timer.cancel(false);
		}
	}

	@PreDestroy
	void shutdown() {
		scheduler.shutdownNow();
	}

}
