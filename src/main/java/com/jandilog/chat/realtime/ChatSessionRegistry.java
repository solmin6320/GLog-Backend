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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

import com.jandilog.member.service.MemberSuspendedEvent;
import com.jandilog.team.service.TeamMembershipEndedEvent;

import jakarta.annotation.PreDestroy;

// 열린 채팅 웹소켓 세션을 회원별로 들고 있다가 닫는다: 토큰 만료 시각, 팀 탈퇴·추방·팀 삭제 (DB명세서 4-7), 이용 정지.
// 동시 연결 상한(기능명세서 12장 '실시간 연결 상한'): 서버 전체 2000개(비인증 포함, 넘으면 새 연결 거부),
// CONNECT 전 연결은 서버 전체 200개(차면 가장 오래된 CONNECT 전 연결을 1013으로 닫고 받음, S2-C15·C-19),
// 접속 IP당 200개(CONNECT 전후 모두, 2026-12-31 사용자 결정), 그중 CONNECT 전은 20개(C-14·S2-C15),
// 회원당 10개(넘으면 가장 오래된 세션을 닫음), CONNECT 없는 연결은 10초 뒤 닫음.
// 세션당 구독은 60개까지, SUBSCRIBE는 세션당 1분에 200번까지 (C-15·S2-C16)
@Component
public class ChatSessionRegistry {

	private static final Logger log = LoggerFactory.getLogger(ChatSessionRegistry.class);

	static final int MAX_SESSIONS = 2000;
	static final int MAX_SESSIONS_PER_MEMBER = 10;
	static final int MAX_UNAUTHENTICATED_SESSIONS = 200;
	// 로그인한 탭마다 하나씩 연결한다. 한 공용 와이파이의 수십 명이 탭을 여러 개 열어도 남는 값
	static final int MAX_SESSIONS_PER_IP = 200;
	static final int MAX_UNAUTHENTICATED_SESSIONS_PER_IP = 20;
	static final Duration CONNECT_DEADLINE = Duration.ofSeconds(10);
	// 한 팀의 채널 전부(50) + 팀 채널 소식(1) + 개인 알림 큐(1) = 52, 팀을 바꿀 때 겹치는 몫을 더해 60
	static final int MAX_SUBSCRIPTIONS_PER_SESSION = 60;
	// 연결 직후 52개 + 50채널 팀으로 두 번 바꾸기(해제·구독 52번씩) = 156번을 1분 안에 해도 남는 값.
	// 구독마다 권한 검사(DB) 1번이라 회원 1명(세션 10개)의 DB 조회를 초당 약 33번으로 묶는다
	static final int MAX_SUBSCRIBES_PER_WINDOW = 200;
	static final Duration SUBSCRIBE_WINDOW = Duration.ofMinutes(1);

	private final Map<String, WebSocketSession> sessions = new ConcurrentHashMap<>();
	// 아래 수·CONNECT 전 세션·세션별 IP는 countLock으로 지킨다
	private int openCount;
	// CONNECT 전 세션, 열린 순서(오래된 것부터)
	private final LinkedHashSet<String> unauthenticated = new LinkedHashSet<>();
	private final Map<String, Integer> countOfIp = new HashMap<>();
	private final Map<String, Integer> unauthenticatedOfIp = new HashMap<>();
	private final Map<String, String> ipOfSession = new HashMap<>();
	private final Object countLock = new Object();
	private final Map<String, Long> memberOfSession = new ConcurrentHashMap<>();
	// 닫는 중인 세션. 같은 세션을 두 번 닫지 않게 한다
	private final Set<String> closing = ConcurrentHashMap.newKeySet();
	// 회원별 세션, 묶인 순서(오래된 것부터). memberLock으로 지킨다
	private final Map<Long, LinkedHashSet<String>> sessionsOfMember = new HashMap<>();
	private final Object memberLock = new Object();
	// 세션별 구독 기록. 기록 객체 자체로 동기화한다
	private final Map<String, Subscriptions> subscriptions = new ConcurrentHashMap<>();
	private final Map<String, ScheduledFuture<?>> connectTimers = new ConcurrentHashMap<>();
	private final Map<String, ScheduledFuture<?>> expiryTimers = new ConcurrentHashMap<>();
	private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
		Thread thread = new Thread(runnable, "chat-session-expiry");
		thread.setDaemon(true);
		return thread;
	});

	// 새 연결을 받을 자리가 있는가 (핸드셰이크 전 빠른 거부용). 정확한 상한은 opened에서 다시 센다.
	// 서버 전체의 CONNECT 전 몫은 차도 가장 오래된 것을 닫고 받으므로 보지 않는다
	public boolean canAccept(String clientIp) {
		synchronized (countLock) {
			return hasRoom(clientIp);
		}
	}

	private boolean hasRoom(String clientIp) {
		return openCount < MAX_SESSIONS && countOfIp.getOrDefault(clientIp, 0) < MAX_SESSIONS_PER_IP
				&& unauthenticatedOfIp.getOrDefault(clientIp, 0) < MAX_UNAUTHENTICATED_SESSIONS_PER_IP;
	}

	// 새 연결을 센다. 서버 전체·IP당 상한을 넘으면 세지 않고 false.
	// CONNECT 전 몫이 찼으면 가장 오래된 CONNECT 전 연결을 몫에서 빼고 닫는다. 받은 연결은 CONNECT 마감 타이머를 건다
	public boolean opened(WebSocketSession session, String clientIp) {
		String sessionId = session.getId();
		String evicted = null;
		synchronized (countLock) {
			if (!hasRoom(clientIp)) {
				return false;
			}
			if (unauthenticated.size() >= MAX_UNAUTHENTICATED_SESSIONS) {
				evicted = unauthenticated.iterator().next();
				leaveUnauthenticated(evicted);
			}
			openCount++;
			unauthenticated.add(sessionId);
			countOfIp.merge(clientIp, 1, Integer::sum);
			unauthenticatedOfIp.merge(clientIp, 1, Integer::sum);
			ipOfSession.put(sessionId, clientIp);
			sessions.put(sessionId, session);
		}
		connectTimers.put(sessionId, scheduler.schedule(() -> {
			if (!memberOfSession.containsKey(sessionId)) {
				close(sessionId, CloseStatus.POLICY_VIOLATION);
			}
		}, CONNECT_DEADLINE.toMillis(), TimeUnit.MILLISECONDS));
		if (evicted != null) {
			cancel(connectTimers.remove(evicted));
			close(evicted, CloseStatus.SERVICE_OVERLOAD);
		}
		return true;
	}

	// CONNECT 인증이 끝난 세션을 회원에 묶고 토큰 만료 시각에 닫도록 걸어 둔다.
	// 이미 묶인 세션(CONNECT 두 번)은 false. 회원 세션이 상한을 넘으면 가장 오래된 세션을 닫는다
	public boolean bind(String sessionId, long memberId, Instant expiresAt) {
		String oldest = null;
		synchronized (memberLock) {
			// CONNECT 전 몫에서 빼기·묶기를 opened·closed와 같은 잠금 안에서 한 번에 한다.
			// 닫힌 세션, 이미 묶인 세션, 몫에서 밀려나 닫히는 세션은 몫에 없으므로 묶지 않는다
			synchronized (countLock) {
				if (!leaveUnauthenticated(sessionId)) {
					return false;
				}
				memberOfSession.put(sessionId, memberId);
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

	// 구독을 기록한다. 같은 구독 id·같은 목적지가 이미 있거나, 세션 구독 상한에 닿았거나, SUBSCRIBE 빈도를 넘으면 false
	public boolean addSubscription(String sessionId, String subscriptionId, String destination) {
		if (!sessions.containsKey(sessionId)) {
			return false;
		}
		Subscriptions subs = subscriptions.computeIfAbsent(sessionId, id -> new Subscriptions());
		synchronized (subs) {
			long now = System.nanoTime();
			if (subs.windowCount == 0 || now - subs.windowStart >= SUBSCRIBE_WINDOW.toNanos()) {
				subs.windowStart = now;
				subs.windowCount = 0;
			}
			if (++subs.windowCount > MAX_SUBSCRIBES_PER_WINDOW) {
				return false;
			}
			if (subs.byId.size() >= MAX_SUBSCRIPTIONS_PER_SESSION || subs.byId.containsKey(subscriptionId)
					|| subs.byId.containsValue(destination)) {
				return false;
			}
			subs.byId.put(subscriptionId, destination);
			return true;
		}
	}

	public void removeSubscription(String sessionId, String subscriptionId) {
		Subscriptions subs = subscriptions.get(sessionId);
		if (subs != null && subscriptionId != null) {
			synchronized (subs) {
				subs.byId.remove(subscriptionId);
			}
		}
	}

	public void closed(String sessionId) {
		synchronized (countLock) {
			if (sessions.remove(sessionId) != null) {
				openCount--;
				leaveUnauthenticated(sessionId);
				decrease(countOfIp, ipOfSession.remove(sessionId));
			}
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

	// CONNECT 전 몫(서버 전체·IP당)에서 뺀다. 몫에 없던 세션이면 false. countLock 안에서 부른다
	private boolean leaveUnauthenticated(String sessionId) {
		if (!unauthenticated.remove(sessionId)) {
			return false;
		}
		decrease(unauthenticatedOfIp, ipOfSession.get(sessionId));
		return true;
	}

	private static void decrease(Map<String, Integer> counts, String ip) {
		if (ip != null) {
			counts.computeIfPresent(ip, (key, count) -> count > 1 ? count - 1 : null);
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
		synchronized (countLock) {
			return openCount;
		}
	}

	// CONNECT 전 연결 수
	public int unauthenticatedSessionCount() {
		synchronized (countLock) {
			return unauthenticated.size();
		}
	}

	// 그 IP의 열린 연결 수
	public int openSessionCountOfIp(String clientIp) {
		synchronized (countLock) {
			return countOfIp.getOrDefault(clientIp, 0);
		}
	}

	@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
	public void onMembershipEnded(TeamMembershipEndedEvent event) {
		for (Long memberId : event.memberIds()) {
			closeMember(memberId);
		}
	}

	// 이용 정지가 커밋되면 그 회원의 연결을 모두 닫는다. 다시 연결하면 CONNECT 검사에서 막힌다
	@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
	public void onMemberSuspended(MemberSuspendedEvent event) {
		closeMember(event.memberId());
	}

	// 닫는 중이면 그냥 돌아가고, 맡은 뒤에 아직 열려 있을 때만 닫는다 (한 세션은 한 번만 닫힘)
	private void close(String sessionId, CloseStatus status) {
		if (!closing.add(sessionId)) {
			return;
		}
		try {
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
		} finally {
			closing.remove(sessionId);
		}
	}

	private static void cancel(ScheduledFuture<?> timer) {
		if (timer != null) {
			timer.cancel(false);
		}
	}

	private static final class Subscriptions {

		private final Map<String, String> byId = new HashMap<>();
		private long windowStart;
		private int windowCount;

	}

	@PreDestroy
	void shutdown() {
		scheduler.shutdownNow();
	}

}
