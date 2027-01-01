package com.jandilog.profile.github;

import static com.jandilog.common.time.TimeZones.KST;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.jandilog.common.time.KstFormats;
import com.jandilog.judgment.service.GrassAutoRefreshService;
import com.jandilog.judgment.service.GrassMondayFreeze;
import com.jandilog.profile.github.RepositoryFetchException.Kind;

import jakarta.annotation.PreDestroy;

// 레포를 열 때 받은 지 10분이 지났으면 뒤에서 그 레포만 다시 받는다 (2027-01-01 사용자 결정). 응답은 기다리지 않는다.
// 레포 정보는 GraphQL 한 번으로 받고, 푸시 시각이 바뀌었을 때만 첫 화면을 REST로 다시 받는다.
// GraphQL은 잔디 자동 갱신의 시간당 몫에서 잡고 월요일 동결 구간에는 쉰다. 중복과 시도 시각은 메모리로 센다(서버 한 대)
@Service
public class RepositoryOpenRefreshService {

	private static final Logger log = LoggerFactory.getLogger(RepositoryOpenRefreshService.class);

	static final Duration STALE_AFTER = Duration.ofMinutes(10);
	// 시간당 REST 호출 상한. 새벽 갱신의 상한(2,000)과 더해도 GitHub REST 한도(시간당 5,000) 안이다
	static final int REST_HOURLY_LIMIT = 2_000;
	static final int THREADS = 2;
	static final int QUEUE_CAPACITY = 200;
	// 시도 시각 기록 상한. 넘으면 10분이 지난 것부터 지운다
	static final int MAX_ATTEMPT_ENTRIES = 10_000;

	private final RepositoryInfoClient infoClient;
	private final RepositoryViewClient viewClient;
	private final RepositoryInfoCacheService infoCache;
	private final RepositoryViewCacheService viewCache;
	private final GitHubProfileCacheService profileCache;
	private final GrassAutoRefreshService grassAutoRefresh;
	private final GrassMondayFreeze mondayFreeze;
	private final Clock clock;
	private final ExecutorService executor;
	private final Set<Key> pending = ConcurrentHashMap.newKeySet();
	private final Map<Key, Instant> attemptedAt = new ConcurrentHashMap<>();
	private final Object restLock = new Object();
	private Instant restWindow = Instant.EPOCH;
	private int restCalls;

	@Autowired
	public RepositoryOpenRefreshService(RepositoryInfoClient infoClient, RepositoryViewClient viewClient,
			RepositoryInfoCacheService infoCache, RepositoryViewCacheService viewCache,
			GitHubProfileCacheService profileCache, GrassAutoRefreshService grassAutoRefresh,
			GrassMondayFreeze mondayFreeze, Clock clock) {
		this(infoClient, viewClient, infoCache, viewCache, profileCache, grassAutoRefresh, mondayFreeze, clock,
				new ThreadPoolExecutor(THREADS, THREADS, 0L, TimeUnit.MILLISECONDS,
						new ArrayBlockingQueue<>(QUEUE_CAPACITY), runnable -> {
							Thread thread = new Thread(runnable, "repo-open-refresh");
							thread.setDaemon(true);
							return thread;
						}, new ThreadPoolExecutor.AbortPolicy()));
	}

	RepositoryOpenRefreshService(RepositoryInfoClient infoClient, RepositoryViewClient viewClient,
			RepositoryInfoCacheService infoCache, RepositoryViewCacheService viewCache,
			GitHubProfileCacheService profileCache, GrassAutoRefreshService grassAutoRefresh,
			GrassMondayFreeze mondayFreeze, Clock clock, ExecutorService executor) {
		this.infoClient = infoClient;
		this.viewClient = viewClient;
		this.infoCache = infoCache;
		this.viewCache = viewCache;
		this.profileCache = profileCache;
		this.grassAutoRefresh = grassAutoRefresh;
		this.mondayFreeze = mondayFreeze;
		this.clock = clock;
		this.executor = executor;
	}

	private record Key(long memberId, String nameWithOwner) {
	}

	// 지금 맡겼거나 이미 대기 · 진행 중이면 true. 캐시를 읽기 전에 불러야 끝난 갱신을 놓치지 않는다.
	// Redis 장애는 DataAccessException 그대로 올린다
	public boolean offer(long memberId, Long githubId, GitHubRepository repository) {
		Key key = new Key(memberId, repository.nameWithOwner());
		if (pending.contains(key)) {
			return true;
		}
		if (attemptedRecently(key) || mondayFreeze.active() || !isStale(key, repository)) {
			return false;
		}
		if (!pending.add(key)) {
			return true;
		}
		if (!grassAutoRefresh.hasSpareCalls() || !grassAutoRefresh.reserveCalls(1)) {
			pending.remove(key);
			return false;
		}
		try {
			executor.execute(() -> run(key, githubId, repository));
			return true;
		}
		catch (RejectedExecutionException e) {
			pending.remove(key);
			grassAutoRefresh.releaseCalls(1);
			return false;
		}
	}

	// 레포 정보를 받은 시각이 마지막으로 확인한 시각이다. 레포 정보나 첫 화면이 없어도 받는다
	private boolean isStale(Key key, GitHubRepository repository) {
		RepositoryInfo info = infoCache.find(key.memberId(), key.nameWithOwner()).orElse(null);
		if (info == null || viewCache.find(key.memberId(), repository.name()).isEmpty()) {
			return true;
		}
		try {
			return LocalDateTime.parse(info.fetchedAt()).plus(STALE_AFTER)
					.isBefore(LocalDateTime.now(clock.withZone(KST)));
		}
		catch (DateTimeParseException e) {
			return true;
		}
	}

	// 실패했거나 너무 커서 저장하지 못한 레포를 열 때마다 다시 부르지 않게 한다
	private boolean attemptedRecently(Key key) {
		Instant at = attemptedAt.get(key);
		return at != null && clock.instant().isBefore(at.plus(STALE_AFTER));
	}

	private void run(Key key, Long githubId, GitHubRepository repository) {
		try {
			refresh(key, githubId, repository);
		}
		catch (RepositoryFetchException e) {
			log.warn("레포를 여는 갱신 실패 memberId={} reason={}", key.memberId(), e.getMessage());
		}
		catch (RuntimeException e) {
			log.warn("레포를 여는 갱신 실패 memberId={} type={}", key.memberId(), e.getClass().getSimpleName());
		}
		finally {
			markAttempted(key);
			pending.remove(key);
		}
	}

	private void refresh(Key key, Long githubId, GitHubRepository repository) {
		// 대기하는 동안 월요일 00:00을 넘겼으면 부르지 않는다
		if (mondayFreeze.active()) {
			grassAutoRefresh.releaseCalls(1);
			return;
		}
		long memberId = key.memberId();
		try {
			RepositoryInfo info = infoClient.fetchOne(githubId, key.nameWithOwner());
			infoCache.saveOne(memberId, key.nameWithOwner(), info);
			refreshView(memberId, githubId, repository, info.pushedAt());
		}
		catch (RepositoryFetchException e) {
			if (e.getKind() != Kind.GONE) {
				throw e;
			}
			remove(key, repository.name());
		}
	}

	// 저장한 뒤 푸시가 없으면 부르지 않는다
	private void refreshView(long memberId, Long githubId, GitHubRepository repository, String pushedAt) {
		RepositoryViewSnapshot saved = viewCache.find(memberId, repository.name())
				.filter(found -> found.nameWithOwner().equals(repository.nameWithOwner()))
				.orElse(null);
		if (saved != null && Objects.equals(saved.pushedAt(), pushedAt)
				|| !reserveRest(RepositoryViewClient.CALLS_PER_REPOSITORY)) {
			return;
		}
		RepositoryFirstView view;
		try {
			view = viewClient.fetch(githubId, repository);
		}
		catch (RepositoryFetchException e) {
			if (e.getKind() == Kind.TOO_LARGE) {
				viewCache.delete(memberId, repository.name());
			}
			throw e;
		}
		viewCache.saveOne(memberId, repository.name(), new RepositoryViewSnapshot(repository.nameWithOwner(), pushedAt,
				KstFormats.of(clock.instant()), view));
	}

	// 지워졌거나 비공개 · 이름 변경. 내용을 지우고 프로필 목록에서도 뺀다
	private void remove(Key key, String name) {
		viewCache.delete(key.memberId(), name);
		infoCache.deleteOne(key.memberId(), key.nameWithOwner());
		profileCache.removeRepository(key.memberId(), key.nameWithOwner());
		log.info("공개가 아닌 레포를 캐시에서 뺐어요 memberId={}", key.memberId());
	}

	private boolean reserveRest(int calls) {
		Instant hour = clock.instant().truncatedTo(ChronoUnit.HOURS);
		synchronized (restLock) {
			if (!hour.equals(restWindow)) {
				restWindow = hour;
				restCalls = 0;
			}
			if (restCalls + calls > REST_HOURLY_LIMIT) {
				return false;
			}
			restCalls += calls;
			return true;
		}
	}

	private void markAttempted(Key key) {
		Instant now = clock.instant();
		if (attemptedAt.size() >= MAX_ATTEMPT_ENTRIES && !attemptedAt.containsKey(key)) {
			Instant expiredBefore = now.minus(STALE_AFTER);
			attemptedAt.values().removeIf(at -> !at.isAfter(expiredBefore));
		}
		attemptedAt.put(key, now);
	}

	@PreDestroy
	public void stop() {
		executor.shutdownNow();
	}

}
