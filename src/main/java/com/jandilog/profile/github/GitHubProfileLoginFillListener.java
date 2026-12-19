package com.jandilog.profile.github;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import com.jandilog.judgment.service.GrassAutoRefreshService;
import com.jandilog.judgment.service.GrassCacheState;
import com.jandilog.judgment.service.GrassFetchException;
import com.jandilog.judgment.service.GrassMondayFreeze;
import com.jandilog.member.domain.Member;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.member.service.GrassHistoryFillRequestedEvent;

import jakarta.annotation.PreDestroy;

// 로그인이 커밋되면 프로필 GitHub 정보 캐시가 없는(ABSENT) 활성 회원만 별도 스레드 하나에서 채운다 (2026-12-14 PM 결정).
// 잔디 전체 이력 로그인 채우기와 같은 이벤트를 받는다. 같은 회원이 도는 동안 들어온 로그인은 건너뛰고,
// 실패 뒤 10분은 부르지 않으며, 잔디 자동 갱신과 같은 시간당 예산에서 GraphQL 2번을 잡는다(모자라면 건너뜀).
// 월요일 00:00~판정 시각 + 40분에는 부르지 않는다(보안 2 L-2)
@Component
public class GitHubProfileLoginFillListener {

	private static final Logger log = LoggerFactory.getLogger(GitHubProfileLoginFillListener.class);

	private final GitHubProfileCacheService cacheService;
	private final MemberRepository memberRepository;
	private final GrassAutoRefreshService callBudget;
	private final GrassMondayFreeze mondayFreeze;
	private final Set<Long> running = ConcurrentHashMap.newKeySet();
	private final ExecutorService executor;

	@Autowired
	public GitHubProfileLoginFillListener(GitHubProfileCacheService cacheService, MemberRepository memberRepository,
			GrassAutoRefreshService callBudget, GrassMondayFreeze mondayFreeze) {
		this(cacheService, memberRepository, callBudget, mondayFreeze, Executors.newSingleThreadExecutor(runnable -> {
			Thread thread = new Thread(runnable, "github-profile-login-fill");
			thread.setDaemon(true);
			return thread;
		}));
	}

	GitHubProfileLoginFillListener(GitHubProfileCacheService cacheService, MemberRepository memberRepository,
			GrassAutoRefreshService callBudget, GrassMondayFreeze mondayFreeze, ExecutorService executor) {
		this.cacheService = cacheService;
		this.memberRepository = memberRepository;
		this.callBudget = callBudget;
		this.mondayFreeze = mondayFreeze;
		this.executor = executor;
	}

	@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
	public void onLogin(GrassHistoryFillRequestedEvent event) {
		submit(event.memberId());
	}

	// 채우기를 맡겼으면 true. 같은 회원이 이미 대기·실행 중이면 false
	boolean submit(long memberId) {
		if (mondayFreeze.active() || !running.add(memberId)) {
			return false;
		}
		try {
			executor.execute(() -> run(memberId));
			return true;
		}
		catch (RejectedExecutionException e) {
			running.remove(memberId);
			log.warn("종료 중이라 로그인 GitHub 프로필 채우기를 맡기지 못했어요 memberId={}", memberId);
			return false;
		}
	}

	private void run(long memberId) {
		try {
			fill(memberId);
		}
		catch (GrassFetchException e) {
			log.warn("로그인 GitHub 프로필 채우기 실패 memberId={} reason={}", memberId, e.failureKey());
		}
		catch (RuntimeException e) {
			log.warn("로그인 GitHub 프로필 채우기 실패 memberId={} type={}", memberId, e.getClass().getSimpleName());
		}
		finally {
			running.remove(memberId);
		}
	}

	private void fill(long memberId) {
		if (mondayFreeze.active()) {
			return;
		}
		// 활성 회원만. 숫자 id·아이디는 커밋된 DB 값을 쓴다
		Member member = memberRepository.findById(memberId)
				.filter(found -> found.getStatus() == MemberStatus.ACTIVE)
				.orElse(null);
		if (member == null || cacheService.inCooldown(memberId, member.getGithubLogin())
				|| cacheService.lookup(memberId).state() != GrassCacheState.ABSENT) {
			return;
		}
		if (!callBudget.reserveCalls(GitHubProfileService.GRAPHQL_CALLS)) {
			log.info("시간당 GitHub 호출 상한이라 로그인 GitHub 프로필 채우기를 건너뛰었어요 memberId={}", memberId);
			return;
		}
		cacheService.refresh(memberId, member.getGithubId(), member.getGithubLogin());
		log.info("로그인 때 GitHub 프로필 정보를 채웠어요 memberId={}", memberId);
	}

	@PreDestroy
	public void stop() {
		executor.shutdownNow();
	}

}
