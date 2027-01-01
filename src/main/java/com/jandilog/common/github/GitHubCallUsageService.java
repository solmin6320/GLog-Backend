package com.jandilog.common.github;

import static com.jandilog.common.time.TimeZones.KST;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.jandilog.common.github.GitHubCallCounter.Key;
import com.jandilog.common.github.GitHubCallCounter.Kind;

// GitHub 호출 수를 시간마다 남긴다 (2027-01-02 사용자 결정, 기능명세서 9장).
// Redis 해시 githubcalls:{yyyyMMdd}(KST)의 필드 {HH}:{종류}에 1분마다 더하고, 정시가 지나면 지난 한 시간을 로그 한 줄로 남긴다.
// 더하기라서 서버를 다시 켜도 그 시간의 값이 이어진다
@Service
public class GitHubCallUsageService {

	static final String KEY_PREFIX = "githubcalls:";
	// 관리자 화면에 보이는 기간
	static final int DAYS = 7;
	// 7일 전 시각이 든 날까지 남도록 하루를 더한다
	static final Duration KEY_TTL = Duration.ofDays(DAYS + 2);

	private static final Logger log = LoggerFactory.getLogger(GitHubCallUsageService.class);
	private static final DateTimeFormatter HOUR = DateTimeFormatter.ofPattern("HH");

	private final GitHubCallCounter counter;
	private final StringRedisTemplate redis;
	private final Clock clock;

	public GitHubCallUsageService(GitHubCallCounter counter, StringRedisTemplate redis, Clock clock) {
		this.counter = counter;
		this.redis = redis;
		this.clock = clock;
	}

	// 메모리에 센 값을 Redis에 더한다. 실패한 값은 메모리에 되돌려 다음에 다시 더한다
	@Scheduled(fixedDelayString = "${jandilog.github-usage.flush-interval:60000}",
			initialDelayString = "${jandilog.github-usage.flush-interval:60000}")
	public void flush() {
		Map<Key, Long> rest = new HashMap<>(counter.drain());
		// 부르지 않은 시간도 0으로 적는다. 적힌 것이 없으면 기록을 시작하기 전이거나 서버가 꺼져 있던 시간이다
		rest.putIfAbsent(new Key(currentHour().toInstant(), Kind.GRAPHQL), 0L);
		try {
			for (Key key : List.copyOf(rest.keySet())) {
				ZonedDateTime hour = key.hour().atZone(KST);
				String redisKey = redisKey(hour.toLocalDate());
				redis.opsForHash().increment(redisKey, field(hour, key.kind()), rest.get(key));
				rest.remove(key);
				redis.expire(redisKey, KEY_TTL);
			}
		}
		catch (RuntimeException e) {
			rest.forEach((key, calls) -> counter.add(key.hour(), key.kind(), calls));
			log.warn("GitHub 호출 수를 남기지 못했어요. 다음에 다시 해요. type={}", e.getClass().getSimpleName());
		}
	}

	// 매시 5초에 지난 한 시간을 로그로 남긴다
	@Scheduled(cron = "${jandilog.github-usage.log-cron:5 0 * * * *}", zone = "Asia/Seoul")
	public void logLastHour() {
		flush();
		try {
			ZonedDateTime hour = currentHour().minusHours(1);
			GitHubCallUsage usage = read(hour, redis.<String, String>opsForHash().entries(redisKey(hour.toLocalDate())));
			log.info("GitHub 호출 {} {}시: 몫 {}번, GraphQL {}번, REST {}번", hour.toLocalDate(), HOUR.format(hour),
					usage.budgetCalls(), usage.graphqlCalls(), usage.restCalls());
		}
		catch (RuntimeException e) {
			log.warn("지난 시간의 GitHub 호출 수를 읽지 못했어요. type={}", e.getClass().getSimpleName());
		}
	}

	// 서버를 끌 때 남은 값을 옮긴다. Redis 연결은 이 이벤트 뒤에 닫힌다
	@EventListener(ContextClosedEvent.class)
	public void flushOnClose() {
		flush();
	}

	// 최근 7일의 시간별 값, 최신 순. 기록이 없는 시간은 빠진다
	public List<GitHubCallUsage> recent() {
		flush();
		ZonedDateTime now = currentHour();
		Map<LocalDate, Map<String, String>> days = new HashMap<>();
		List<GitHubCallUsage> usages = new ArrayList<>();
		for (int i = 0; i < DAYS * 24; i++) {
			ZonedDateTime hour = now.minusHours(i);
			Map<String, String> day = days.computeIfAbsent(hour.toLocalDate(),
					date -> redis.<String, String>opsForHash().entries(redisKey(date)));
			if (Arrays.stream(Kind.values()).anyMatch(kind -> day.containsKey(field(hour, kind)))) {
				usages.add(read(hour, day));
			}
		}
		return usages;
	}

	private ZonedDateTime currentHour() {
		return clock.instant().atZone(KST).truncatedTo(ChronoUnit.HOURS);
	}

	private static GitHubCallUsage read(ZonedDateTime hour, Map<String, String> day) {
		Instant at = hour.toInstant();
		return new GitHubCallUsage(at, count(day, hour, Kind.BUDGET), count(day, hour, Kind.GRAPHQL),
				count(day, hour, Kind.REST));
	}

	private static int count(Map<String, String> day, ZonedDateTime hour, Kind kind) {
		return Math.max(0, Integer.parseInt(day.getOrDefault(field(hour, kind), "0")));
	}

	static String redisKey(LocalDate day) {
		return KEY_PREFIX + DateTimeFormatter.BASIC_ISO_DATE.format(day);
	}

	private static String field(ZonedDateTime hour, Kind kind) {
		return HOUR.format(hour) + ":" + kind.name().toLowerCase();
	}

}
