package com.jandilog.profile.github;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

// 레포 정보 캐시. Redis 해시 repoinfo:{memberId}, 필드 = owner/name, 값 = JSON, TTL 26시간(회원 단위).
// 회원 것을 통째로 바꿔 목록에서 빠진 레포가 남지 않는다. Redis 장애는 DataAccessException 그대로 올린다
@Service
public class RepositoryInfoCacheService {

	private static final Logger log = LoggerFactory.getLogger(RepositoryInfoCacheService.class);
	private static final String KEY_PREFIX = "repoinfo:";
	static final Duration TTL = Duration.ofHours(26);

	private static final RedisScript<Long> REPLACE = new DefaultRedisScript<>("""
			redis.call('DEL', KEYS[1])
			for i = 2, #ARGV, 2 do
			  redis.call('HSET', KEYS[1], ARGV[i], ARGV[i + 1])
			end
			return redis.call('EXPIRE', KEYS[1], ARGV[1])
			""", Long.class);

	private final StringRedisTemplate redis;
	private final ObjectMapper objectMapper;

	public RepositoryInfoCacheService(StringRedisTemplate redis, ObjectMapper objectMapper) {
		this.redis = redis;
		this.objectMapper = objectMapper;
	}

	public static String key(long memberId) {
		return KEY_PREFIX + memberId;
	}

	// 없거나 깨졌으면 empty
	public Optional<RepositoryInfo> find(long memberId, String nameWithOwner) {
		String json = redis.<String, String>opsForHash().get(key(memberId), nameWithOwner);
		if (json == null) {
			return Optional.empty();
		}
		try {
			return Optional.ofNullable(objectMapper.readValue(json, RepositoryInfo.class));
		}
		catch (JacksonException e) {
			log.warn("레포 정보 캐시를 읽지 못했어요 memberId={}", memberId);
			return Optional.empty();
		}
	}

	public void replaceAll(long memberId, Map<String, RepositoryInfo> infos) {
		List<String> args = new ArrayList<>();
		args.add(Long.toString(TTL.toSeconds()));
		infos.forEach((nameWithOwner, info) -> {
			args.add(nameWithOwner);
			args.add(write(info));
		});
		redis.execute(REPLACE, List.of(key(memberId)), args.toArray());
	}

	public void delete(long memberId) {
		redis.delete(key(memberId));
	}

	private String write(RepositoryInfo info) {
		try {
			return objectMapper.writeValueAsString(info);
		}
		catch (JacksonException e) {
			throw new IllegalStateException("레포 정보를 JSON으로 바꾸지 못했어요", e);
		}
	}

}
