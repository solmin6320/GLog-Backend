package com.jandilog.profile.github;

import static com.jandilog.common.time.TimeZones.KST;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import com.jandilog.common.time.KstFormats;
import com.jandilog.judgment.repository.JudgmentSourceRepository;
import com.jandilog.judgment.repository.JudgmentSourceRepository.MemberRef;
import com.jandilog.judgment.service.GrassMondayFreeze;

import jakarta.annotation.PreDestroy;

// 새벽 프로필 갱신 뒤 레포 첫 화면 캐시를 맞춘다 (2026-12-14 사용자 결정).
// 오늘 새로 받은 프로필 캐시에 있는 레포만 남기고, 마지막 저장 뒤 푸시 시각이 바뀐 레포만 GitHub에서 다시 받는다.
// 스케줄 스레드를 쓰지 않게 전용 스레드 하나에서 돌고, 월요일 동결 구간이면 끝난 뒤로 미룬다
@Service
public class RepositoryViewRefreshService {

	private static final Logger log = LoggerFactory.getLogger(RepositoryViewRefreshService.class);

	// 한 번 실행의 REST 호출 상한. GitHub REST 한도(시간당 5,000)는 판정이 쓰는 GraphQL 한도와 따로다
	static final int CALL_LIMIT = 2_000;

	private final JudgmentSourceRepository sourceRepository;
	private final GitHubProfileCacheService profileCache;
	private final RepositoryViewCacheService viewCache;
	private final RepositoryViewClient client;
	private final GrassMondayFreeze mondayFreeze;
	private final Clock clock;
	private final ScheduledExecutorService executor;
	private final AtomicBoolean pending = new AtomicBoolean();

	@Autowired
	public RepositoryViewRefreshService(JudgmentSourceRepository sourceRepository,
			GitHubProfileCacheService profileCache, RepositoryViewCacheService viewCache, RepositoryViewClient client,
			GrassMondayFreeze mondayFreeze, Clock clock) {
		this(sourceRepository, profileCache, viewCache, client, mondayFreeze, clock,
				Executors.newSingleThreadScheduledExecutor(runnable -> {
					Thread thread = new Thread(runnable, "repo-view-refresh");
					thread.setDaemon(true);
					return thread;
				}));
	}

	RepositoryViewRefreshService(JudgmentSourceRepository sourceRepository, GitHubProfileCacheService profileCache,
			RepositoryViewCacheService viewCache, RepositoryViewClient client, GrassMondayFreeze mondayFreeze,
			Clock clock, ScheduledExecutorService executor) {
		this.sourceRepository = sourceRepository;
		this.profileCache = profileCache;
		this.viewCache = viewCache;
		this.client = client;
		this.mondayFreeze = mondayFreeze;
		this.clock = clock;
		this.executor = executor;
	}

	// changed는 받아야 하는 레포 수, removed는 지운 첫 화면 수
	public record Summary(int changed, int fetched, int failed, int removed) {
	}

	private record Target(int rank, MemberRef member, GitHubRepository repository) {
	}

	// 맡겼으면 true. 이미 기다리거나 도는 중이면 맡기지 않는다
	public boolean requestRefresh() {
		if (!pending.compareAndSet(false, true)) {
			return false;
		}
		// 끝나는 순간에 걸리지 않게 1분 뒤로 잡는다
		Duration delay = mondayFreeze.remaining().map(left -> left.plusMinutes(1)).orElse(Duration.ZERO);
		try {
			executor.schedule(this::runSafely, delay.toMillis(), TimeUnit.MILLISECONDS);
			return true;
		}
		catch (RejectedExecutionException e) {
			pending.set(false);
			return false;
		}
	}

	private void runSafely() {
		try {
			refreshAll();
		}
		catch (RuntimeException e) {
			log.error("레포 첫 화면 갱신 작업이 실패했어요", e);
		}
		finally {
			pending.set(false);
		}
	}

	Summary refreshAll() {
		int removed = 0;
		List<Target> targets = new ArrayList<>();
		for (MemberRef member : sourceRepository.findActiveMembers()) {
			try {
				removed += collect(member, targets);
			}
			catch (DataAccessException e) {
				log.warn("레포 첫 화면 캐시를 확인하지 못했어요 memberId={} type={}", member.id(),
						e.getClass().getSimpleName());
			}
		}
		// 상한에 걸려도 회원마다 최근에 푸시한 레포부터 고르게 받는다
		targets.sort(Comparator.comparingInt(Target::rank));

		int fetched = 0;
		int failed = 0;
		int calls = 0;
		for (Target target : targets) {
			if (calls + RepositoryViewClient.CALLS_PER_REPOSITORY > CALL_LIMIT) {
				log.warn("REST 호출 상한이라 나머지 레포 첫 화면은 다음 갱신 때 받아요");
				break;
			}
			if (Thread.currentThread().isInterrupted() || mondayFreeze.active()) {
				break;
			}
			calls += RepositoryViewClient.CALLS_PER_REPOSITORY;
			long memberId = target.member().id();
			try {
				if (fetch(target)) {
					fetched++;
				}
				else {
					removed++;
				}
			}
			catch (RepositoryFetchException e) {
				failed++;
				log.warn("레포 첫 화면 조회 실패 memberId={} reason={}", memberId, e.getMessage());
				if (e.getKind() == RepositoryFetchException.Kind.STOP) {
					break;
				}
			}
			catch (RuntimeException e) {
				failed++;
				log.warn("레포 첫 화면 갱신 실패 memberId={} type={}", memberId, e.getClass().getSimpleName());
			}
		}
		log.info("레포 첫 화면 갱신 완료 changed={} fetched={} failed={} removed={}", targets.size(), fetched, failed,
				removed);
		return new Summary(targets.size(), fetched, failed, removed);
	}

	// 오늘 프로필을 새로 받지 못한 회원은 공개 여부를 모르므로 TTL을 늘리지 않고 둔다(26시간 안에 사라짐)
	private int collect(MemberRef member, List<Target> targets) {
		GitHubProfileSnapshot profile = profileCache.lookup(member.id()).snapshot();
		if (profile == null || !fetchedToday(profile)) {
			return 0;
		}
		List<GitHubRepository> repositories = profile.data().repositories();
		int removed = viewCache.keepOnly(member.id(),
				repositories.stream().map(GitHubRepository::name).collect(Collectors.toSet()));
		int rank = 0;
		for (GitHubRepository repository : repositories) {
			if (isChanged(member.id(), repository)) {
				targets.add(new Target(rank++, member, repository));
			}
		}
		return removed;
	}

	private boolean fetchedToday(GitHubProfileSnapshot profile) {
		try {
			return LocalDateTime.parse(profile.fetchedAt()).toLocalDate()
					.equals(LocalDate.now(clock.withZone(KST)));
		}
		catch (DateTimeParseException e) {
			return false;
		}
	}

	private boolean isChanged(long memberId, GitHubRepository repository) {
		Optional<RepositoryViewSnapshot> saved = viewCache.find(memberId, repository.name());
		return saved.isEmpty() || !saved.get().nameWithOwner().equals(repository.nameWithOwner())
				|| !Objects.equals(saved.get().pushedAt(), repository.pushedAt());
	}

	// 받아서 저장했으면 true, 없어지거나 비공개라 지웠으면 false
	private boolean fetch(Target target) {
		long memberId = target.member().id();
		GitHubRepository repository = target.repository();
		RepositoryFirstView view;
		try {
			view = client.fetch(target.member().githubId(), repository);
		}
		catch (RepositoryFetchException e) {
			if (e.getKind() != RepositoryFetchException.Kind.GONE) {
				throw e;
			}
			viewCache.delete(memberId, repository.name());
			return false;
		}
		viewCache.save(memberId, repository.name(), new RepositoryViewSnapshot(repository.nameWithOwner(),
				repository.pushedAt(), KstFormats.of(LocalDateTime.now(clock.withZone(KST))), view));
		return true;
	}

	@PreDestroy
	public void stop() {
		executor.shutdownNow();
	}

}
