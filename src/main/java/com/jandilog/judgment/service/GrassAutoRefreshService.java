package com.jandilog.judgment.service;

import static com.jandilog.common.time.TimeZones.KST;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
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

import com.jandilog.common.github.GitHubCallCounter;
import com.jandilog.common.github.GitHubCallCounter.Kind;
import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.dto.GrassSnapshot;
import com.jandilog.member.domain.Member;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.repository.MemberRepository;

import jakarta.annotation.PreDestroy;

// 잔디 자동 갱신 (2026-12-12 사용자 결정, 잔디 최신화). 화면이 읽은 grass: 캐시가 1시간보다 오래됐으면
// 뒤에서 판정용 구간을 다시 받아 덮어쓰고 전체 이력 캐시는 그 구간 날짜만 바꾼다. 화면 응답은 기다리지 않는다.
// 같은 회원 중복·실패 뒤 10분·대기열 200개·서버 전체 시간당 GitHub 호출 상한을 메모리로 센다(서버 한 대).
// 본인 것은 2분이 기준이고 남은 상한이 40%보다 적으면 10분, 20%보다 적으면 1시간이다. 캐시에 오늘이 없으면 바로 맡긴다
// (2026-12-23 사용자 결정). 다른 화면에서 온 요청은 GrassRequestRefreshService가 맡긴다
// 회원마다 1시간에 한 번은 전체 이력의 최근 1년도 이어서 받고, 전체 이력이 없으면 통째로 채운다.
// 남의 화면에서 캐시가 없을 때도 offerMissing으로 채운다 (2027-01-01 사용자 결정). 둘 다 남은 상한이 40%보다 적으면 쉰다.
// 시간당 상한은 [새로고침]과 함께 쓴다(보안 검토 L3). 월요일 00:00~판정 시각 + 40분에는 맡기지 않는다(GrassMondayFreeze)
@Service
public class GrassAutoRefreshService {

	private static final Logger log = LoggerFactory.getLogger(GrassAutoRefreshService.class);

	static final Duration STALE_AFTER = Duration.ofHours(1);
	// 본인 잔디의 기준
	static final Duration OWN_STALE_AFTER = Duration.ofMinutes(2);
	// 2분마다 오는 화면 요청이 "2분 초과"에 몇 초 모자라 한 번씩 건너뛰지 않게 요청 확인에서만 빼는 여유
	static final Duration PING_SLACK = Duration.ofSeconds(20);
	// 남은 시간당 상한이 이 비율(%)보다 적으면 본인도 10분, 더 적으면 1시간 기준을 쓴다. [새로고침] 몫을 남긴다
	static final int OWN_SLOW_REMAINING_PERCENT = 40;
	static final Duration OWN_SLOW_STALE_AFTER = Duration.ofMinutes(10);
	static final int OWN_MIN_REMAINING_PERCENT = 20;
	static final Duration FAILURE_COOLDOWN = Duration.ofMinutes(10);
	static final Duration HISTORY_INTERVAL = Duration.ofHours(1);
	static final int THREADS = 2;
	static final int QUEUE_CAPACITY = 200;
	// 실패 기록 상한. 넘으면 10분이 지난 항목부터 지운다
	static final int MAX_FAILURE_ENTRIES = 10_000;

	private final MemberRepository memberRepository;
	private final GrassCacheService grassCacheService;
	private final GrassHistoryCacheService historyCacheService;
	private final GrassFetchFailures fetchFailures;
	private final GrassMondayFreeze mondayFreeze;
	private final GitHubCallCounter callCounter;
	private final Clock clock;
	private final int hourlyLimit;
	private final ExecutorService executor;
	private final Set<Long> pending = ConcurrentHashMap.newKeySet();
	private final Map<Long, Instant> failedAt = new ConcurrentHashMap<>();
	// 전체 이력을 다시 받아도 되는 시각
	private final Map<Long, Instant> historyNextAt = new ConcurrentHashMap<>();
	private final Object windowLock = new Object();
	private Instant windowStart = Instant.EPOCH;
	private int windowCalls;

	@Autowired
	public GrassAutoRefreshService(MemberRepository memberRepository, GrassCacheService grassCacheService,
			GrassHistoryCacheService historyCacheService, GrassFetchFailures fetchFailures,
			GrassMondayFreeze mondayFreeze, GitHubCallCounter callCounter, Clock clock,
			@Value("${jandilog.grass.auto-refresh-hourly-limit:3000}") int hourlyLimit) {
		this(memberRepository, grassCacheService, historyCacheService, fetchFailures, mondayFreeze, callCounter, clock,
				hourlyLimit, newExecutor());
	}

	GrassAutoRefreshService(MemberRepository memberRepository, GrassCacheService grassCacheService,
			GrassHistoryCacheService historyCacheService, GrassFetchFailures fetchFailures,
			GrassMondayFreeze mondayFreeze, GitHubCallCounter callCounter, Clock clock, int hourlyLimit,
			ExecutorService executor) {
		if (hourlyLimit < 0) {
			throw new IllegalArgumentException("jandilog.grass.auto-refresh-hourly-limit은 0 이상이어야 해요");
		}
		this.memberRepository = memberRepository;
		this.grassCacheService = grassCacheService;
		this.historyCacheService = historyCacheService;
		this.fetchFailures = fetchFailures;
		this.mondayFreeze = mondayFreeze;
		this.callCounter = callCounter;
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

	// 남의 화면에서 읽은 grass: 캐시. 없으면 채우기를 맡긴다
	public boolean offer(long memberId, Optional<GrassSnapshot> latest) {
		return latest.map(snapshot -> offer(memberId, snapshot.fetchedAt())).orElseGet(() -> offerMissing(memberId));
	}

	// 읽은 캐시가 없던 회원의 채우기를 맡긴다. 맡겼으면 true.
	// 정말 없는지는 뒤에서 확인한다(Redis 장애 때 팀원 수만큼 요청이 기다리지 않게)
	public boolean offerMissing(long memberId) {
		return hasSpareCalls() && submit(memberId, null, false);
	}

	// 화면이 읽은 grass: 캐시의 갱신 시각. 없으면(캐시 없음)·월요일 판정 전이면 맡기지 않는다. 맡겼으면 true
	public boolean offer(long memberId, LocalDateTime fetchedAt) {
		return fetchedAt != null && isStale(fetchedAt, STALE_AFTER) && submit(memberId, fetchedAt, false);
	}

	// 본인이 자기 화면에서 읽은 grass: 캐시. 응답에 낼 "갱신 중"이면 true: 지금 맡겼거나, 대기·진행 중이거나,
	// 캐시를 읽은 뒤 갱신이 끝나 읽은 값이 옛 값이다
	public boolean offerOwn(long memberId, Optional<GrassSnapshot> latest) {
		return offerOwn(memberId, latest, Duration.ZERO);
	}

	// 본인이 보낸 아무 요청에서나 읽은 grass: 캐시. 2분 기준에서만 PING_SLACK만큼 일찍 맡긴다
	boolean offerOwnOnRequest(long memberId, Optional<GrassSnapshot> latest) {
		return offerOwn(memberId, latest, PING_SLACK);
	}

	private boolean offerOwn(long memberId, Optional<GrassSnapshot> latest, Duration slack) {
		if (isPending(memberId)) {
			return true;
		}
		return latest.filter(snapshot -> lacksToday(snapshot) || isStale(snapshot.fetchedAt(), ownStaleAfter(slack)))
				.map(snapshot -> submit(memberId, snapshot.fetchedAt(), true))
				.orElse(false);
	}

	// 자정(KST)이 지나 오늘 날짜가 없는 캐시. 갱신이 성공하면 to가 오늘이 되고, 실패하면 10분 쉬므로 되풀이하지 않는다
	private boolean lacksToday(GrassSnapshot snapshot) {
		return snapshot.to().isBefore(LocalDate.now(clock.withZone(KST)));
	}

	// 이번 시간 창에 남은 호출 비율로 정한 본인 기준
	private Duration ownStaleAfter(Duration slack) {
		if (isRemainingBelow(OWN_MIN_REMAINING_PERCENT)) {
			return STALE_AFTER;
		}
		if (isRemainingBelow(OWN_SLOW_REMAINING_PERCENT)) {
			return OWN_SLOW_STALE_AFTER;
		}
		return OWN_STALE_AFTER.minus(slack);
	}

	// 그 회원의 자동 갱신이 대기·진행 중인가
	public boolean isPending(long memberId) {
		return pending.contains(memberId);
	}

	private boolean submit(long memberId, LocalDateTime fetchedAt, boolean own) {
		if (inFailureCooldown(memberId) || mondayFreeze.active()) {
			return false;
		}
		if (!pending.add(memberId)) {
			return own;
		}
		// 캐시를 읽은 뒤 다른 갱신이 끝났으면 다시 부르지 않는다
		if (own && isStoredAfter(memberId, fetchedAt)) {
			pending.remove(memberId);
			return true;
		}
		if (!reserveCall()) {
			pending.remove(memberId);
			return false;
		}
		try {
			executor.execute(() -> run(memberId, fetchedAt == null));
			return true;
		}
		catch (RejectedExecutionException e) {
			pending.remove(memberId);
			releaseCall();
			log.debug("잔디 자동 갱신 대기열이 차서 버렸어요 memberId={}", memberId);
			return false;
		}
	}

	private boolean isStale(LocalDateTime fetchedAt, Duration staleAfter) {
		return Duration.between(fetchedAt, LocalDateTime.now(clock.withZone(KST))).compareTo(staleAfter) > 0;
	}

	private boolean isStoredAfter(long memberId, LocalDateTime fetchedAt) {
		return grassCacheService.findLatest(memberId)
				.filter(stored -> stored.fetchedAt().isAfter(fetchedAt))
				.isPresent();
	}

	// 레포 보기처럼 급하지 않은 조회가 써도 되는가. 잔디 몫이 40%보다 적게 남았으면 false
	public boolean hasSpareCalls() {
		return !isRemainingBelow(OWN_SLOW_REMAINING_PERCENT);
	}

	// 이번 시간 창에 남은 호출이 상한의 percent%보다 적은가
	private boolean isRemainingBelow(int percent) {
		Instant hour = clock.instant().truncatedTo(ChronoUnit.HOURS);
		synchronized (windowLock) {
			int used = hour.equals(windowStart) ? windowCalls : 0;
			return (hourlyLimit - used) * 100L < (long) hourlyLimit * percent;
		}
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
		return reserveCalls(1);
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
			addWindowCalls(calls);
			return true;
		}
	}

	// reserveCalls로 잡았지만 부르지 않은 호출을 돌려준다
	public void releaseCalls(int calls) {
		synchronized (windowLock) {
			addWindowCalls(-Math.min(windowCalls, Math.max(0, calls)));
		}
	}

	// windowLock을 잡고 부른다. 관리자 화면의 호출 기록에도 같은 값을 더한다
	private void addWindowCalls(int calls) {
		windowCalls += calls;
		callCounter.add(windowStart, Kind.BUDGET, calls);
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
			addWindowCalls(calls);
		}
	}

	void releaseCall() {
		releaseCalls(1);
	}

	// 한 시간에 쓸 수 있는 호출 수
	public int hourlyLimit() {
		return hourlyLimit;
	}

	// 지금 시간 창이 끝날 때까지 남은 초(올림, 최소 1)
	long secondsUntilNextWindow() {
		Instant now = clock.instant();
		Instant next = now.truncatedTo(ChronoUnit.HOURS).plus(Duration.ofHours(1));
		long millis = Duration.between(now, next).toMillis();
		return Math.max(1, (millis + 999) / 1000);
	}

	private void run(long memberId, boolean onlyIfMissing) {
		try {
			if (onlyIfMissing && grassCacheService.latestState(memberId) != GrassCacheState.ABSENT) {
				releaseCall();
				return;
			}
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
		// 다음 1시간 기준과 어긋나 한 번씩 건너뛰지 않게 받은 시각보다 앞선 시작 시각으로 센다
		Instant startedAt = clock.instant();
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
		// 저장하지 못했으면 볼 때마다 다시 부르지 않게 실패로 센다
		if (grassCacheService.findLatest(memberId)
				.filter(stored -> !stored.fetchedAt().isBefore(snapshot.fetchedAt())).isPresent()) {
			failedAt.remove(memberId);
		}
		else {
			markFailed(memberId);
		}
		try {
			historyCacheService.mergeRecent(memberId, snapshot);
			refreshHistory(member, startedAt);
		}
		catch (GrassFetchException e) {
			log.warn("잔디 전체 이력 자동 갱신 실패 memberId={} reason={}", memberId, e.failureKey());
		}
		catch (RuntimeException e) {
			log.warn("잔디 전체 이력 자동 갱신 실패 memberId={} type={}", memberId, e.getClass().getSimpleName());
		}
	}

	// 1시간에 한 번 최근 1년을 다시 받는다. 전체 이력이 없으면 가입일부터 채운다. 실패하면 10분 뒤에 다시 한다
	private void refreshHistory(Member member, Instant startedAt) {
		long memberId = member.getId();
		Instant nextAt = historyNextAt.get(memberId);
		if (nextAt != null && startedAt.isBefore(nextAt) || !hasSpareCalls() || mondayFreeze.active()) {
			return;
		}
		GrassCacheState state = historyCacheService.state(memberId);
		if (state == GrassCacheState.UNREADABLE || !reserveCall()) {
			return;
		}
		markHistoryNext(memberId, startedAt.plus(FAILURE_COOLDOWN));
		if (state == GrassCacheState.PRESENT) {
			if (!historyCacheService.refreshYear(memberId, member.getGithubId(), member.getGithubLogin())) {
				return;
			}
		}
		else {
			GrassSnapshot history = historyCacheService.refresh(memberId, member.getGithubId(),
					member.getGithubLogin());
			chargeCalls(GrassHistoryLoginFillListener.yearCalls(history.from(), history.to()));
		}
		markHistoryNext(memberId, startedAt.plus(HISTORY_INTERVAL));
	}

	private void markHistoryNext(long memberId, Instant nextAt) {
		if (historyNextAt.size() >= MAX_FAILURE_ENTRIES && !historyNextAt.containsKey(memberId)) {
			Instant now = clock.instant();
			historyNextAt.values().removeIf(at -> !at.isAfter(now));
		}
		historyNextAt.put(memberId, nextAt);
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
