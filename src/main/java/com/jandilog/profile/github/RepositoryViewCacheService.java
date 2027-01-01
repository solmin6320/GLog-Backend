package com.jandilog.profile.github;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

// 레포 첫 화면 캐시. Redis 해시 repoview:{memberId}, 필드 = 레포 이름, 값 = JSON, TTL 26시간(회원 단위).
// 없어진 레포를 SCAN 없이 지우려고 해시로 둔다. Redis 장애는 DataAccessException 그대로 올린다
@Service
public class RepositoryViewCacheService {

	private static final Logger log = LoggerFactory.getLogger(RepositoryViewCacheService.class);
	private static final String KEY_PREFIX = "repoview:";
	static final Duration TTL = Duration.ofHours(26);
	// 레포 하나의 JSON 상한(UTF-8 바이트). 제어 문자는 JSON에서 6바이트로 늘어나 README 상한만으로는 막지 못한다
	public static final int MAX_BYTES = 256 * 1024;

	// 저장과 만료를 한 번에 해서 TTL 없는 키가 남지 않게 한다
	private static final RedisScript<Long> SAVE = new DefaultRedisScript<>("""
			redis.call('HSET', KEYS[1], ARGV[1], ARGV[2])
			return redis.call('EXPIRE', KEYS[1], ARGV[3])
			""", Long.class);

	// 하나만 바꾼다. 다른 레포가 정한 시간보다 오래 남지 않게 TTL은 키가 없을 때만 건다
	private static final RedisScript<Long> SAVE_ONE = new DefaultRedisScript<>("""
			redis.call('HSET', KEYS[1], ARGV[1], ARGV[2])
			if redis.call('TTL', KEYS[1]) < 0 then
			  redis.call('EXPIRE', KEYS[1], ARGV[3])
			end
			return 1
			""", Long.class);

	private final StringRedisTemplate redis;
	private final ObjectMapper objectMapper;

	public RepositoryViewCacheService(StringRedisTemplate redis, ObjectMapper objectMapper) {
		this.redis = redis;
		this.objectMapper = objectMapper;
	}

	public static String key(long memberId) {
		return KEY_PREFIX + memberId;
	}

	// 없거나 깨졌으면 empty
	public Optional<RepositoryViewSnapshot> find(long memberId, String name) {
		String json = redis.<String, String>opsForHash().get(key(memberId), name);
		if (json == null) {
			return Optional.empty();
		}
		try {
			return Optional.ofNullable(objectMapper.readValue(json, RepositoryViewSnapshot.class));
		}
		catch (JacksonException e) {
			log.warn("레포 첫 화면 캐시를 읽지 못했어요 memberId={}", memberId);
			return Optional.empty();
		}
	}

	// 상한을 넘으면 README 글을 비우고, 그래도 넘으면 이전 값까지 지우고 false
	public boolean save(long memberId, String name, RepositoryViewSnapshot snapshot) {
		return save(SAVE, memberId, name, snapshot);
	}

	// 회원의 다른 레포 TTL은 늘리지 않는다
	public boolean saveOne(long memberId, String name, RepositoryViewSnapshot snapshot) {
		return save(SAVE_ONE, memberId, name, snapshot);
	}

	private boolean save(RedisScript<Long> script, long memberId, String name, RepositoryViewSnapshot snapshot) {
		String json = write(snapshot);
		if (exceeds(json)) {
			json = write(snapshot.withoutReadmeText());
		}
		if (exceeds(json)) {
			delete(memberId, name);
			return false;
		}
		redis.execute(script, List.of(key(memberId)), name, json, Long.toString(TTL.toSeconds()));
		return true;
	}

	private static boolean exceeds(String json) {
		return json.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES;
	}

	private String write(RepositoryViewSnapshot snapshot) {
		try {
			return objectMapper.writeValueAsString(snapshot);
		}
		catch (JacksonException e) {
			throw new IllegalStateException("레포 첫 화면을 JSON으로 바꾸지 못했어요", e);
		}
	}

	public void delete(long memberId, String name) {
		redis.opsForHash().delete(key(memberId), name);
	}

	// 지금 공개인 레포만 남기고 TTL을 다시 26시간으로 늘린다. 지운 수를 준다
	public int keepOnly(long memberId, Collection<String> names) {
		String key = key(memberId);
		Object[] gone = redis.opsForHash().keys(key).stream().filter(name -> !names.contains(name)).toArray();
		if (gone.length > 0) {
			redis.opsForHash().delete(key, gone);
		}
		redis.expire(key, TTL);
		return gone.length;
	}

}
