package com.jandilog.profile.github;

import static com.jandilog.common.time.TimeZones.KST;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import com.jandilog.common.time.KstFormats;
import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.service.GrassCacheState;
import com.jandilog.judgment.service.GrassFetchException;
import com.jandilog.judgment.service.GrassFetchFailures;

// 프로필 GitHub 공개 정보 캐시 (2026-12-12 사용자 결정). Redis githubprofile:{memberId}, JSON, TTL 26시간(잔디 이력과 같음).
// 새벽 6시 일괄 갱신·로그인 채우기·캐시 없을 때 프로필 조회가 refresh를 부른다.
// 실패는 잔디와 따로 서버 메모리에 남긴다(같은 GrassFetchFailures 규칙: 10분 쿨다운, 아이디가 바뀌면 없는 것으로 봄)
@Service
public class GitHubProfileCacheService {

	private static final Logger log = LoggerFactory.getLogger(GitHubProfileCacheService.class);
	private static final String KEY_PREFIX = "githubprofile:";
	static final Duration TTL = Duration.ofHours(26);

	// 그사이 새로 받은 값을 옛 값으로 덮지 않게 읽은 값 그대로일 때만 바꾼다. TTL은 그대로 둔다
	private static final RedisScript<Long> REPLACE_IF_SAME = new DefaultRedisScript<>("""
			if redis.call('GET', KEYS[1]) ~= ARGV[1] then
			  return 0
			end
			redis.call('SET', KEYS[1], ARGV[2], 'KEEPTTL')
			return 1
			""", Long.class);

	private final StringRedisTemplate redis;
	private final GitHubProfileClient client;
	private final Clock clock;
	private final ObjectMapper objectMapper;
	private final GrassFetchFailures failures;

	public GitHubProfileCacheService(StringRedisTemplate redis, GitHubProfileClient client, Clock clock,
			ObjectMapper objectMapper) {
		this.redis = redis;
		this.client = client;
		this.clock = clock;
		this.objectMapper = objectMapper;
		this.failures = new GrassFetchFailures(clock);
	}

	public static String key(long memberId) {
		return KEY_PREFIX + memberId;
	}

	// 한 번 읽은 결과. PRESENT일 때만 snapshot이 있다
	public record Lookup(GrassCacheState state, GitHubProfileSnapshot snapshot) {
	}

	// Redis를 읽지 못하면 UNREADABLE, 없거나 깨졌으면 ABSENT
	public Lookup lookup(long memberId) {
		String json;
		try {
			json = redis.opsForValue().get(key(memberId));
		}
		catch (DataAccessException e) {
			log.warn("GitHub 프로필 캐시를 읽지 못했어요 memberId={} type={}", memberId, e.getClass().getSimpleName());
			return new Lookup(GrassCacheState.UNREADABLE, null);
		}
		if (json == null) {
			return new Lookup(GrassCacheState.ABSENT, null);
		}
		try {
			GitHubProfileSnapshot snapshot = objectMapper.readValue(json, GitHubProfileSnapshot.class);
			if (snapshot == null || snapshot.memberId() != memberId) {
				return new Lookup(GrassCacheState.ABSENT, null);
			}
			return new Lookup(GrassCacheState.PRESENT, snapshot);
		}
		catch (JacksonException | IllegalArgumentException e) {
			log.warn("GitHub 프로필 캐시를 읽지 못했어요 key={}", key(memberId));
			return new Lookup(GrassCacheState.ABSENT, null);
		}
	}

	// GitHub에서 다시 불러 덮어쓴다. 실패하면 캐시는 그대로 두고 실패를 남긴 뒤 GrassFetchException.
	// 저장이 실패해도 받은 값은 돌려준다
	public GitHubProfileSnapshot refresh(long memberId, Long githubId, String githubLogin) {
		GitHubProfileData data;
		try {
			data = client.fetch(githubId, githubLogin);
		}
		catch (GrassFetchException e) {
			failures.recordFailure(memberId, githubLogin, e.getReason());
			throw e;
		}
		catch (RuntimeException e) {
			failures.recordFailure(memberId, githubLogin, HoldReason.API_ERROR);
			throw new GrassFetchException(HoldReason.API_ERROR, "GitHub 프로필 조회에 실패했어요", e);
		}
		failures.clear(memberId);
		GitHubProfileSnapshot snapshot = new GitHubProfileSnapshot(memberId,
				KstFormats.of(LocalDateTime.now(clock.withZone(KST))), data);
		try {
			redis.opsForValue().set(key(memberId), objectMapper.writeValueAsString(snapshot), TTL);
		}
		catch (JacksonException | DataAccessException e) {
			log.warn("GitHub 프로필 캐시를 저장하지 못했어요 memberId={} type={}", memberId, e.getClass().getSimpleName());
		}
		return snapshot;
	}

	// 지워졌거나 비공개로 바뀐 레포를 레포 목록 · 고정 레포에서 뺀다. Redis 장애는 DataAccessException 그대로 올린다
	public void removeRepository(long memberId, String nameWithOwner) {
		String json = redis.opsForValue().get(key(memberId));
		if (json == null) {
			return;
		}
		try {
			GitHubProfileSnapshot snapshot = objectMapper.readValue(json, GitHubProfileSnapshot.class);
			redis.execute(REPLACE_IF_SAME, List.of(key(memberId)), json, objectMapper.writeValueAsString(
					new GitHubProfileSnapshot(snapshot.memberId(), snapshot.fetchedAt(),
							snapshot.data().withoutRepository(nameWithOwner))));
		}
		catch (JacksonException e) {
			log.warn("GitHub 프로필 캐시에서 레포를 빼지 못했어요 memberId={}", memberId);
		}
	}

	// 같은 아이디로 최근 10분 안에 실패했는가
	public boolean inCooldown(long memberId, String githubLogin) {
		return failures.inCooldown(memberId, githubLogin);
	}

	// 같은 아이디로 부른 마지막 조회가 아이디 변경으로 실패했는가
	public boolean identityMismatch(long memberId, String githubLogin) {
		return failures.lastFailure(memberId, githubLogin)
				.filter(reason -> reason == HoldReason.IDENTITY_MISMATCH)
				.isPresent();
	}

}
