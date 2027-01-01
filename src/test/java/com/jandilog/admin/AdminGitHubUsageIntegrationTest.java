package com.jandilog.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import tools.jackson.databind.JsonNode;
import com.jandilog.common.github.GitHubCallCounter;
import com.jandilog.common.github.GitHubCallCounter.Kind;
import com.jandilog.common.github.GitHubCallUsageService;
import com.jandilog.common.time.TimeZones;
import com.jandilog.testsupport.admin.AdminIntegrationTest;

// GitHub 호출 기록: 시간별로 Redis에 더하고 관리자만 최근 7일을 읽는다 (기능명세서 9장).
// 다른 테스트의 호출과 섞이지 않게 먼 미래의 고정 시계를 쓴다
@ExtendWith(OutputCaptureExtension.class)
class AdminGitHubUsageIntegrationTest extends AdminIntegrationTest {

	private static final String USAGE = "{ adminGitHubUsage { hourlyBudget hours { hour budgetCalls graphqlCalls restCalls } } }";
	// 자정을 막 넘긴 시각. 날짜가 다른 키 두 개를 읽는다
	private static final LocalDateTime NOW = LocalDateTime.of(2042, 5, 7, 0, 20);

	@Value("${jandilog.grass.auto-refresh-hourly-limit}")
	private int hourlyBudget;
	@Autowired
	private GitHubCallCounter counter;
	@Autowired
	private GitHubCallUsageService usageService;

	@BeforeEach
	void fixClock() {
		usageService.flush();
		clearKeys();
		at(NOW);
	}

	@AfterEach
	void clearKeys() {
		redis.delete(redis.keys("githubcalls:2042*"));
	}

	private void at(LocalDateTime time) {
		clock.fixAt(hour(time));
	}

	private static Instant hour(LocalDateTime time) {
		return time.atZone(TimeZones.KST).toInstant();
	}

	private void add(LocalDateTime hour, Kind kind, long calls) {
		counter.add(hour(hour), kind, calls);
	}

	private JsonNode usage() {
		return dataOf(asAdmin(USAGE)).path("adminGitHubUsage");
	}

	@Test
	void 최근_7일을_시간별로_최신_순으로_보여준다() {
		LocalDateTime current = NOW.withMinute(0);
		add(current.minusHours(1), Kind.BUDGET, 412);
		add(current.minusHours(1), Kind.GRAPHQL, 430);
		add(current.minusHours(1), Kind.REST, 96);
		add(current.minusHours(167), Kind.GRAPHQL, 5);
		// 7일보다 오래된 시간
		add(current.minusHours(168), Kind.GRAPHQL, 9);

		JsonNode usage = usage();

		assertThat(usage.path("hourlyBudget").asInt()).isEqualTo(hourlyBudget);
		assertThat(usage.path("hours").toString()).isEqualTo("""
				[{"hour":"2042-05-07T00:00:00","budgetCalls":0,"graphqlCalls":0,"restCalls":0},\
				{"hour":"2042-05-06T23:00:00","budgetCalls":412,"graphqlCalls":430,"restCalls":96},\
				{"hour":"2042-04-30T01:00:00","budgetCalls":0,"graphqlCalls":5,"restCalls":0}]""");
		assertThat(redis.getExpire("githubcalls:20420506")).isBetween(8L * 86_400, 9L * 86_400);
	}

	@Test
	void 부르지_않은_시간도_서버가_켜져_있었으면_0으로_나온다() {
		at(NOW.minusHours(3));
		usageService.flush();
		at(NOW);

		// 사이의 두 시간은 기록이 없어 빠진다
		assertThat(usage().path("hours").findValuesAsString("hour")).containsExactly("2042-05-07T00:00:00",
				"2042-05-06T21:00:00");
		assertThat(usage().path("hours").get(1).path("graphqlCalls").asInt()).isZero();
	}

	@Test
	void 서버를_다시_켜도_그_시간의_값에_이어서_더한다() {
		LocalDateTime current = NOW.withMinute(0);
		add(current, Kind.GRAPHQL, 7);
		usageService.flushOnClose();

		GitHubCallCounter restarted = new GitHubCallCounter(clock);
		restarted.add(hour(current), Kind.GRAPHQL, 3);
		new GitHubCallUsageService(restarted, redis, clock).flush();

		assertThat(usage().path("hours").get(0).path("graphqlCalls").asInt()).isEqualTo(10);
	}

	@Test
	void 정시가_지나면_지난_한_시간을_로그_한_줄로_남긴다(CapturedOutput output) {
		add(NOW.withMinute(0).minusHours(1), Kind.BUDGET, 41);
		add(NOW.withMinute(0).minusHours(1), Kind.GRAPHQL, 43);

		usageService.logLastHour();

		assertThat(output).contains("GitHub 호출 2042-05-06 23시: 몫 41번, GraphQL 43번, REST 0번");
	}

	@Test
	@SuppressWarnings("unchecked")
	void Redis가_응답하지_않으면_메모리에_두었다가_다음에_더한다() {
		StringRedisTemplate broken = mock(StringRedisTemplate.class);
		HashOperations<String, Object, Object> hash = mock(HashOperations.class);
		when(broken.opsForHash()).thenReturn(hash);
		when(hash.increment(anyString(), any(), anyLong())).thenThrow(new RedisConnectionFailureException("끊김"));
		GitHubCallCounter own = new GitHubCallCounter(clock);
		own.add(hour(NOW.withMinute(0)), Kind.REST, 4);

		new GitHubCallUsageService(own, broken, clock).flush();
		new GitHubCallUsageService(own, redis, clock).flush();

		assertThat(usage().path("hours").get(0).path("restCalls").asInt()).isEqualTo(4);
	}

	@Test
	void 관리자만_본다() {
		long member = activeMember();

		assertThat(List.of(asMember(member, USAGE, Map.of()).rawBody(), graphQl.post(null, USAGE, Map.of()).rawBody()))
				.satisfiesExactly(body -> assertThat(body).contains("FORBIDDEN").doesNotContain("hourlyBudget"),
						body -> assertThat(body).contains("UNAUTHENTICATED").doesNotContain("hourlyBudget"));
	}

}
