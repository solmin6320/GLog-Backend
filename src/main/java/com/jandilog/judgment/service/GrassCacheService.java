package com.jandilog.judgment.service;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAdjusters;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.dto.GrassDay;
import com.jandilog.judgment.dto.GrassSnapshot;

// 잔디 조회의 단일 창구. 홈·프로필·주간 활동·팀 현황판·판정이 모두 이 캐시를 본다.
// Redis grass:{memberId}:{yyyy-MM-dd}(조회한 날 KST), JSON, TTL 26시간 (DB명세서 2장).
// GitHub는 회원당 하루 1회만 부른다(기능명세서 5장). 새벽 6시 일괄 갱신·기동 보충이 채우고, 판정이 못 찾으면 그때 한 번 더 부른다.
// 화면은 findLatest·findLatestAll만 쓰고, 본인 화면만 캐시가 없을 때 fillForView로 한 번 채운다(2026-12-05 PM 결정 D-a·D-b).
// getOrFetch·refresh는 일괄 갱신·판정·관리자 재시도용이다
@Service
public class GrassCacheService {

	private static final Logger log = LoggerFactory.getLogger(GrassCacheService.class);
	private static final ZoneId KST = ZoneId.of("Asia/Seoul");
	private static final String KEY_PREFIX = "grass:";
	// 24시간이면 갱신 직전에 비어 조회가 몰리므로 넉넉하게 둔다
	static final Duration TTL = Duration.ofHours(26);
	// 같은 회원의 동시 호출이 GitHub를 두 번 부르지 않게 회원 id로 나눈 잠금
	private static final int LOCK_STRIPES = 64;
	// 화면 채움이 동시에 부르는 GitHub 호출 상한(서버 전체)
	static final int VIEW_FETCH_PERMITS = 2;

	private final StringRedisTemplate redis;
	private final GrassClient grassClient;
	private final Clock clock;
	private final GrassSnapshotJson codec;
	private final GrassFetchFailures failures;
	private final ReentrantLock[] locks = new ReentrantLock[LOCK_STRIPES];
	private final Semaphore viewPermits = new Semaphore(VIEW_FETCH_PERMITS);

	public GrassCacheService(StringRedisTemplate redis, GrassClient grassClient, Clock clock,
			ObjectMapper objectMapper) {
		this(redis, grassClient, clock, objectMapper, new GrassFetchFailures(clock));
	}

	@Autowired
	public GrassCacheService(StringRedisTemplate redis, GrassClient grassClient, Clock clock,
			ObjectMapper objectMapper, GrassFetchFailures failures) {
		this.redis = redis;
		this.grassClient = grassClient;
		this.clock = clock;
		this.codec = new GrassSnapshotJson(objectMapper);
		this.failures = failures;
		for (int i = 0; i < LOCK_STRIPES; i++) {
			locks[i] = new ReentrantLock();
		}
	}

	public static String key(long memberId, LocalDate date) {
		return KEY_PREFIX + memberId + ":" + date;
	}

	// 기본 조회 구간의 시작일: 지난 주 월요일. 이번 주와 지난 주를 한 번에 덮어서 월요일 판정과 이번 주 화면이 같은 캐시를 쓴다
	public static LocalDate defaultFrom(LocalDate today) {
		return today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).minusWeeks(1);
	}

	// 화면용. 캐시만 읽는다: 오늘 것, 없으면 어제 것(갱신 직전까지 비지 않게 TTL이 26시간이다)
	public Optional<GrassSnapshot> findLatest(long memberId) {
		LocalDate today = today();
		return find(memberId, today).or(() -> find(memberId, today.minusDays(1)));
	}

	// 화면용 여러 회원. 회원마다 findLatest를 부른 것과 같고, Redis는 회원 수와 관계없이 MGET 두 번까지만 부른다.
	// 캐시가 없는 회원은 결과에 없다
	public Map<Long, GrassSnapshot> findLatestAll(Collection<Long> memberIds) {
		LocalDate today = today();
		List<Long> ids = memberIds.stream().distinct().toList();
		Map<Long, GrassSnapshot> found = findAll(ids, today);
		found.putAll(findAll(ids.stream().filter(id -> !found.containsKey(id)).toList(), today.minusDays(1)));
		return found;
	}

	public Optional<GrassSnapshot> find(long memberId, LocalDate date) {
		String json;
		try {
			json = redis.opsForValue().get(key(memberId, date));
		}
		catch (DataAccessException e) {
			// Redis 장애는 캐시가 없는 것으로 본다. 화면은 "잔디를 아직 못 불러왔어요"로 보이고 500이 나지 않는다
			log.warn("잔디 캐시를 읽지 못했어요 memberId={} type={}", memberId, e.getClass().getSimpleName());
			return Optional.empty();
		}
		return parse(memberId, date, json);
	}

	// 오늘 키의 상태
	public GrassCacheState todayState(long memberId) {
		return state(memberId, today());
	}

	// findLatest가 보는 오늘·어제 키의 상태. 하나라도 있으면 PRESENT, 읽지 못한 키가 있으면 UNREADABLE
	public GrassCacheState latestState(long memberId) {
		LocalDate today = today();
		GrassCacheState todayState = state(memberId, today);
		if (todayState == GrassCacheState.PRESENT) {
			return todayState;
		}
		GrassCacheState yesterday = state(memberId, today.minusDays(1));
		return todayState == GrassCacheState.UNREADABLE && yesterday == GrassCacheState.ABSENT
				? GrassCacheState.UNREADABLE
				: yesterday;
	}

	private GrassCacheState state(long memberId, LocalDate date) {
		String json;
		try {
			json = redis.opsForValue().get(key(memberId, date));
		}
		catch (DataAccessException e) {
			log.warn("잔디 캐시를 읽지 못했어요 memberId={} type={}", memberId, e.getClass().getSimpleName());
			return GrassCacheState.UNREADABLE;
		}
		return parse(memberId, date, json).isPresent() ? GrassCacheState.PRESENT : GrassCacheState.ABSENT;
	}

	// 본인 화면 채움: 오늘·어제 캐시가 확실히 없을 때만 GitHub를 한 번 불러 오늘 캐시를 채운다. 채웠으면 true.
	// 기다리지 않는다: 쿨다운 중·동시 호출 상한·같은 회원을 이미 부르는 중·Redis 장애면 부르지 않고 false (PM 결정 D-d).
	// 실패는 잡아서 쿨다운만 남기고 화면에는 캐시 없음으로 보이게 한다
	public boolean fillForView(long memberId, Long githubId, String githubLogin) {
		if (latestState(memberId) != GrassCacheState.ABSENT || failures.inCooldown(memberId, githubLogin)) {
			return false;
		}
		if (!viewPermits.tryAcquire()) {
			return false;
		}
		try {
			ReentrantLock lock = lockFor(memberId);
			if (!lock.tryLock()) {
				return false;
			}
			try {
				if (latestState(memberId) != GrassCacheState.ABSENT || failures.inCooldown(memberId, githubLogin)) {
					return false;
				}
				LocalDate today = today();
				fetchAndStore(memberId, githubId, githubLogin, defaultFrom(today), today);
				// 저장하지 못했으면 볼 때마다 다시 부르지 않게 쿨다운을 건다
				if (find(memberId, today).isEmpty()) {
					failures.recordFailure(memberId, githubLogin, HoldReason.API_ERROR);
					return false;
				}
				return true;
			}
			finally {
				lock.unlock();
			}
		}
		catch (GrassFetchException e) {
			log.warn("화면 잔디 채움 실패 memberId={} reason={}", memberId, e.failureKey());
			return false;
		}
		catch (RuntimeException e) {
			failures.recordFailure(memberId, githubLogin, HoldReason.API_ERROR);
			log.warn("화면 잔디 채움 실패 memberId={} type={}", memberId, e.getClass().getSimpleName());
			return false;
		}
		finally {
			viewPermits.release();
		}
	}

	private Map<Long, GrassSnapshot> findAll(List<Long> memberIds, LocalDate date) {
		Map<Long, GrassSnapshot> result = new HashMap<>();
		if (memberIds.isEmpty()) {
			return result;
		}
		List<String> values;
		try {
			values = redis.opsForValue().multiGet(memberIds.stream().map(id -> key(id, date)).toList());
		}
		catch (DataAccessException e) {
			// find와 같이 Redis 장애는 캐시가 없는 것으로 본다
			log.warn("잔디 캐시를 읽지 못했어요 members={} type={}", memberIds.size(), e.getClass().getSimpleName());
			return result;
		}
		if (values == null) {
			return result;
		}
		for (int i = 0; i < memberIds.size(); i++) {
			long memberId = memberIds.get(i);
			parse(memberId, date, values.get(i)).ifPresent(snapshot -> result.put(memberId, snapshot));
		}
		return result;
	}

	private Optional<GrassSnapshot> parse(long memberId, LocalDate date, String json) {
		if (json == null) {
			return Optional.empty();
		}
		try {
			return Optional.of(codec.read(json));
		}
		catch (JsonProcessingException | DateTimeParseException | IllegalArgumentException e) {
			// 깨진 캐시는 없는 것으로 보고 다음 조회가 덮어쓴다
			log.warn("잔디 캐시를 읽지 못했어요 key={}", key(memberId, date));
			return Optional.empty();
		}
	}

	// 오늘 캐시가 있으면 그것을, 없으면 GitHub를 한 번 불러 저장한다. 판정은 오늘 캐시만 쓴다(어제 것은 일요일 잔디가 빠질 수 있다)
	public GrassSnapshot getOrFetch(long memberId, String githubLogin) {
		return getOrFetchCovering(memberId, githubLogin, defaultFrom(today()));
	}

	public GrassSnapshot getOrFetch(long memberId, Long githubId, String githubLogin) {
		return getOrFetchCovering(memberId, githubId, githubLogin, defaultFrom(today()));
	}

	// requiredFrom부터 오늘까지 덮는 오늘 캐시를 돌려준다. 못 덮으면(서버가 오래 꺼졌다 뒤늦게 판정하는 경우) 더 넓게 다시 부른다
	public GrassSnapshot getOrFetchCovering(long memberId, String githubLogin, LocalDate requiredFrom) {
		return getOrFetchCovering(memberId, null, githubLogin, requiredFrom);
	}

	// githubId: 회원의 GitHub 숫자 id. 있으면 아이디의 현재 주인이 같은 계정인지 확인한다 (판정·일괄 갱신은 항상 넘긴다)
	public GrassSnapshot getOrFetchCovering(long memberId, Long githubId, String githubLogin, LocalDate requiredFrom) {
		LocalDate today = today();
		Optional<GrassSnapshot> cached = findCovering(memberId, today, requiredFrom);
		if (cached.isPresent()) {
			return cached.get();
		}
		ReentrantLock lock = lockFor(memberId);
		lock.lock();
		try {
			cached = findCovering(memberId, today, requiredFrom);
			if (cached.isPresent()) {
				return cached.get();
			}
			LocalDate from = requiredFrom.isBefore(defaultFrom(today)) ? requiredFrom : defaultFrom(today);
			return fetchAndStore(memberId, githubId, githubLogin, from, today);
		}
		finally {
			lock.unlock();
		}
	}

	// 캐시를 무시하고 다시 불러 덮어쓴다. 판정 보류 재시도·새벽 일괄 갱신이 쓴다
	public GrassSnapshot refresh(long memberId, String githubLogin) {
		return refresh(memberId, null, githubLogin);
	}

	public GrassSnapshot refresh(long memberId, Long githubId, String githubLogin) {
		LocalDate today = today();
		ReentrantLock lock = lockFor(memberId);
		lock.lock();
		try {
			return fetchAndStore(memberId, githubId, githubLogin, defaultFrom(today), today);
		}
		finally {
			lock.unlock();
		}
	}

	private Optional<GrassSnapshot> findCovering(long memberId, LocalDate today, LocalDate requiredFrom) {
		return find(memberId, today).filter(snapshot -> snapshot.covers(requiredFrom, today));
	}

	private GrassSnapshot fetchAndStore(long memberId, Long githubId, String githubLogin, LocalDate from,
			LocalDate today) {
		GrassSnapshot snapshot;
		try {
			List<GrassDay> days = grassClient.fetchDailyContributions(githubId, githubLogin, from, today);
			try {
				snapshot = new GrassSnapshot(memberId, from, today, LocalDateTime.now(clock.withZone(KST)), days);
			}
			catch (IllegalArgumentException e) {
				throw new GrassFetchException(HoldReason.API_ERROR, "잔디 조회 결과가 요청 구간과 맞지 않아요", e);
			}
		}
		catch (GrassFetchException e) {
			// 화면 채움 쿨다운과 프로필 잔디 상태가 이 기록을 본다
			failures.recordFailure(memberId, githubLogin, e.getReason());
			throw e;
		}
		failures.clear(memberId);
		store(snapshot, today);
		return snapshot;
	}

	// 저장이 실패해도 방금 받은 값은 돌려준다(다음 호출이 다시 부른다)
	private void store(GrassSnapshot snapshot, LocalDate today) {
		try {
			redis.opsForValue().set(key(snapshot.memberId(), today), codec.write(snapshot), TTL);
		}
		catch (JsonProcessingException | DataAccessException e) {
			log.warn("잔디 캐시를 저장하지 못했어요 memberId={} type={}", snapshot.memberId(), e.getClass().getSimpleName());
		}
	}

	private ReentrantLock lockFor(long memberId) {
		return locks[(int) Math.floorMod(memberId, (long) LOCK_STRIPES)];
	}

	private LocalDate today() {
		return LocalDate.now(clock.withZone(KST));
	}

}
