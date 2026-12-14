package com.jandilog.profile.github;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.jandilog.judgment.service.GrassAutoRefreshService;
import com.jandilog.judgment.service.GrassCacheState;
import com.jandilog.judgment.service.GrassFetchException;
import com.jandilog.member.domain.Member;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.profile.dto.ProfileView;

import jakarta.annotation.PreDestroy;

// 프로필 GitHub 공개 정보 (Profile.github, 2026-12-12 사용자 결정·2026-12-14 PM 결정).
// 캐시를 읽고, 캐시가 확실히 없으면(ABSENT) 본인·타인 상관없이 그 자리에서 한 번 부른다.
// 서버 전체 동시 2개, 실패 뒤 10분 쉼, 잔디 자동 갱신과 같은 시간당 예산에서 GraphQL 2번을 잡는다.
// 응답은 5초까지만 기다리고 넘으면 NOT_LOADED로 답한다(조회는 뒤에서 마저 끝나 캐시에 남는다)
@Service
public class GitHubProfileService {

	private static final Logger log = LoggerFactory.getLogger(GitHubProfileService.class);

	// 회원 한 번 조회의 GraphQL 호출 수(레포·고정 레포 1 + Projects 1). REST 조직 조회는 따로 센다(GitHub REST 한도)
	public static final int GRAPHQL_CALLS = 2;
	static final Duration VIEW_WAIT = Duration.ofSeconds(5);
	static final int VIEW_THREADS = 2;

	private final GitHubProfileCacheService cacheService;
	private final MemberRepository memberRepository;
	private final GrassAutoRefreshService callBudget;
	private final ExecutorService executor;
	private final Duration viewWait;
	private final Set<Long> running = ConcurrentHashMap.newKeySet();

	@Autowired
	public GitHubProfileService(GitHubProfileCacheService cacheService, MemberRepository memberRepository,
			GrassAutoRefreshService callBudget) {
		this(cacheService, memberRepository, callBudget, newExecutor(), VIEW_WAIT);
	}

	GitHubProfileService(GitHubProfileCacheService cacheService, MemberRepository memberRepository,
			GrassAutoRefreshService callBudget, ExecutorService executor, Duration viewWait) {
		this.cacheService = cacheService;
		this.memberRepository = memberRepository;
		this.callBudget = callBudget;
		this.executor = executor;
		this.viewWait = viewWait;
	}

	// 데몬 스레드 2개, 대기열 없음. 둘 다 바쁘면 거절한다(동시 2개)
	static ExecutorService newExecutor() {
		AtomicInteger sequence = new AtomicInteger();
		return new ThreadPoolExecutor(VIEW_THREADS, VIEW_THREADS, 0L, TimeUnit.MILLISECONDS, new SynchronousQueue<>(),
				runnable -> {
					Thread thread = new Thread(runnable, "github-profile-view-" + sequence.incrementAndGet());
					thread.setDaemon(true);
					return thread;
				}, new ThreadPoolExecutor.AbortPolicy());
	}

	public ProfileGitHub view(ProfileView profile) {
		long memberId = profile.id();
		String githubLogin = profile.githubLogin();
		GitHubProfileCacheService.Lookup lookup = cacheService.lookup(memberId);
		GitHubProfileSnapshot snapshot = lookup.snapshot();
		if (lookup.state() == GrassCacheState.ABSENT) {
			snapshot = fillForView(memberId, githubLogin);
		}
		if (cacheService.identityMismatch(memberId, githubLogin)) {
			return snapshot == null ? ProfileGitHub.notLoaded(ProfileGitHubStatus.IDENTITY_MISMATCH)
					: ProfileGitHub.of(ProfileGitHubStatus.IDENTITY_MISMATCH, snapshot);
		}
		return snapshot == null ? ProfileGitHub.notLoaded(ProfileGitHubStatus.NOT_LOADED)
				: ProfileGitHub.of(ProfileGitHubStatus.OK, snapshot);
	}

	// 불러오면 그 값, 못 부르거나 실패·시간 초과면 null
	private GitHubProfileSnapshot fillForView(long memberId, String githubLogin) {
		if (cacheService.inCooldown(memberId, githubLogin) || !running.add(memberId)) {
			return null;
		}
		if (!callBudget.reserveCalls(GRAPHQL_CALLS)) {
			running.remove(memberId);
			log.info("시간당 GitHub 호출 상한이라 프로필 GitHub 정보 조회를 건너뛰었어요 memberId={}", memberId);
			return null;
		}
		Future<GitHubProfileSnapshot> future;
		try {
			future = executor.submit(() -> {
				try {
					return refreshActive(memberId);
				}
				finally {
					running.remove(memberId);
				}
			});
		}
		catch (RejectedExecutionException e) {
			running.remove(memberId);
			callBudget.releaseCalls(GRAPHQL_CALLS);
			return null;
		}
		try {
			return future.get(viewWait.toMillis(), TimeUnit.MILLISECONDS);
		}
		catch (TimeoutException e) {
			log.info("프로필 GitHub 정보 조회가 {}초를 넘어 먼저 응답했어요 memberId={}", viewWait.toSeconds(), memberId);
			return null;
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return null;
		}
		catch (ExecutionException e) {
			Throwable cause = e.getCause();
			String reason = cause instanceof GrassFetchException fetch ? fetch.failureKey()
					: cause == null ? "unknown" : cause.getClass().getSimpleName();
			log.warn("프로필 GitHub 정보 조회 실패 memberId={} reason={}", memberId, reason);
			return null;
		}
	}

	// 활성 회원만 부른다. 숫자 id는 DB 값으로 확인한다
	private GitHubProfileSnapshot refreshActive(long memberId) {
		Member member = memberRepository.findById(memberId)
				.filter(found -> found.getStatus() == MemberStatus.ACTIVE)
				.orElse(null);
		if (member == null) {
			return null;
		}
		return cacheService.refresh(memberId, member.getGithubId(), member.getGithubLogin());
	}

	@PreDestroy
	public void stop() {
		executor.shutdownNow();
	}

}
