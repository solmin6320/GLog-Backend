package com.jandilog.chat.realtime;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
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

import com.jandilog.team.service.TeamMembershipEndedEvent;

import jakarta.annotation.PreDestroy;

// 열린 채팅 웹소켓 세션을 회원별로 들고 있다가 닫는다: 토큰 만료 시각, 팀 탈퇴·추방·팀 삭제 (DB명세서 4-7)
@Component
public class ChatSessionRegistry {

	private static final Logger log = LoggerFactory.getLogger(ChatSessionRegistry.class);

	private final Map<String, WebSocketSession> sessions = new ConcurrentHashMap<>();
	private final Map<String, Long> memberOfSession = new ConcurrentHashMap<>();
	private final Map<Long, Set<String>> sessionsOfMember = new ConcurrentHashMap<>();
	private final Map<String, ScheduledFuture<?>> expiryTimers = new ConcurrentHashMap<>();
	private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
		Thread thread = new Thread(runnable, "chat-session-expiry");
		thread.setDaemon(true);
		return thread;
	});

	public void opened(WebSocketSession session) {
		sessions.put(session.getId(), session);
	}

	// CONNECT 인증이 끝난 세션을 회원에 묶고 토큰 만료 시각에 닫도록 걸어 둔다
	public void bind(String sessionId, long memberId, Instant expiresAt) {
		memberOfSession.put(sessionId, memberId);
		sessionsOfMember.computeIfAbsent(memberId, id -> ConcurrentHashMap.newKeySet()).add(sessionId);
		long delayMillis = Math.max(0, Duration.between(Instant.now(), expiresAt).toMillis());
		ScheduledFuture<?> previous = expiryTimers.put(sessionId,
				scheduler.schedule(() -> close(sessionId), delayMillis, TimeUnit.MILLISECONDS));
		if (previous != null) {
			previous.cancel(false);
		}
	}

	public void closed(String sessionId) {
		sessions.remove(sessionId);
		ScheduledFuture<?> timer = expiryTimers.remove(sessionId);
		if (timer != null) {
			timer.cancel(false);
		}
		Long memberId = memberOfSession.remove(sessionId);
		if (memberId != null) {
			sessionsOfMember.computeIfPresent(memberId, (id, ids) -> {
				ids.remove(sessionId);
				return ids.isEmpty() ? null : ids;
			});
		}
	}

	// 그 회원의 세션을 모두 닫는다. 다시 연결하면 구독 권한 검사에서 막힌다
	public void closeMember(long memberId) {
		Set<String> ids = sessionsOfMember.get(memberId);
		if (ids != null) {
			for (String sessionId : Set.copyOf(ids)) {
				close(sessionId);
			}
		}
	}

	public int openSessionCount(long memberId) {
		Set<String> ids = sessionsOfMember.get(memberId);
		return ids == null ? 0 : ids.size();
	}

	@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
	public void onMembershipEnded(TeamMembershipEndedEvent event) {
		for (Long memberId : event.memberIds()) {
			closeMember(memberId);
		}
	}

	private void close(String sessionId) {
		WebSocketSession session = sessions.get(sessionId);
		if (session == null) {
			return;
		}
		try {
			session.close(CloseStatus.POLICY_VIOLATION);
		} catch (IOException | RuntimeException e) {
			log.debug("채팅 세션을 닫지 못했어요. (sessionId={})", sessionId, e);
		} finally {
			closed(sessionId);
		}
	}

	@PreDestroy
	void shutdown() {
		scheduler.shutdownNow();
	}

}
