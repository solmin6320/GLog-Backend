package com.jandilog.judgment.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import com.jandilog.judgment.dto.GrassSnapshot;
import com.jandilog.member.service.GrassHistoryFillRequestedEvent;

import jakarta.annotation.PreDestroy;

// 로그인이 커밋되면 프로필 잔디 전체 이력 캐시가 없는(ABSENT) 회원만 별도 스레드 하나에서 채운다 (2026-12-12 사용자 결정).
// 새 회원이 다음 새벽 6시 갱신까지 2주 잔디만 보이던 것을 막는다. 로그인 응답을 늦추지 않고,
// 같은 회원이 도는 동안 들어온 로그인은 건너뛴다. 실패하면 새벽 갱신이 이어서 채운다.
// 서버 전체 시간당 GitHub 예산에서 1을 잡고(바닥이면 건너뜀), 성공하면 나머지 연도 호출 수를 더한다.
// 실패한 회원은 10분 동안 다시 부르지 않는다 (보안 2 A-04)
@Component
public class GrassHistoryLoginFillListener {

	private static final Logger log = LoggerFactory.getLogger(GrassHistoryLoginFillListener.class);

	static final Duration FAILURE_COOLDOWN = Duration.ofMinutes(10);
	// 실패 기록 상한. 넘으면 10분이 지난 항목부터 지운다
	static final int MAX_FAILURE_ENTRIES = 10_000;

	private final GrassHistoryCacheService historyCacheService;
	private final GrassAutoRefreshService callBudget;
	private final Clock clock;
	private final Set<Long> running = ConcurrentHashMap.newKeySet();
	private final Map<Long, Instant> failedAt = new ConcurrentHashMap<>();
	private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
		Thread thread = new Thread(runnable, "grass-history-login-fill");
		thread.setDaemon(true);
		return thread;
	});

	public GrassHistoryLoginFillListener(GrassHistoryCacheService historyCacheService,
			GrassAutoRefreshService callBudget, Clock clock) {
		this.historyCacheService = historyCacheService;
		this.callBudget = callBudget;
		this.clock = clock;
	}

	@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
	public void onLogin(GrassHistoryFillRequestedEvent event) {
		submit(event);
	}

	// 채우기를 맡겼으면 true. 같은 회원이 이미 대기·실행 중이면 false
	boolean submit(GrassHistoryFillRequestedEvent event) {
		long memberId = event.memberId();
		if (!running.add(memberId)) {
			return false;
		}
		try {
			executor.execute(() -> run(event));
			return true;
		}
		catch (RejectedExecutionException e) {
			running.remove(memberId);
			log.warn("종료 중이라 로그인 잔디 전체 이력 채우기를 맡기지 못했어요 memberId={}", memberId);
			return false;
		}
	}

	private void run(GrassHistoryFillRequestedEvent event) {
		long memberId = event.memberId();
		try {
			// 실패 뒤 10분 안이거나 Redis를 읽지 못하면(UNREADABLE) 채우지 않는다
			if (inFailureCooldown(memberId) || historyCacheService.state(memberId) != GrassCacheState.ABSENT) {
				return;
			}
			if (!callBudget.reserveCall()) {
				log.info("시간당 GitHub 호출 상한이라 로그인 잔디 전체 이력 채우기를 건너뛰었어요 memberId={}", memberId);
				return;
			}
			fill(event);
		}
		catch (RuntimeException e) {
			log.warn("로그인 잔디 전체 이력 채우기 실패 memberId={} type={}", memberId, e.getClass().getSimpleName());
		}
		finally {
			running.remove(memberId);
		}
	}

	// 실패는 호출 수를 알 수 없어 잡은 1만 센다
	private void fill(GrassHistoryFillRequestedEvent event) {
		long memberId = event.memberId();
		GrassSnapshot snapshot;
		try {
			snapshot = historyCacheService.refresh(memberId, event.githubId(), event.githubLogin());
		}
		catch (GrassFetchException e) {
			markFailed(memberId);
			log.warn("로그인 잔디 전체 이력 채우기 실패 memberId={} reason={}", memberId, e.failureKey());
			return;
		}
		catch (RuntimeException e) {
			markFailed(memberId);
			log.warn("로그인 잔디 전체 이력 채우기 실패 memberId={} type={}", memberId, e.getClass().getSimpleName());
			return;
		}
		failedAt.remove(memberId);
		callBudget.chargeCalls(yearCalls(snapshot.from(), snapshot.to()));
		log.info("로그인 때 잔디 전체 이력을 채웠어요 memberId={}", memberId);
	}

	// 가입일 조회 1번은 잡았고, 가입 연도부터 마지막 연도까지 연도마다 1번
	static int yearCalls(LocalDate from, LocalDate to) {
		return Math.max(0, to.getYear() - from.getYear() + 1);
	}

	private boolean inFailureCooldown(long memberId) {
		Instant failed = failedAt.get(memberId);
		if (failed == null) {
			return false;
		}
		if (clock.instant().isBefore(failed.plus(FAILURE_COOLDOWN))) {
			return true;
		}
		failedAt.remove(memberId, failed);
		return false;
	}

	private void markFailed(long memberId) {
		Instant now = clock.instant();
		if (failedAt.size() >= MAX_FAILURE_ENTRIES && !failedAt.containsKey(memberId)) {
			Instant expiredBefore = now.minus(FAILURE_COOLDOWN);
			failedAt.values().removeIf(at -> !at.isAfter(expiredBefore));
		}
		failedAt.put(memberId, now);
	}

	@PreDestroy
	public void stop() {
		executor.shutdownNow();
	}

}
