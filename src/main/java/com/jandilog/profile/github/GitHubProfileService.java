package com.jandilog.profile.github;

import static com.jandilog.common.time.TimeZones.KST;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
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
// 캐시만 읽는다. 받은 지 10분이 지났으면 지금 값을 바로 내고 뒤에서 다시 받는다(2027-01-01 사용자 결정, 남은 상한이 40%보다 적으면 쉼).
// 캐시가 확실히 없으면(ABSENT) 본인·타인 상관없이 NOT_LOADED로 바로 답하고 뒤에서 한 번 채운다
// (2026-12-14 PM 결정, 잔디 화면 채우기와 같은 방식). 다음에 열면 보인다.
// 서버 전체 동시 2개(대기열 200개), 실패 뒤 10분 쉼, 잔디 자동 갱신과 같은 시간당 예산에서 GraphQL 2번을 잡는다.
// 잔디 [새로고침]이 성공하면 본인 것을 뒤에서 다시 불러온다(간격은 새로고침의 10분 하나로 보고 실패 쉼은 보지 않는다).
// 월요일 00:00~판정 시각 + 40분에는 판정용 잔디처럼 부르지 않는다(보안 2 L-2)
@Service
public class GitHubProfileService {

	private static final Logger log = LoggerFactory.getLogger(GitHubProfileService.class);

	// 회원 한 번 조회의 GraphQL 호출 수(레포·고정 레포 1 + Projects 1). REST 조직 조회는 따로 센다(GitHub REST 한도)
	public static final int GRAPHQL_CALLS = 2;
	static final int VIEW_THREADS = 2;
	static final int QUEUE_CAPACITY = 200;
	static final Duration STALE_AFTER = Duration.ofMinutes(10);

	private final GitHubProfileCacheService cacheService;
	private final MemberRepository memberRepository;
	private final GrassAutoRefreshService callBudget;
	private final GrassMondayFreeze mondayFreeze;
	private final Clock clock;
	private final ExecutorService executor;
	private final Set<Long> running = ConcurrentHashMap.newKeySet();

	@Autowired
	public GitHubProfileService(GitHubProfileCacheService cacheService, MemberRepository memberRepository,
			GrassAutoRefreshService callBudget, GrassMondayFreeze mondayFreeze, Clock clock) {
		this(cacheService, memberRepository, callBudget, mondayFreeze, clock, newExecutor());
	}

	GitHubProfileService(GitHubProfileCacheService cacheService, MemberRepository memberRepository,
			GrassAutoRefreshService callBudget, GrassMondayFreeze mondayFreeze, Clock clock,
			ExecutorService executor) {
		this.cacheService = cacheService;
		this.memberRepository = memberRepository;
		this.callBudget = callBudget;
		this.mondayFreeze = mondayFreeze;
		this.clock = clock;
		this.executor = executor;
	}

	// 데몬 스레드 2개, 대기열 200개. 넘치면 거절한다
	static ExecutorService newExecutor() {
		AtomicInteger sequence = new AtomicInteger();
		return new ThreadPoolExecutor(VIEW_THREADS, VIEW_THREADS, 0L, TimeUnit.MILLISECONDS, 
				new ArrayBlockingQueue<>(QUEUE_CAPACITY), runnable -> {
					Thread thread = new Thread(runnable, "github-profile-view-" + sequence.incrementAndGet());
					thread.setDaemon(true);
					return thread;
				}, new ThreadPoolExecutor.AbortPolicy());
	}

	public ProfileGitHub view(ProfileView profile) {
		long memberId = profile.id();
		String githubLogin = profile.githubLogin();
		// 읽은 뒤 갱신이 끝나도 옛 값을 최신이라고 답하지 않게 캐시보다 먼저 본다
		boolean refreshing = running.contains(memberId);
		GitHubProfileCacheService.Lookup lookup = cacheService.lookup(memberId);
		GitHubProfileSnapshot snapshot = lookup.snapshot();
		if (!refreshing && (lookup.state() == GrassCacheState.ABSENT
				|| snapshot != null && isStale(snapshot) && callBudget.hasSpareCalls())) {
			refreshing = offerFill(memberId, githubLogin);
		}
		if (cacheService.identityMismatch(memberId, githubLogin)) {
			return snapshot == null ? ProfileGitHub.notLoaded(ProfileGitHubStatus.IDENTITY_MISMATCH, refreshing)
					: ProfileGitHub.of(ProfileGitHubStatus.IDENTITY_MISMATCH, snapshot, refreshing);
		}
		return snapshot == null ? ProfileGitHub.notLoaded(ProfileGitHubStatus.NOT_LOADED, refreshing)
				: ProfileGitHub.of(ProfileGitHubStatus.OK, snapshot, refreshing);
	}

	// 받은 시각을 읽지 못하면 오래된 것으로 본다
	private boolean isStale(GitHubProfileSnapshot snapshot) {
		try {
			return LocalDateTime.parse(snapshot.fetchedAt()).plus(STALE_AFTER)
					.isBefore(LocalDateTime.now(clock.withZone(KST)));
		}
		catch (DateTimeParseException | NullPointerException e) {
			return true;
		}
	}

	// 뒤에서 채우기를 맡겼으면 true. 쉬는 중·같은 회원이 도는 중·예산 없음·대기열이 차면 맡기지 않는다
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
