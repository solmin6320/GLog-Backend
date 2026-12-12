package com.jandilog.judgment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.dto.GrassDay;
import com.jandilog.judgment.dto.GrassSnapshot;
import com.jandilog.member.domain.Member;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.testsupport.auth.MutableClock;
import com.jandilog.testsupport.judgment.FakeGrassClient;

// 잔디 자동 갱신 (2026-12-12 사용자 결정): 1시간 경계, 중복, 실패 뒤 10분, 시간당 상한, 대기열 넘침, 전체 이력 합치기
class GrassAutoRefreshServiceTest {

	private static final ZoneId KST = ZoneId.of("Asia/Seoul");
	// 2026-10-14 수요일 12:00 KST. 판정용 구간은 10-05~10-14
	private static final LocalDateTime NOW = LocalDateTime.of(2026, 10, 14, 12, 0);
	private static final LocalDate TODAY = NOW.toLocalDate();
	private static final long MEMBER_ID = 7L;

	private final Map<String, String> store = new ConcurrentHashMap<>();
	private final MutableClock clock = new MutableClock();
	private final FakeGrassClient fakeGrass = new FakeGrassClient();
	private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
	private final List<ExecutorService> executors = new ArrayList<>();
	private MemberRepository memberRepository;
	private GrassFetchFailures failures;
	private GrassCacheService cache;
	private GrassHistoryCacheService history;
	private ManualExecutor manual;

	@BeforeEach
	@SuppressWarnings("unchecked")
	void setUp() {
		clock.fixAt(NOW.atZone(KST).toInstant());
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		ValueOperations<String, String> operations = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(operations);
		when(operations.get(anyString())).thenAnswer(call -> store.get(call.<String>getArgument(0)));
		doAnswer(call -> store.put(call.getArgument(0), call.getArgument(1))).when(operations)
				.set(anyString(), anyString(), any(Duration.class));
		failures = new GrassFetchFailures(clock);
		cache = new GrassCacheService(redis, fakeGrass, clock, objectMapper, failures);
		history = new GrassHistoryCacheService(redis, mock(GrassHistoryClient.class), clock, objectMapper);
		memberRepository = mock(MemberRepository.class);
		when(memberRepository.findById(anyLong())).thenAnswer(call -> Optional.of(member(call.getArgument(0))));
		manual = new ManualExecutor();
	}

	@AfterEach
	void tearDown() {
		executors.forEach(ExecutorService::shutdownNow);
	}

	private static Member member(long id) {
		Member member = Member.createActive(1000L + id, "user" + id, "회원" + id, LocalDateTime.of(2026, 1, 1, 0, 0));
		ReflectionTestUtils.setField(member, "id", id);
		return member;
	}

	private GrassAutoRefreshService service(int hourlyLimit, ExecutorService executor) {
		executors.add(executor);
		return new GrassAutoRefreshService(memberRepository, cache, history, failures,
				new GrassMondayFreeze(clock, "0 0 7 * * MON"), clock, hourlyLimit, executor);
	}

	private GrassAutoRefreshService service() {
		return service(1500, manual);
	}

	private static LocalDateTime minutesAgo(long minutes) {
		return NOW.minusMinutes(minutes);
	}

	private void advanceMinutes(long minutes) {
		clock.fixAt(NOW.atZone(KST).toInstant().plus(Duration.ofMinutes(minutes)));
	}

	@Test
	void 갱신한_지_59분이면_맡기지_않고_61분이면_맡긴다() {
		GrassAutoRefreshService service = service();

		assertThat(service.offer(MEMBER_ID, minutesAgo(59))).isFalse();
		assertThat(service.offer(MEMBER_ID, minutesAgo(60))).isFalse();
		assertThat(service.offer(MEMBER_ID, minutesAgo(61))).isTrue();
		assertThat(manual.pending()).isEqualTo(1);
	}

	private void fixAt(LocalDateTime kst) {
		clock.fixAt(kst.atZone(KST).toInstant());
	}

	@Test
	void 월요일_00시부터_07시40분_전까지는_맡기지_않는다() {
		GrassAutoRefreshService service = service();
		// 2026-10-12 월요일
		fixAt(LocalDateTime.of(2026, 10, 12, 0, 0));
		assertThat(service.offer(1L, LocalDateTime.of(2026, 10, 11, 6, 0))).isFalse();
		fixAt(LocalDateTime.of(2026, 10, 12, 7, 0));
		assertThat(service.offer(1L, LocalDateTime.of(2026, 10, 11, 6, 0))).isFalse();
		fixAt(LocalDateTime.of(2026, 10, 12, 7, 39, 59));
		assertThat(service.offer(1L, LocalDateTime.of(2026, 10, 11, 6, 0))).isFalse();
		assertThat(manual.pending()).isZero();

		fixAt(LocalDateTime.of(2026, 10, 12, 7, 40));
		assertThat(service.offer(1L, LocalDateTime.of(2026, 10, 11, 6, 0))).isTrue();
	}

	@Test
	void 일요일_23시59분은_맡긴다() {
		GrassAutoRefreshService service = service();
		fixAt(LocalDateTime.of(2026, 10, 11, 23, 59));

		assertThat(service.offer(1L, LocalDateTime.of(2026, 10, 11, 6, 0))).isTrue();
	}

	@Test
	void 대기_중에_월요일_00시를_넘기면_GitHub를_부르지_않는다() {
		GrassAutoRefreshService service = service();
		fixAt(LocalDateTime.of(2026, 10, 11, 23, 59));
		service.offer(1L, LocalDateTime.of(2026, 10, 11, 6, 0));

		fixAt(LocalDateTime.of(2026, 10, 12, 0, 0, 1));
		manual.runAll();

		assertThat(fakeGrass.callCount()).isZero();
		assertThat(service.offer(1L, LocalDateTime.of(2026, 10, 11, 6, 0))).isFalse();
	}

	@Test
	void 회원_조회_중에_월요일_00시를_넘기면_GitHub를_부르기_전에_멈춘다() {
		GrassAutoRefreshService service = service();
		fixAt(LocalDateTime.of(2026, 10, 11, 23, 59, 59));
		service.offer(1L, LocalDateTime.of(2026, 10, 11, 6, 0));
		when(memberRepository.findById(1L)).thenAnswer(call -> {
			fixAt(LocalDateTime.of(2026, 10, 12, 0, 0, 1));
			return Optional.of(member(1L));
		});

		manual.runAll();

		assertThat(fakeGrass.callCount()).isZero();
		assertThat(cache.find(1L, LocalDate.of(2026, 10, 12))).isEmpty();
	}

	@Test
	void 캐시가_없으면_맡기지_않는다() {
		GrassAutoRefreshService service = service();

		assertThat(service.offer(MEMBER_ID, (LocalDateTime) null)).isFalse();
		assertThat(service.offer(MEMBER_ID, Optional.empty())).isFalse();
		assertThat(manual.pending()).isZero();
	}

	@Test
	void 같은_회원이_대기_중이면_다시_맡기지_않고_끝나면_다시_맡긴다() {
		GrassAutoRefreshService service = service();

		assertThat(service.offer(MEMBER_ID, minutesAgo(90))).isTrue();
		assertThat(service.offer(MEMBER_ID, minutesAgo(90))).isFalse();
		assertThat(service.offer(8L, minutesAgo(90))).isTrue();
		manual.runAll();

		assertThat(fakeGrass.callCount()).isEqualTo(2);
		assertThat(service.offer(MEMBER_ID, minutesAgo(90))).isTrue();
	}

	@Test
	void 갱신하면_판정용_구간을_다시_받아_오늘_캐시를_덮어쓴다() {
		GrassAutoRefreshService service = service();

		service.offer(MEMBER_ID, minutesAgo(120));
		manual.runAll();

		GrassSnapshot snapshot = cache.find(MEMBER_ID, TODAY).orElseThrow();
		assertThat(snapshot.from()).isEqualTo(GrassCacheService.defaultFrom(TODAY));
		assertThat(snapshot.to()).isEqualTo(TODAY);
		assertThat(snapshot.fetchedAt()).isEqualTo(NOW);
		assertThat(fakeGrass.calls().get(0).githubLogin()).isEqualTo("user7");
	}

	@Test
	void 실패한_회원은_10분_동안_다시_맡기지_않는다() {
		GrassAutoRefreshService service = service();
		fakeGrass.failWith(HoldReason.API_ERROR);

		service.offer(MEMBER_ID, minutesAgo(90));
		manual.runAll();
		assertThat(failures.lastFailure(MEMBER_ID, "user7")).contains(HoldReason.API_ERROR);

		advanceMinutes(9);
		assertThat(service.offer(MEMBER_ID, minutesAgo(90))).isFalse();
		advanceMinutes(10);
		assertThat(service.offer(MEMBER_ID, minutesAgo(90))).isTrue();
	}

	@Test
	void 아이디_불일치는_잔디_상태와_같은_실패_기록을_남긴다() {
		GrassAutoRefreshService service = service();
		fakeGrass.failWith(HoldReason.IDENTITY_MISMATCH);

		service.offer(MEMBER_ID, minutesAgo(90));
		manual.runAll();

		assertThat(failures.lastFailure(MEMBER_ID, "user7")).contains(HoldReason.IDENTITY_MISMATCH);
		assertThat(cache.find(MEMBER_ID, TODAY)).isEmpty();
	}

	@Test
	void 성공하면_실패_기록을_지운다() {
		GrassAutoRefreshService service = service();
		failures.recordFailure(MEMBER_ID, "user7", HoldReason.API_ERROR);

		service.offer(MEMBER_ID, minutesAgo(90));
		manual.runAll();

		assertThat(failures.lastFailure(MEMBER_ID, "user7")).isEmpty();
	}

	@Test
	void 활성이_아닌_회원은_GitHub를_부르지_않는다() {
		Member pending = Member.createPending(1009L, "pending", "대기", LocalDateTime.of(2026, 1, 1, 0, 0));
		when(memberRepository.findById(9L)).thenReturn(Optional.of(pending));
		GrassAutoRefreshService service = service();

		service.offer(9L, minutesAgo(90));
		manual.runAll();

		assertThat(fakeGrass.callCount()).isZero();
	}

	@Test
	void 시간당_상한을_넘으면_그_시간_동안_맡기지_않는다() {
		GrassAutoRefreshService service = service(2, manual);

		assertThat(service.offer(1L, minutesAgo(90))).isTrue();
		assertThat(service.offer(2L, minutesAgo(90))).isTrue();
		assertThat(service.offer(3L, minutesAgo(90))).isFalse();
		manual.runAll();
		advanceMinutes(30);
		assertThat(service.offer(3L, minutesAgo(90))).isFalse();

		// 13:00 KST가 되면 새 창
		advanceMinutes(60);
		assertThat(service.offer(3L, minutesAgo(90))).isTrue();
	}

	@Test
	void 새로고침이_잡은_호출도_같은_시간당_상한에_들어간다() {
		GrassAutoRefreshService service = service(2, manual);

		assertThat(service.reserveCall()).isTrue();
		assertThat(service.offer(1L, minutesAgo(90))).isTrue();
		assertThat(service.offer(2L, minutesAgo(90))).isFalse();
		assertThat(service.reserveCall()).isFalse();

		service.releaseCall();
		assertThat(service.offer(2L, minutesAgo(90))).isTrue();
	}

	@Test
	void 다음_시간_창까지_남은_초는_올림하고_최소_1초다() {
		GrassAutoRefreshService service = service();

		assertThat(service.secondsUntilNextWindow()).isEqualTo(3600L);
		clock.fixAt(NOW.atZone(KST).toInstant().plus(Duration.ofMinutes(11)));
		assertThat(service.secondsUntilNextWindow()).isEqualTo(2940L);
		clock.fixAt(NOW.atZone(KST).toInstant().plus(Duration.ofMinutes(60)).minusMillis(1));
		assertThat(service.secondsUntilNextWindow()).isEqualTo(1L);
	}

	@Test
	void 상한_0이면_맡기지_않는다() {
		GrassAutoRefreshService service = service(0, manual);

		assertThat(service.offer(MEMBER_ID, minutesAgo(90))).isFalse();
	}

	@Test
	void 대기열이_넘치면_버리고_나중에_다시_맡길_수_있다() throws InterruptedException {
		CountDownLatch release = new CountDownLatch(1);
		AtomicInteger finished = new AtomicInteger();
		fakeGrass.respondWith((login, from, to, callNumber) -> {
			try {
				release.await(10, TimeUnit.SECONDS);
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			finished.incrementAndGet();
			return FakeGrassClient.uniform(from, to, 1);
		});
		GrassAutoRefreshService service = service(1500, GrassAutoRefreshService.newExecutor());
		int capacity = GrassAutoRefreshService.THREADS + GrassAutoRefreshService.QUEUE_CAPACITY;

		for (long id = 1; id <= capacity; id++) {
			assertThat(service.offer(id, minutesAgo(90))).as("member %d", id).isTrue();
		}
		long overflow = capacity + 1;
		assertThat(service.offer(overflow, minutesAgo(90))).isFalse();

		release.countDown();
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (finished.get() < capacity && System.nanoTime() < deadline) {
			Thread.sleep(10);
		}
		assertThat(finished.get()).isEqualTo(capacity);
		assertThat(service.offer(overflow, minutesAgo(90))).isTrue();
	}

	@Test
	void 전체_이력이_있으면_구간_안_날짜만_바꾸고_구간_밖은_그대로_둔다() throws Exception {
		LocalDate historyFrom = LocalDate.of(2026, 9, 1);
		List<GrassDay> old = new ArrayList<>();
		for (LocalDate day = historyFrom; !day.isAfter(TODAY.minusDays(1)); day = day.plusDays(1)) {
			old.add(new GrassDay(day, 9));
		}
		LocalDateTime oldFetchedAt = LocalDateTime.of(2026, 10, 13, 6, 0);
		store.put(GrassHistoryCacheService.key(MEMBER_ID), new GrassSnapshotJson(objectMapper)
				.write(new GrassSnapshot(MEMBER_ID, historyFrom, TODAY.minusDays(1), oldFetchedAt, old)));
		GrassAutoRefreshService service = service();

		service.offer(MEMBER_ID, minutesAgo(90));
		manual.runAll();

		GrassSnapshot merged = history.find(MEMBER_ID).orElseThrow();
		LocalDate recentFrom = GrassCacheService.defaultFrom(TODAY);
		assertThat(merged.from()).isEqualTo(historyFrom);
		assertThat(merged.to()).isEqualTo(TODAY);
		assertThat(merged.fetchedAt()).isEqualTo(NOW);
		for (GrassDay day : merged.days()) {
			int expected = day.date().isBefore(recentFrom) ? 9 : 1;
			assertThat(day.count()).as(day.date().toString()).isEqualTo(expected);
		}
	}

	@Test
	void 전체_이력이_없으면_손대지_않는다() {
		GrassAutoRefreshService service = service();

		service.offer(MEMBER_ID, minutesAgo(90));
		manual.runAll();

		assertThat(store).doesNotContainKey(GrassHistoryCacheService.key(MEMBER_ID));
	}

	// 맡긴 작업을 테스트가 runAll로 돌릴 때까지 쥐고 있는 실행기
	private static final class ManualExecutor extends AbstractExecutorService {

		private final List<Runnable> tasks = new ArrayList<>();

		@Override
		public synchronized void execute(Runnable command) {
			tasks.add(command);
		}

		synchronized int pending() {
			return tasks.size();
		}

		void runAll() {
			List<Runnable> batch;
			synchronized (this) {
				batch = new ArrayList<>(tasks);
				tasks.clear();
			}
			batch.forEach(Runnable::run);
		}

		@Override
		public void shutdown() {
		}

		@Override
		public List<Runnable> shutdownNow() {
			return List.of();
		}

		@Override
		public boolean isShutdown() {
			return false;
		}

		@Override
		public boolean isTerminated() {
			return false;
		}

		@Override
		public boolean awaitTermination(long timeout, TimeUnit unit) {
			return true;
		}

	}

}
