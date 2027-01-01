package com.jandilog.judgment.service;

import static com.jandilog.common.time.TimeZones.KST;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.dto.GrassDay;
import com.jandilog.judgment.dto.GrassSnapshot;

// 프로필 잔디 전체 이력 캐시 (2026-10-31 사용자 지시). Redis grasshistory:{memberId}, 값은 판정 캐시와 같은 JSON, TTL 26시간.
// 판정·이번 주 화면은 기존 grass: 캐시(지난 주 월요일~오늘)를 그대로 쓰고 이 캐시는 프로필·활동 내역 그래프·주간 활동의 지난 주가 읽는다.
// 화면은 캐시만 읽고 GitHub를 부르지 않는다. refresh는 새벽 일괄 갱신(GrassHistoryScheduler)·기동 보충·로그인 때 채우기·[새로고침]이 쓰고,
// 최근 구간 날짜는 자동 갱신과 [새로고침]이 mergeRecent로 바꾼다. 자동 갱신은 1시간에 한 번 최근 1년도 refreshYear로 바꾼다
@Service
public class GrassHistoryCacheService {

	private static final Logger log = LoggerFactory.getLogger(GrassHistoryCacheService.class);
	private static final String KEY_PREFIX = "grasshistory:";
	static final Duration TTL = GrassCacheService.TTL;

	private final StringRedisTemplate redis;
	private final GrassHistoryClient historyClient;
	private final Clock clock;
	private final GrassSnapshotJson codec;

	public GrassHistoryCacheService(StringRedisTemplate redis, GrassHistoryClient historyClient, Clock clock,
			ObjectMapper objectMapper) {
		this.redis = redis;
		this.historyClient = historyClient;
		this.clock = clock;
		this.codec = new GrassSnapshotJson(objectMapper);
	}

	public static String key(long memberId) {
		return KEY_PREFIX + memberId;
	}

	// 한 번 읽은 결과. PRESENT일 때만 snapshot이 있다
	public record Lookup(GrassCacheState state, GrassSnapshot snapshot) {
	}

	// 캐시가 없거나 Redis를 읽지 못하거나 값이 깨졌으면 빈 값
	public Optional<GrassSnapshot> find(long memberId) {
		return Optional.ofNullable(lookup(memberId).snapshot());
	}

	// GitHub 가입일(UTC 일자). 전체 이력의 첫 날이고 전체 이력이 없으면 null.
	// 2주 캐시의 첫 날은 가입일이 아니므로 find·lookup으로 읽은 전체 이력만 넘긴다 (2026-12-27 사용자 결정)
	public static LocalDate joinedOn(Optional<GrassSnapshot> history) {
		return history.map(GrassSnapshot::from).orElse(null);
	}

	// 기동 보충이 채울지 정할 때 쓴다. Redis를 읽지 못하면 UNREADABLE, 값이 깨졌으면 ABSENT
	public GrassCacheState state(long memberId) {
		return lookup(memberId).state();
	}

	// Redis를 한 번만 읽어 상태와 값을 함께 돌려준다. 본인 프로필은 ABSENT일 때만 채운다
	public Lookup lookup(long memberId) {
		String json;
		try {
			json = redis.opsForValue().get(key(memberId));
		}
		catch (DataAccessException e) {
			log.warn("잔디 전체 이력 캐시를 읽지 못했어요 memberId={} type={}", memberId, e.getClass().getSimpleName());
			return new Lookup(GrassCacheState.UNREADABLE, null);
		}
		return parse(memberId, json)
				.map(snapshot -> new Lookup(GrassCacheState.PRESENT, snapshot))
				.orElseGet(() -> new Lookup(GrassCacheState.ABSENT, null));
	}

	private Optional<GrassSnapshot> parse(long memberId, String json) {
		if (json == null) {
			return Optional.empty();
		}
		try {
			return Optional.of(codec.read(json));
		}
		catch (JacksonException | DateTimeParseException | IllegalArgumentException e) {
			log.warn("잔디 전체 이력 캐시를 읽지 못했어요 key={}", key(memberId));
			return Optional.empty();
		}
	}

	// 최근 구간을 다시 받은 값으로 전체 이력의 그 날짜만 바꿔 저장한다 (2026-12-12 사용자 결정, 잔디 최신화).
	// 캐시가 없거나 읽지 못했거나 두 구간 사이가 비면 손대지 않는다. 가입일 앞 날짜는 넣지 않는다. 합쳤으면 true
	public boolean mergeRecent(long memberId, GrassSnapshot recent) {
		Lookup current = lookup(memberId);
		if (current.state() != GrassCacheState.PRESENT) {
			return false;
		}
		GrassSnapshot history = current.snapshot();
		if (recent.from().isAfter(history.to().plusDays(1)) || recent.to().isBefore(history.from())) {
			return false;
		}
		GrassSnapshot merged;
		try {
			merged = merge(history, recent);
		}
		catch (IllegalArgumentException e) {
			log.warn("잔디 전체 이력을 합치지 못했어요 memberId={}", memberId);
			return false;
		}
		try {
			redis.opsForValue().set(key(memberId), codec.write(merged), TTL);
			return true;
		}
		catch (JacksonException | DataAccessException e) {
			log.warn("잔디 전체 이력 캐시를 저장하지 못했어요 memberId={} type={}", memberId, e.getClass().getSimpleName());
			return false;
		}
	}

	// 구간 밖은 history 값, 구간 안은 recent 값. 끝 날짜는 둘 중 늦은 날, 갱신 시각은 recent 것
	static GrassSnapshot merge(GrassSnapshot history, GrassSnapshot recent) {
		LocalDate to = recent.to().isAfter(history.to()) ? recent.to() : history.to();
		List<GrassDay> days = new ArrayList<>();
		for (GrassDay day : history.days()) {
			if (day.date().isBefore(recent.from())) {
				days.add(day);
			}
		}
		for (GrassDay day : recent.days()) {
			if (!day.date().isBefore(history.from())) {
				days.add(day);
			}
		}
		for (GrassDay day : history.days()) {
			if (day.date().isAfter(recent.to())) {
				days.add(day);
			}
		}
		return new GrassSnapshot(history.memberId(), history.from(), to, recent.fetchedAt(), days);
	}

	// 최근 1년(가입한 지 1년이 안 됐으면 가입일부터)을 호출 한 번으로 다시 받아 그 날짜만 바꾼다
	// (2027-01-01 사용자 결정). 합쳤으면 true, 캐시가 없거나 읽지 못하면 부르지 않고 false
	public boolean refreshYear(long memberId, Long githubId, String githubLogin) {
		Lookup current = lookup(memberId);
		if (current.state() != GrassCacheState.PRESENT) {
			return false;
		}
		LocalDate today = LocalDate.now(clock.withZone(KST));
		LocalDate yearAgo = today.minusYears(1).plusDays(1);
		LocalDate joined = current.snapshot().from();
		LocalDate from = joined.isAfter(yearAgo) ? joined : yearAgo;
		if (from.isAfter(today)) {
			return false;
		}
		List<GrassDay> days = historyClient.fetchYearDailyContributions(githubId, githubLogin, from, today);
		GrassSnapshot year;
		try {
			year = new GrassSnapshot(memberId, from, today, LocalDateTime.now(clock.withZone(KST)), days);
		}
		catch (IllegalArgumentException e) {
			throw new GrassFetchException(HoldReason.API_ERROR, "최근 1년 잔디가 요청 구간과 맞지 않아요", e);
		}
		return mergeRecent(memberId, year);
	}

	// GitHub에서 가입일~오늘을 다시 불러 덮어쓴다. 저장이 실패해도 받은 값은 돌려준다
	public GrassSnapshot refresh(long memberId, Long githubId, String githubLogin) {
		LocalDate today = LocalDate.now(clock.withZone(KST));
		List<GrassDay> days = historyClient.fetchAllDailyContributions(githubId, githubLogin, today);
		if (days.isEmpty()) {
			throw new GrassFetchException(HoldReason.API_ERROR, "잔디 전체 이력이 비었어요");
		}
		GrassSnapshot snapshot;
		try {
			snapshot = new GrassSnapshot(memberId, days.get(0).date(), today, LocalDateTime.now(clock.withZone(KST)),
					days);
		}
		catch (IllegalArgumentException e) {
			throw new GrassFetchException(HoldReason.API_ERROR, "잔디 전체 이력이 요청 구간과 맞지 않아요", e);
		}
		try {
			redis.opsForValue().set(key(memberId), codec.write(snapshot), TTL);
		}
		catch (JacksonException | DataAccessException e) {
			log.warn("잔디 전체 이력 캐시를 저장하지 못했어요 memberId={} type={}", memberId, e.getClass().getSimpleName());
		}
		return snapshot;
	}

}
