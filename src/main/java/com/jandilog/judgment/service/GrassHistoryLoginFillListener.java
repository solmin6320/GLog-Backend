package com.jandilog.judgment.service;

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

import com.jandilog.member.service.GrassHistoryFillRequestedEvent;

import jakarta.annotation.PreDestroy;

// 로그인이 커밋되면 프로필 잔디 전체 이력 캐시가 없는(ABSENT) 회원만 별도 스레드 하나에서 채운다 (2026-12-12 사용자 결정).
// 새 회원이 다음 새벽 6시 갱신까지 2주 잔디만 보이던 것을 막는다. 로그인 응답을 늦추지 않고,
// 같은 회원이 도는 동안 들어온 로그인은 건너뛴다. 실패하면 새벽 갱신이 이어서 채운다
@Component
public class GrassHistoryLoginFillListener {

	private static final Logger log = LoggerFactory.getLogger(GrassHistoryLoginFillListener.class);

	private final GrassHistoryCacheService historyCacheService;
	private final Set<Long> running = ConcurrentHashMap.newKeySet();
	private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
		Thread thread = new Thread(runnable, "grass-history-login-fill");
		thread.setDaemon(true);
		return thread;
	});

	public GrassHistoryLoginFillListener(GrassHistoryCacheService historyCacheService) {
		this.historyCacheService = historyCacheService;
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
			// Redis를 읽지 못하면(UNREADABLE) 채우지 않는다
			if (historyCacheService.state(memberId) == GrassCacheState.ABSENT) {
				historyCacheService.refresh(memberId, event.githubId(), event.githubLogin());
				log.info("로그인 때 잔디 전체 이력을 채웠어요 memberId={}", memberId);
			}
		}
		catch (GrassFetchException e) {
			log.warn("로그인 잔디 전체 이력 채우기 실패 memberId={} reason={}", memberId, e.failureKey());
		}
		catch (RuntimeException e) {
			log.warn("로그인 잔디 전체 이력 채우기 실패 memberId={} type={}", memberId, e.getClass().getSimpleName());
		}
		finally {
			running.remove(memberId);
		}
	}

	@PreDestroy
	public void stop() {
		executor.shutdownNow();
	}

}
