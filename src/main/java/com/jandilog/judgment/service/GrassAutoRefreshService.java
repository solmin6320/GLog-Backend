package com.jandilog.judgment.service;

import static com.jandilog.common.time.TimeZones.KST;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Optional;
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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.dto.GrassSnapshot;
import com.jandilog.member.domain.Member;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.repository.MemberRepository;

import jakarta.annotation.PreDestroy;

// 잔디 자동 갱신 (2026-12-12 사용자 결정, 잔디 최신화). 화면이 읽은 grass: 캐시가 1시간보다 오래됐으면
// 뒤에서 판정용 구간을 다시 받아 덮어쓰고 전체 이력 캐시는 그 구간 날짜만 바꾼다. 화면 응답은 기다리지 않는다.
// 같은 회원 중복·실패 뒤 10분·대기열 200개·서버 전체 시간당 GitHub 호출 상한을 메모리로 센다(서버 한 대).
// 시간당 상한은 [새로고침]과 함께 쓴다(보안 검토 L3). 월요일 00:00~판정 시각 + 40분에는 맡기지 않는다(GrassMondayFreeze)
@Service
public class GrassAutoRefreshService {

	private static final Logger log = LoggerFactory.getLogger(GrassAutoRefreshService.class);

	static final Duration STALE_AFTER = Duration.ofHours(1);
	static final Duration FAILURE_COOLDOWN = Duration.ofMinutes(10);
	static final int THREADS = 2;
	static final int QUEUE_CAPACITY = 200;
	// 실패 기록 상한. 넘으면 10분이 지난 항목부터 지운다
	static final int MAX_FAILURE_ENTRIES = 10_000;

	private final MemberRepository memberRepository;
	private final GrassCacheService grassCacheService;
	private final GrassHistoryCacheService historyCacheService;
	private final GrassFetchFailures fetchFailures;
	private final GrassMondayFreeze mondayFreeze;
	private final Clock clock;
	private final int hourlyLimit;
	private final ExecutorService executor;
	private final Set<Long> pending = ConcurrentHashMap.newKeySet();
	private final Map<Long, Instant> failedAt = new ConcurrentHashMap<>();
	private final Object windowLock = new Object();
	private Instant windowStart = Instant.EPOCH;
	private int windowCalls;

	@Autowired
	public GrassAutoRefreshService(MemberRepository memberRepository, GrassCacheService grassCacheService,
			GrassHistoryCacheService historyCacheService, GrassFetchFailures fetchFailures,
			GrassMondayFreeze mondayFreeze, Clock clock,
			@Value("${jandilog.grass.auto-refresh-hourly-limit:1500}") int hourlyLimit) {
		this(memberRepository, grassCacheService, historyCacheService, fetchFailures, mondayFreeze, clock, hourlyLimit,
				newExecutor());
	}

	GrassAutoRefreshService(MemberRepository memberRepository, GrassCacheService grassCacheService,
			GrassHistoryCacheService historyCacheService, GrassFetchFailures fetchFailures,
			GrassMondayFreeze mondayFreeze, Clock clock, int hourlyLimit, ExecutorService executor) {
		if (hourlyLimit < 0) {
			throw new IllegalArgumentException("jandilog.grass.auto-refresh-hourly-limit은 0 이상이어야 해요");
		}
		this.memberRepository = memberRepository;
		this.grassCacheService = grassCacheService;
		this.historyCacheService = historyCacheService;
		this.fetchFailures = fetchFailures;
		this.mondayFreeze = mondayFreeze;
		this.clock = clock;
		this.hourlyLimit = hourlyLimit;
		this.executor = executor;
	}

	// 데몬 스레드 2개, 대기열 200개. 넘치면 거절한다
	static ExecutorService newExecutor() {
		AtomicInteger sequence = new AtomicInteger();
		return new ThreadPoolExecutor(THREADS, THREADS, 0L, TimeUnit.MILLISECONDS,
				new ArrayBlockingQueue<>(QUEUE_CAPACITY), runnable -> {
					Thread thread = new Thread(runnable, "grass-auto-refresh-" + sequence.incrementAndGet());
					thread.setDaemon(true);
					return thread;
				}, new ThreadPoolExecutor.AbortPolicy());
	}

	public boolean offer(long memberId, Optional<GrassSnapshot> latest) {
		return latest.map(snapshot -> offer(memberId, snapshot.fetchedAt())).orElse(false);
	}

	// 화면이 읽은 grass: 캐시의 갱신 시각. 없으면(캐시 없음)·월요일 판정 전이면 맡기지 않는다. 맡겼으면 true
	public boolean offer(long memberId, LocalDateTime fetchedAt) {
		if (fetchedAt == null || !isStale(fetchedAt) || inFailureCooldown(memberId) || mondayFreeze.active()) {
			return false;
		}
		if (!pending.add(memberId)) {
			return false;
		}
		if (!reserveCall()) {
			pending.remove(memberId);
			return false;
		}
		try {
			executor.execute(() -> run(memberId));
			return true;
		}
		catch (RejectedExecutionException e) {
			pending.remove(memberId);
			releaseCall();
			log.debug("잔디 자동 갱신 대기열이 차서 버렸어요 memberId={}", memberId);
			return false;
		}
	}

	private boolean isStale(LocalDateTime fetchedAt) {
		return Duration.between(fetchedAt, LocalDateTime.now(clock.withZone(KST))).compareTo(STALE_AFTER) > 0;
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

	// 정시 단위 창에서 GitHub 호출 한 번을 잡는다. 상한이면 false. [새로고침]도 이 예산을 쓴다
	boolean reserveCall() {
		Instant hour = clock.instant().truncatedTo(ChronoUnit.HOURS);
		synchronized (windowLock) {
			if (!hour.equals(windowStart)) {
				windowStart = hour;
				windowCalls = 0;
			}
			if (windowCalls >= hourlyLimit) {
				return false;
			}
			windowCalls++;
			return true;
		}
	}

	// calls번을 한꺼번에 잡는다. 남은 예산이 모자라면 하나도 잡지 않고 false. 프로필 GitHub 정보 조회가 쓴다
	public boolean reserveCalls(int calls) {
		if (calls <= 0) {
			return true;
		}
		Instant hour = clock.instant().truncatedTo(ChronoUnit.HOURS);
		synchronized (windowLock) {
			if (!hour.equals(windowStart)) {
				windowStart = hour;
				windowCalls = 0;
			}
			if (windowCalls + calls > hourlyLimit) {
				return false;
			}
			windowCalls += calls;
			return true;
		}
	}

	// reserveCalls로 잡았지만 부르지 않은 호출을 돌려준다
	public void releaseCalls(int calls) {
		synchronized (windowLock) {
			windowCalls = Math.max(0, windowCalls - Math.max(0, calls));
		}
	}

	// 이미 부른 호출을 상한과 상관없이 더한다. 로그인 전체 이력 채우기가 1을 잡은 뒤 나머지 연도 호출을 센다
	void chargeCalls(int calls) {
		if (calls <= 0) {
			return;
		}
		synchronized (windowLock) {
			Instant hour = clock.instant().truncatedTo(ChronoUnit.HOURS);
			if (!hour.equals(windowStart)) {
				windowStart = hour;
				windowCalls = 0;
			}
			windowCalls += calls;
		}
	}

	void releaseCall() {
		synchronized (windowLock) {
			if (windowCalls > 0) {
				windowCalls--;
			}
		}
	}

	// 지금 시간 창이 끝날 때까지 남은 초(올림, 최소 1)
	long secondsUntilNextWindow() {
		Instant now = clock.instant();
		Instant next = now.truncatedTo(ChronoUnit.HOURS).plus(Duration.ofHours(1));
		long millis = Duration.between(now, next).toMillis();
		return Math.max(1, (millis + 999) / 1000);
	}

	private void run(long memberId) {
		try {
			refresh(memberId);
		}
		finally {
			pending.remove(memberId);
		}
	}

	private void refresh(long memberId) {
		// 대기 중에 월요일 00:00을 넘겼으면 부르지 않는다
		if (mondayFreeze.active()) {
			return;
		}
		Member member;
		try {
			member = memberRepository.findById(memberId)
					.filter(found -> found.getStatus() == MemberStatus.ACTIVE)
					.orElse(null);
		}
		catch (RuntimeException e) {
			log.warn("잔디 자동 갱신을 건너뛰었어요 memberId={} type={}", memberId, e.getClass().getSimpleName());
			return;
		}
		if (member == null) {
			return;
		}
		// DB 대기 중에 월요일 00:00을 넘겼을 수 있어 GitHub를 부르기 바로 앞에서 다시 본다 (보안 검토 L1)
		if (mondayFreeze.active()) {
			return;
		}
		GrassSnapshot snapshot;
		try {
			// 실패 사유는 refresh가 GrassFetchFailures에 남긴다(화면 채움·잔디 상태와 같은 기록)
			snapshot = grassCacheService.refresh(memberId, member.getGithubId(), member.getGithubLogin());
		}
		catch (GrassFetchException e) {
			markFailed(memberId);
			log.warn("잔디 자동 갱신 실패 memberId={} reason={}", memberId, e.failureKey());
			return;
		}
		catch (RuntimeException e) {
			markFailed(memberId);
			fetchFailures.recordFailure(memberId, member.getGithubLogin(), HoldReason.API_ERROR);
			log.warn("잔디 자동 갱신 실패 memberId={} type={}", memberId, e.getClass().getSimpleName());
			return;
		}
		failedAt.remove(memberId);
		try {
			historyCacheService.mergeRecent(memberId, snapshot);
		}
		catch (RuntimeException e) {
			log.warn("잔디 전체 이력 합치기 실패 memberId={} type={}", memberId, e.getClass().getSimpleName());
		}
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
