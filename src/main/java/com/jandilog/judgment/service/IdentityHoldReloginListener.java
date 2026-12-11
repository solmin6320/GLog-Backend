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

import com.jandilog.member.service.MemberLoggedInEvent;

import jakarta.annotation.PreDestroy;

// 로그인이 커밋되면 아이디 불일치 보류 재판정을 별도 스레드 하나에서 돌린다. 로그인 응답을 늦추지 않는다 (Q-S06).
// 같은 회원의 재판정이 도는 동안 들어온 로그인은 건너뛴다(그 실행이 이미 갱신된 아이디로 조회한다).
// 데몬 스레드라 JVM 종료를 막지 않고, 빈이 닫힐 때 중단 신호를 보낸다
@Component
public class IdentityHoldReloginListener {

	private static final Logger log = LoggerFactory.getLogger(IdentityHoldReloginListener.class);

	private final IdentityHoldRejudgeService rejudgeService;
	private final Set<Long> running = ConcurrentHashMap.newKeySet();
	private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
		Thread thread = new Thread(runnable, "identity-hold-relogin");
		thread.setDaemon(true);
		return thread;
	});

	public IdentityHoldReloginListener(IdentityHoldRejudgeService rejudgeService) {
		this.rejudgeService = rejudgeService;
	}

	@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
	public void onLogin(MemberLoggedInEvent event) {
		submit(event.memberId());
	}

	// 재판정을 맡겼으면 true. 같은 회원이 이미 대기·실행 중이면 false
	boolean submit(long memberId) {
		if (!running.add(memberId)) {
			return false;
		}
		try {
			executor.execute(() -> run(memberId));
			return true;
		}
		catch (RejectedExecutionException e) {
			running.remove(memberId);
			log.warn("종료 중이라 재로그인 재판정을 맡기지 못했어요 memberId={}", memberId);
			return false;
		}
	}

	private void run(long memberId) {
		try {
			rejudgeService.rejudge(memberId);
		}
		catch (RuntimeException e) {
			// 보류는 그대로 남고 다음 로그인이나 관리자 재시도가 다시 돈다
			log.error("재로그인 재판정이 실패했어요 memberId={}", memberId, e);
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
