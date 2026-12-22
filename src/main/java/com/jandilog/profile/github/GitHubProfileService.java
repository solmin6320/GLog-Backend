package com.jandilog.profile.github;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import com.jandilog.judgment.service.GrassAutoRefreshService;
import com.jandilog.judgment.service.GrassCacheState;
import com.jandilog.judgment.service.GrassFetchException;
import com.jandilog.judgment.service.GrassManuallyRefreshedEvent;
import com.jandilog.judgment.service.GrassMondayFreeze;
import com.jandilog.member.domain.Member;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.profile.dto.ProfileView;

import jakarta.annotation.PreDestroy;

// 프로필 GitHub 공개 정보 (Profile.github, 2026-12-12 사용자 결정·2026-12-14 PM 결정).
// 캐시만 읽는다. 캐시가 확실히 없으면(ABSENT) 본인·타인 상관없이 NOT_LOADED로 바로 답하고 뒤에서 한 번 채운다
// (2026-12-14 PM 결정, 잔디 화면 채우기와 같은 방식). 다음에 열면 보인다.
// 서버 전체 동시 2개, 실패 뒤 10분 쉼, 잔디 자동 갱신과 같은 시간당 예산에서 GraphQL 2번을 잡는다.
// 잔디 [새로고침]이 성공하면 본인 것을 뒤에서 다시 불러온다(간격은 새로고침의 10분 하나로 보고 실패 쉼은 보지 않는다).
// 월요일 00:00~판정 시각 + 40분에는 판정용 잔디처럼 부르지 않는다(보안 2 L-2)
@Service
public class GitHubProfileService {

	private static final Logger log = LoggerFactory.getLogger(GitHubProfileService.class);

	// 회원 한 번 조회의 GraphQL 호출 수(레포·고정 레포 1 + Projects 1). REST 조직 조회는 따로 센다(GitHub REST 한도)
	public static final int GRAPHQL_CALLS = 2;
	static final int VIEW_THREADS = 2;

	private final GitHubProfileCacheService cacheService;
	private final MemberRepository memberRepository;
	private final GrassAutoRefreshService callBudget;
	private final GrassMondayFreeze mondayFreeze;
	private final ExecutorService executor;
	private final Set<Long> running = ConcurrentHashMap.newKeySet();

	@Autowired
	public GitHubProfileService(GitHubProfileCacheService cacheService, MemberRepository memberRepository,
			GrassAutoRefreshService callBudget, GrassMondayFreeze mondayFreeze) {
		this(cacheService, memberRepository, callBudget, mondayFreeze, newExecutor());
	}

	GitHubProfileService(GitHubProfileCacheService cacheService, MemberRepository memberRepository,
			GrassAutoRefreshService callBudget, GrassMondayFreeze mondayFreeze, ExecutorService executor) {
		this.cacheService = cacheService;
		this.memberRepository = memberRepository;
		this.callBudget = callBudget;
		this.mondayFreeze = mondayFreeze;
		this.executor = executor;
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
			offerFill(memberId, githubLogin);
		}
		if (cacheService.identityMismatch(memberId, githubLogin)) {
			return snapshot == null ? ProfileGitHub.notLoaded(ProfileGitHubStatus.IDENTITY_MISMATCH)
					: ProfileGitHub.of(ProfileGitHubStatus.IDENTITY_MISMATCH, snapshot);
		}
		return snapshot == null ? ProfileGitHub.notLoaded(ProfileGitHubStatus.NOT_LOADED)
				: ProfileGitHub.of(ProfileGitHubStatus.OK, snapshot);
	}

	// 뒤에서 채우기를 맡겼으면 true. 쉬는 중·같은 회원이 도는 중·예산 없음·두 스레드가 모두 바쁘면 맡기지 않는다
	boolean offerFill(long memberId, String githubLogin) {
		if (cacheService.inCooldown(memberId, githubLogin)) {
			return false;
		}
		return submit(memberId);
	}

	// 잔디 [새로고침] 성공 뒤. 응답 시간을 늘리지 않게 기다리지 않는다. 실패하면 이전 캐시를 그대로 둔다
	@EventListener
	public void onGrassManuallyRefreshed(GrassManuallyRefreshedEvent event) {
		submit(event.memberId());
	}

	private boolean submit(long memberId) {
		if (mondayFreeze.active() || !running.add(memberId)) {
			return false;
		}
		if (!callBudget.reserveCalls(GRAPHQL_CALLS)) {
			running.remove(memberId);
			log.info("시간당 GitHub 호출 상한이라 프로필 GitHub 정보 채우기를 건너뛰었어요 memberId={}", memberId);
			return false;
		}
		try {
			executor.execute(() -> fill(memberId));
			return true;
		}
		catch (RejectedExecutionException e) {
			running.remove(memberId);
			callBudget.releaseCalls(GRAPHQL_CALLS);
			return false;
		}
	}

	private void fill(long memberId) {
		try {
			refreshActive(memberId);
		}
		catch (GrassFetchException e) {
			log.warn("프로필 GitHub 정보 채우기 실패 memberId={} reason={}", memberId, e.failureKey());
		}
		catch (RuntimeException e) {
			log.warn("프로필 GitHub 정보 채우기 실패 memberId={} type={}", memberId, e.getClass().getSimpleName());
		}
		finally {
			running.remove(memberId);
		}
	}

	// 활성 회원만 부른다. 숫자 id는 DB 값으로 확인한다
	private void refreshActive(long memberId) {
		// 대기 중에 월요일 00:00을 넘겼으면 부르지 않는다
		if (mondayFreeze.active()) {
			return;
		}
		Member member = memberRepository.findById(memberId)
				.filter(found -> found.getStatus() == MemberStatus.ACTIVE)
				.orElse(null);
		if (member != null) {
			cacheService.refresh(memberId, member.getGithubId(), member.getGithubLogin());
		}
	}

	@PreDestroy
	public void stop() {
		executor.shutdownNow();
	}

}
