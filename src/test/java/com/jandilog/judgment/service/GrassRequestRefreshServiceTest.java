package com.jandilog.judgment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.jandilog.member.domain.Member;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.testsupport.auth.MutableClock;
import com.jandilog.testsupport.judgment.FakeGrassClient;

// 요청마다 본인 잔디 확인 (2026-12-23 사용자 결정): 2분마다 온 요청, 5초 간격, 자정, 기록 상한, Redis 장애
class GrassRequestRefreshServiceTest {

	private static final ZoneId KST = ZoneId.of("Asia/Seoul");
	// 수요일
	private static final LocalDateTime NOW = LocalDateTime.of(2026, 10, 14, 12, 0);
	private static final LocalDate TODAY = NOW.toLocalDate();
	private static final long MEMBER_ID = 7L;

	private final Map<String, String> store = new HashMap<>();
	private final AtomicInteger redisReads = new AtomicInteger();
	private final MutableClock clock = new MutableClock();
	private final FakeGrassClient github = new FakeGrassClient();
	private ValueOperations<String, String> operations;
	private GrassCacheService cache;
	private GrassAutoRefreshService autoRefresh;
	private GrassRequestRefreshService service;

	@BeforeEach
	@SuppressWarnings("unchecked")
	void setUp() {
		at(NOW);
		ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		operations = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(operations);
		when(operations.get(anyString())).thenAnswer(call -> {
			redisReads.incrementAndGet();
			return store.get(call.<String>getArgument(0));
		});
		doAnswer(call -> store.put(call.getArgument(0), call.getArgument(1))).when(operations)
				.set(anyString(), anyString(), any(Duration.class));
		GrassFetchFailures failures = new GrassFetchFailures(clock);
		cache = new GrassCacheService(redis, github, clock, objectMapper, failures);
		MemberRepository members = mock(MemberRepository.class);
		when(members.findById(anyLong())).thenReturn(Optional.of(
				Member.createActive(1007L, "user7", "회원7", LocalDateTime.of(2026, 1, 1, 0, 0))));
		autoRefresh = new GrassAutoRefreshService(members, cache,
				new GrassHistoryCacheService(redis, mock(GrassHistoryClient.class), clock, objectMapper), failures,
				new GrassMondayFreeze(clock, "0 0 7 * * MON"), clock, 3000, inline());
		service = new GrassRequestRefreshService(cache, autoRefresh, clock, inline());
	}

	// 맡긴 작업을 부른 스레드에서 바로 돌린다
	private static ExecutorService inline() {
		ExecutorService executor = mock(ExecutorService.class, withSettings().stubOnly());
		doAnswer(call -> {
			call.<Runnable>getArgument(0).run();
			return null;
		}).when(executor).execute(any());
		return executor;
	}

	private void at(LocalDateTime kst) {
		clock.fixAt(kst.atZone(KST).toInstant());
	}

	// 지금 받은 캐시를 넣고 GitHub 호출 수를 0으로 되돌린다
	private void cacheFetchedNow() {
		cache.refresh(MEMBER_ID, 1007L, "user7");
		github.reset();
	}

	// GitHub 응답에 seconds초가 걸리게 한다
	private void githubTakes(long seconds) {
		github.respondWith((login, from, to, call) -> {
			clock.fixAt(clock.instant().plusSeconds(seconds));
			return FakeGrassClient.uniform(from, to, call);
		});
	}

	private int callsForPings(long githubSeconds, int pings) {
		at(NOW);
		cacheFetchedNow();
		githubTakes(githubSeconds);
		for (int ping = 1; ping <= pings; ping++) {
			at(NOW.plusMinutes(2L * ping));
			service.onRequest(MEMBER_ID);
		}
		return github.callCount();
	}

	@Test
	void 정확히_2분마다_온_요청은_GitHub_응답이_10초_걸려도_매번_갱신한다() {
		assertThat(callsForPings(0, 30)).isEqualTo(30);
		assertThat(callsForPings(1, 30)).isEqualTo(30);
		assertThat(callsForPings(10, 30)).isEqualTo(30);
	}

	@Test
	void 다른_요청이_직전에_확인했어도_2분째_요청이_갱신한다() {
		cacheFetchedNow();
		// 여유 20초를 뺀 100초 바로 앞에서 확인한다
		at(NOW.plusSeconds(100));
		service.onRequest(MEMBER_ID);
		assertThat(github.callCount()).isZero();

		at(NOW.plusSeconds(105));
		service.onRequest(MEMBER_ID);
		assertThat(github.callCount()).isEqualTo(1);
	}

	@Test
	void 쉬지_않고_요청해도_GitHub는_1시간에_36번까지고_Redis는_5초에_한_번만_확인한다() {
		cacheFetchedNow();
		redisReads.set(0);
		for (int second = 1; second <= 3600; second++) {
			at(NOW.plusSeconds(second));
			service.onRequest(MEMBER_ID);
		}
		assertThat(github.callCount()).isBetween(30, 36);
		// 확인 720번과 갱신마다 몇 번
		assertThat(redisReads.get()).isBetween(720, 1000);
	}

	@Test
	void 간격_안이어도_자정이_지나면_바로_확인해_갱신한다() {
		LocalDateTime midnight = TODAY.plusDays(1).atStartOfDay();
		at(midnight.minusSeconds(30));
		cacheFetchedNow();
		at(midnight.minusSeconds(1));
		service.onRequest(MEMBER_ID);
		assertThat(github.callCount()).isZero();

		at(midnight.plusSeconds(1));
		service.onRequest(MEMBER_ID);
		service.onRequest(MEMBER_ID);

		assertThat(github.callCount()).isEqualTo(1);
		assertThat(cache.findLatest(MEMBER_ID).orElseThrow().to()).isEqualTo(TODAY.plusDays(1));
	}

	@Test
	void 캐시가_없으면_채우지_않는다() {
		service.onRequest(MEMBER_ID);

		assertThat(github.callCount()).isZero();
		assertThat(store).isEmpty();
	}

	@Test
	void Redis_장애와_확인_중_예외는_요청으로_올라오지_않는다() {
		cacheFetchedNow();
		at(NOW.plusMinutes(5));
		when(operations.get(anyString())).thenThrow(new RedisConnectionFailureException("장애"));
		assertThatCode(() -> service.onRequest(MEMBER_ID)).doesNotThrowAnyException();
		assertThat(github.callCount()).isZero();

		GrassCacheService broken = mock(GrassCacheService.class);
		when(broken.findLatest(MEMBER_ID)).thenThrow(new IllegalStateException("예상 못한 오류"));
		GrassRequestRefreshService failing = new GrassRequestRefreshService(broken, autoRefresh, clock, inline());
		assertThatCode(() -> failing.onRequest(MEMBER_ID)).doesNotThrowAnyException();
	}

	@Test
	void 부른_스레드에서는_Redis를_읽지_않는다() {
		ExecutorService holding = mock(ExecutorService.class);
		new GrassRequestRefreshService(cache, autoRefresh, clock, holding).onRequest(MEMBER_ID);

		verify(holding).execute(any());
		verify(operations, never()).get(anyString());
	}

	@Test
	void 대기열이_차서_버렸으면_간격을_기다리지_않고_다음_요청이_다시_맡긴다() {
		cacheFetchedNow();
		at(NOW.plusMinutes(5));
		ExecutorService full = inline();
		doThrow(new RejectedExecutionException()).doAnswer(call -> {
			call.<Runnable>getArgument(0).run();
			return null;
		}).when(full).execute(any());
		GrassRequestRefreshService busy = new GrassRequestRefreshService(cache, autoRefresh, clock, full);

		busy.onRequest(MEMBER_ID);
		assertThat(github.callCount()).isZero();
		busy.onRequest(MEMBER_ID);
		assertThat(github.callCount()).isEqualTo(1);
	}

	@Test
	void 확인_시각_기록은_상한을_넘지_않는다() {
		GrassRequestRefreshService many = new GrassRequestRefreshService(cache, autoRefresh, clock,
				mock(ExecutorService.class, withSettings().stubOnly()));
		Instant start = clock.instant();
		for (long id = 1; id <= GrassRequestRefreshService.MAX_CHECK_ENTRIES + 50L; id++) {
			clock.fixAt(start.plusMillis(id));
			many.onRequest(id);
		}
		assertThat(many.checkEntries()).isEqualTo(GrassRequestRefreshService.MAX_CHECK_ENTRIES);
	}

}
