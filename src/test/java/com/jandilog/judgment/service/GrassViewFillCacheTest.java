package com.jandilog.judgment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.dto.GrassDay;
import com.jandilog.testsupport.auth.MutableClock;
import com.jandilog.testsupport.judgment.FakeGrassClient;

// 본인 화면 잔디 채움 (2026-12-05 PM 결정 D-a~D-e): 캐시가 확실히 없을 때만 한 번 부르고,
// 실패하면 10분 쿨다운, 기다리지 않음(tryLock·동시 호출 상한), Redis 장애면 부르지 않음
class GrassViewFillCacheTest {

	private static final ZoneId KST = ZoneId.of("Asia/Seoul");
	// 2026-10-14 수요일 12:00 KST. 2주 캐시 구간은 10-05~10-14
	private static final LocalDateTime NOW = LocalDateTime.of(2026, 10, 14, 12, 0);
	private static final LocalDate TODAY = NOW.toLocalDate();
	private static final long MEMBER_ID = 7L;
	private static final long GITHUB_ID = 1007L;
	private static final String LOGIN = "octocat";

	private final Map<String, String> store = new ConcurrentHashMap<>();
	private final MutableClock clock = new MutableClock();
	private final FakeGrassClient fakeGrass = new FakeGrassClient();
	private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
	private StringRedisTemplate redis;
	private ValueOperations<String, String> operations;
	private GrassFetchFailures failures;
	private GrassCacheService cache;

	@BeforeEach
	@SuppressWarnings("unchecked")
	void setUp() {
		clock.fixAt(NOW.atZone(KST).toInstant());
		redis = mock(StringRedisTemplate.class);
		operations = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(operations);
		when(operations.get(anyString())).thenAnswer(call -> store.get(call.<String>getArgument(0)));
		doAnswer(call -> store.put(call.getArgument(0), call.getArgument(1))).when(operations)
				.set(anyString(), anyString(), any(Duration.class));
		failures = new GrassFetchFailures(clock);
		cache = new GrassCacheService(redis, fakeGrass, clock, objectMapper, failures);
	}

	@AfterEach
	void tearDown() {
		fakeGrass.reset();
	}

	private void advanceMinutes(long minutes) {
		clock.fixAt(clock.instant().plusSeconds(minutes * 60));
	}

	@Test
	void 캐시가_없으면_GitHub를_한_번_불러_오늘_캐시를_채우고_다시_보면_부르지_않는다() {
		assertThat(cache.fillForView(MEMBER_ID, GITHUB_ID, LOGIN)).isTrue();
		assertThat(cache.fillForView(MEMBER_ID, GITHUB_ID, LOGIN)).isFalse();

		assertThat(fakeGrass.callCount()).isEqualTo(1);
		assertThat(fakeGrass.calls()).containsExactly(new FakeGrassClient.Call(LOGIN, LocalDate.of(2026, 10, 5), TODAY));
		assertThat(store).containsKey(GrassCacheService.key(MEMBER_ID, TODAY));
		assertThat(cache.findLatest(MEMBER_ID)).isPresent();
		assertThat(cache.todayState(MEMBER_ID)).isEqualTo(GrassCacheState.PRESENT);
	}

	@Test
	void 어제_캐시가_남아_있으면_부르지_않는다() {
		clock.fixAt(NOW.minusDays(1).atZone(KST).toInstant());
		cache.refresh(MEMBER_ID, GITHUB_ID, LOGIN);
		clock.fixAt(NOW.atZone(KST).toInstant());
		fakeGrass.reset();

		assertThat(cache.latestState(MEMBER_ID)).isEqualTo(GrassCacheState.PRESENT);
		assertThat(cache.todayState(MEMBER_ID)).isEqualTo(GrassCacheState.ABSENT);
		assertThat(cache.fillForView(MEMBER_ID, GITHUB_ID, LOGIN)).isFalse();
		assertThat(fakeGrass.callCount()).isZero();
	}

	@Test
	void 실패하면_10분_동안_다시_부르지_않고_10분이_지나면_다시_부른다() {
		fakeGrass.failWith(HoldReason.API_ERROR);

		assertThat(cache.fillForView(MEMBER_ID, GITHUB_ID, LOGIN)).isFalse();
		advanceMinutes(9);
		assertThat(cache.fillForView(MEMBER_ID, GITHUB_ID, LOGIN)).isFalse();
		assertThat(fakeGrass.callCount()).isEqualTo(1);
		assertThat(failures.lastFailure(MEMBER_ID, LOGIN)).contains(HoldReason.API_ERROR);

		fakeGrass.respondWith(FakeGrassClient.byCallNumber());
		advanceMinutes(1);
		assertThat(cache.fillForView(MEMBER_ID, GITHUB_ID, LOGIN)).isTrue();
		assertThat(fakeGrass.callCount()).isEqualTo(2);
		// 성공하면 실패 기록이 지워진다
		assertThat(failures.lastFailure(MEMBER_ID, LOGIN)).isEmpty();
	}

	@Test
	void 아이디_변경_실패도_쿨다운이_걸리고_다시_로그인해_아이디가_바뀌면_바로_부른다() {
		fakeGrass.failWith(HoldReason.IDENTITY_MISMATCH);

		assertThat(cache.fillForView(MEMBER_ID, GITHUB_ID, LOGIN)).isFalse();
		assertThat(cache.fillForView(MEMBER_ID, GITHUB_ID, LOGIN)).isFalse();
		assertThat(fakeGrass.callCount()).isEqualTo(1);
		assertThat(failures.lastFailure(MEMBER_ID, LOGIN)).contains(HoldReason.IDENTITY_MISMATCH);

		fakeGrass.respondWith(FakeGrassClient.byCallNumber());
		assertThat(failures.lastFailure(MEMBER_ID, "octocat-new")).isEmpty();
		assertThat(cache.fillForView(MEMBER_ID, GITHUB_ID, "octocat-new")).isTrue();
		assertThat(fakeGrass.callCount()).isEqualTo(2);
	}

	@Test
	void 새벽_일괄_갱신의_실패도_쿨다운에_들어간다() {
		fakeGrass.failWith(HoldReason.API_ERROR);
		try {
			cache.refresh(MEMBER_ID, GITHUB_ID, LOGIN);
		}
		catch (GrassFetchException expected) {
			// 일괄 갱신은 실패를 밖으로 낸다
		}

		assertThat(cache.fillForView(MEMBER_ID, GITHUB_ID, LOGIN)).isFalse();
		assertThat(fakeGrass.callCount()).isEqualTo(1);
	}

	@Test
	void Redis를_읽지_못하면_부르지_않는다() {
		when(operations.get(anyString())).thenThrow(new RedisConnectionFailureException("읽기 실패 시험"));

		assertThat(cache.latestState(MEMBER_ID)).isEqualTo(GrassCacheState.UNREADABLE);
		assertThat(cache.fillForView(MEMBER_ID, GITHUB_ID, LOGIN)).isFalse();
		assertThat(fakeGrass.callCount()).isZero();
	}

	@Test
	void 저장하지_못하면_쿨다운을_걸어_볼_때마다_다시_부르지_않는다() {
		doThrow(new RedisConnectionFailureException("저장 실패 시험")).when(operations)
				.set(anyString(), anyString(), any(Duration.class));

		assertThat(cache.fillForView(MEMBER_ID, GITHUB_ID, LOGIN)).isFalse();
		assertThat(cache.fillForView(MEMBER_ID, GITHUB_ID, LOGIN)).isFalse();

		assertThat(fakeGrass.callCount()).isEqualTo(1);
	}

	@Test
	void 예상하지_못한_예외도_잡아서_쿨다운을_건다() {
		fakeGrass.respondWith((login, from, to, callNumber) -> {
			throw new IllegalStateException("시험용 오류");
		});

		assertThat(cache.fillForView(MEMBER_ID, GITHUB_ID, LOGIN)).isFalse();
		assertThat(cache.fillForView(MEMBER_ID, GITHUB_ID, LOGIN)).isFalse();

		assertThat(fakeGrass.callCount()).isEqualTo(1);
	}

	@Test
	void 같은_회원을_이미_부르는_중이면_기다리지_않고_캐시_없음으로_끝낸다() throws Exception {
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		fakeGrass.respondWith((login, from, to, callNumber) -> {
			entered.countDown();
			await(release);
			return FakeGrassClient.uniform(from, to, 1);
		});
		ExecutorService pool = Executors.newSingleThreadExecutor();
		try {
			Future<?> batch = pool.submit(() -> cache.refresh(MEMBER_ID, GITHUB_ID, LOGIN));
			assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

			long started = System.nanoTime();
			assertThat(cache.fillForView(MEMBER_ID, GITHUB_ID, LOGIN)).isFalse();
			assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(1));

			release.countDown();
			batch.get(5, TimeUnit.SECONDS);
		}
		finally {
			release.countDown();
			pool.shutdownNow();
		}
		assertThat(fakeGrass.callCount()).isEqualTo(1);
	}

	@Test
	void 서버_전체에서_동시에_부르는_화면_채움은_2개까지다() throws Exception {
		CountDownLatch release = new CountDownLatch(1);
		AtomicInteger inFlight = new AtomicInteger();
		AtomicInteger maxInFlight = new AtomicInteger();
		fakeGrass.respondWith((login, from, to, callNumber) -> {
			maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
			await(release);
			inFlight.decrementAndGet();
			return FakeGrassClient.uniform(from, to, 1);
		});
		int members = 6;
		ExecutorService pool = Executors.newFixedThreadPool(members);
		List<Future<Boolean>> results = new ArrayList<>();
		try {
			for (int i = 0; i < GrassCacheService.VIEW_FETCH_PERMITS; i++) {
				long memberId = 100 + i;
				results.add(pool.submit(() -> cache.fillForView(memberId, null, "m" + memberId)));
			}
			// 상한만큼 GitHub 호출이 걸린 뒤 나머지가 들어온다
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
			while (fakeGrass.callCount() < GrassCacheService.VIEW_FETCH_PERMITS && System.nanoTime() < deadline) {
				Thread.onSpinWait();
			}
			for (int i = GrassCacheService.VIEW_FETCH_PERMITS; i < members; i++) {
				long memberId = 100 + i;
				assertThat(cache.fillForView(memberId, null, "m" + memberId)).isFalse();
			}
			release.countDown();
			for (Future<Boolean> result : results) {
				assertThat(result.get(5, TimeUnit.SECONDS)).isTrue();
			}
		}
		finally {
			release.countDown();
			pool.shutdownNow();
		}
		assertThat(fakeGrass.callCount()).isEqualTo(GrassCacheService.VIEW_FETCH_PERMITS);
		assertThat(maxInFlight.get()).isEqualTo(GrassCacheService.VIEW_FETCH_PERMITS);
	}

	private static List<GrassDay> await(CountDownLatch latch) {
		try {
			latch.await(5, TimeUnit.SECONDS);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		return List.of();
	}

}
