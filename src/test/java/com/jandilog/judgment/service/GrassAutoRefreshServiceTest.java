package com.jandilog.judgment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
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
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import com.jandilog.common.github.GitHubCallCounter;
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
	private final ObjectMapper objectMapper = new ObjectMapper();
	private final List<ExecutorService> executors = new ArrayList<>();
	private final GrassHistoryClient historyClient = mock(GrassHistoryClient.class);
	private StringRedisTemplate redis;
	private MemberRepository memberRepository;
	private GrassFetchFailures failures;
	private GrassCacheService cache;
	private GrassHistoryCacheService history;
	private ManualExecutor manual;

	@BeforeEach
	@SuppressWarnings("unchecked")
	void setUp() {
		clock.fixAt(NOW.atZone(KST).toInstant());
		redis = mock(StringRedisTemplate.class);
		ValueOperations<String, String> operations = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(operations);
		when(operations.get(anyString())).thenAnswer(call -> store.get(call.<String>getArgument(0)));
		doAnswer(call -> store.put(call.getArgument(0), call.getArgument(1))).when(operations)
				.set(anyString(), anyString(), any(Duration.class));
		failures = new GrassFetchFailures(clock);
		cache = new GrassCacheService(redis, fakeGrass, clock, objectMapper, failures);
		history = new GrassHistoryCacheService(redis, historyClient, clock, objectMapper);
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
				new GrassMondayFreeze(clock, "0 0 7 * * MON"), new GitHubCallCounter(clock), clock, hourlyLimit,
				executor);
	}

	private GrassAutoRefreshService service() {
		return service(3000, manual);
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
	void 남의_캐시가_없으면_채우기를_맡기고_저장하면_끝난다() {
		GrassAutoRefreshService service = service();

		assertThat(service.offer(MEMBER_ID, Optional.empty())).isTrue();
		assertThat(service.offerMissing(MEMBER_ID)).isFalse();
		manual.runAll();

		assertThat(cache.find(MEMBER_ID, TODAY)).isPresent();
		assertThat(fakeGrass.callCount()).isEqualTo(1);
	}

	@Test
	void 없는_줄_알았던_캐시가_있거나_Redis를_읽지_못하면_부르지_않고_몫을_돌려준다() {
		GrassAutoRefreshService service = service(1, manual);
		storeGrass(minutesAgo(1));
		assertThat(service.offerMissing(MEMBER_ID)).isTrue();
		manual.runAll();

		when(redis.opsForValue()).thenThrow(new RedisConnectionFailureException("down"));
		assertThat(service.offerMissing(MEMBER_ID)).isTrue();
		manual.runAll();

		assertThat(fakeGrass.callCount()).isZero();
		assertThat(service.reserveCall()).isTrue();
	}

	@Test
	void 캐시가_없어도_월요일_동결이거나_남은_몫이_적거나_실패_뒤_쉬는_중이면_맡기지_않는다() {
		GrassAutoRefreshService service = service(10, manual);
		fixAt(LocalDateTime.of(2026, 10, 12, 7, 39));
		assertThat(service.offerMissing(MEMBER_ID)).isFalse();

		fixAt(NOW);
		fakeGrass.failWith(HoldReason.API_ERROR);
		assertThat(service.offerMissing(MEMBER_ID)).isTrue();
		manual.runAll();
		assertThat(service.offerMissing(MEMBER_ID)).isFalse();

		service.chargeCalls(6);
		assertThat(service.offerMissing(8L)).isFalse();
	}

	@Test
	void 갱신_시각이_없으면_맡기지_않는다() {
		GrassAutoRefreshService service = service();

		assertThat(service.offer(MEMBER_ID, (LocalDateTime) null)).isFalse();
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
	void 없는_회원은_GitHub를_부르지_않는다() {
		when(memberRepository.findById(9L)).thenReturn(Optional.empty());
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

	// 전체 이력을 from부터 어제까지 9칸으로 넣는다
	private void storeHistory(LocalDate from) {
		List<GrassDay> days = FakeGrassClient.uniform(from, TODAY.minusDays(1), 9);
		store.put(GrassHistoryCacheService.key(MEMBER_ID), new GrassSnapshotJson(objectMapper)
				.write(new GrassSnapshot(MEMBER_ID, from, TODAY.minusDays(1), minutesAgo(360), days)));
	}

	private void answerYear() {
		when(historyClient.fetchYearDailyContributions(any(), anyString(), any(), any()))
				.thenAnswer(call -> FakeGrassClient.uniform(call.getArgument(2), call.getArgument(3), 4));
	}

	private void refreshAfter(GrassAutoRefreshService service, long minutes) {
		advanceMinutes(minutes);
		assertThat(service.offer(MEMBER_ID, minutesAgo(90))).isTrue();
		manual.runAll();
	}

	@Test
	void 전체_이력의_최근_1년은_1시간에_한_번만_다시_받고_그보다_옛날은_그대로_둔다() {
		storeHistory(LocalDate.of(2024, 3, 1));
		answerYear();
		GrassAutoRefreshService service = service();

		refreshAfter(service, 0);
		LocalDate yearFrom = LocalDate.of(2025, 10, 15);
		verify(historyClient).fetchYearDailyContributions(1007L, "user7", yearFrom, TODAY);
		GrassSnapshot merged = history.find(MEMBER_ID).orElseThrow();
		assertThat(merged.from()).isEqualTo(LocalDate.of(2024, 3, 1));
		assertThat(merged.to()).isEqualTo(TODAY);
		for (GrassDay day : merged.days()) {
			assertThat(day.count()).as(day.date().toString()).isEqualTo(day.date().isBefore(yearFrom) ? 9 : 4);
		}
		// 판정이 읽는 캐시는 판정용 조회 값 그대로다
		assertThat(cache.find(MEMBER_ID, TODAY).orElseThrow().days()).allMatch(day -> day.count() == 1);

		refreshAfter(service, 59);
		verify(historyClient, times(1)).fetchYearDailyContributions(any(), anyString(), any(), any());
		refreshAfter(service, 60);
		verify(historyClient, times(2)).fetchYearDailyContributions(any(), anyString(), any(), any());
		verify(historyClient, never()).fetchAllDailyContributions(any(), anyString(), any());
	}

	@Test
	void 가입한_지_1년이_안_됐으면_가입일부터_받는다() {
		storeHistory(LocalDate.of(2026, 9, 1));
		answerYear();

		refreshAfter(service(), 0);

		verify(historyClient).fetchYearDailyContributions(1007L, "user7", LocalDate.of(2026, 9, 1), TODAY);
	}

	@Test
	void 최근_1년을_받지_못해도_잔디_갱신은_성공이고_10분_뒤에_다시_한다() {
		storeHistory(LocalDate.of(2024, 3, 1));
		when(historyClient.fetchYearDailyContributions(any(), anyString(), any(), any()))
				.thenThrow(new GrassFetchException(HoldReason.API_ERROR, "502"));
		GrassAutoRefreshService service = service();

		refreshAfter(service, 0);
		refreshAfter(service, 9);
		verify(historyClient, times(1)).fetchYearDailyContributions(any(), anyString(), any(), any());
		refreshAfter(service, 10);

		verify(historyClient, times(2)).fetchYearDailyContributions(any(), anyString(), any(), any());
		assertThat(failures.lastFailure(MEMBER_ID, "user7")).isEmpty();
	}

	@Test
	void 전체_이력이_없으면_가입일부터_채우고_부른_만큼_몫에서_뺀다() {
		when(historyClient.fetchAllDailyContributions(any(), anyString(), any()))
				.thenReturn(FakeGrassClient.uniform(LocalDate.of(2025, 3, 1), TODAY, 4));
		GrassAutoRefreshService service = service(5, manual);

		refreshAfter(service, 0);

		assertThat(history.find(MEMBER_ID).orElseThrow().from()).isEqualTo(LocalDate.of(2025, 3, 1));
		// 판정용 1 + 가입일 1 + 2025 · 2026년 2
		assertThat(service.reserveCall()).isTrue();
		assertThat(service.reserveCall()).isFalse();
	}

	@Test
	void 남은_몫이_40퍼센트보다_적으면_전체_이력은_받지_않는다() {
		storeHistory(LocalDate.of(2024, 3, 1));
		GrassAutoRefreshService service = service(10, manual);
		service.chargeCalls(6);

		refreshAfter(service, 0);

		verifyNoInteractions(historyClient);
		assertThat(fakeGrass.callCount()).isEqualTo(1);
	}

	// ----- 본인 (2026-12-22·12-23 사용자 결정): 2분 기준, 오늘 없는 캐시, 갱신 중 표시 -----

	// 오늘 grass: 캐시를 fetchedAt에 받은 것으로 넣는다
	private void storeGrass(LocalDateTime fetchedAt) {
		LocalDate from = GrassCacheService.defaultFrom(TODAY);
		List<GrassDay> days = from.datesUntil(TODAY.plusDays(1)).map(day -> new GrassDay(day, 5)).toList();
		try {
			store.put(GrassCacheService.key(MEMBER_ID, TODAY), new GrassSnapshotJson(objectMapper)
					.write(new GrassSnapshot(MEMBER_ID, from, TODAY, fetchedAt, days)));
		}
		catch (JacksonException e) {
			throw new IllegalStateException(e);
		}
	}

	private LocalDateTime storedFetchedAt() {
		return cache.findLatest(MEMBER_ID).orElseThrow().fetchedAt();
	}

	@Test
	void 본인은_2분이_지나면_맡기고_남의_것은_1시간_그대로다() {
		GrassAutoRefreshService service = service();

		storeGrass(minutesAgo(2));
		assertThat(service.offerOwn(MEMBER_ID, cache.findLatest(MEMBER_ID))).isFalse();
		storeGrass(minutesAgo(2).minusSeconds(1));
		assertThat(service.offer(MEMBER_ID, cache.findLatest(MEMBER_ID))).isFalse();
		assertThat(manual.pending()).isZero();
		assertThat(service.offerOwn(MEMBER_ID, cache.findLatest(MEMBER_ID))).isTrue();
		assertThat(manual.pending()).isEqualTo(1);
	}

	@Test
	void 대기_중이면_갱신_중이라고_답하고_다시_맡기지_않는다() {
		GrassAutoRefreshService service = service();
		storeGrass(minutesAgo(90));
		// 남이 먼저 맡겼어도 갱신 중이다
		assertThat(service.offer(MEMBER_ID, cache.findLatest(MEMBER_ID))).isTrue();

		assertThat(service.offerOwn(MEMBER_ID, cache.findLatest(MEMBER_ID))).isTrue();
		assertThat(service.offerOwn(MEMBER_ID, Optional.empty())).isTrue();

		assertThat(manual.pending()).isEqualTo(1);
	}

	@Test
	void 갱신_직후의_재조회는_갱신_중이_아니고_새_갱신을_시작하지_않는다() {
		GrassAutoRefreshService service = service();
		storeGrass(minutesAgo(30));
		assertThat(service.offerOwn(MEMBER_ID, cache.findLatest(MEMBER_ID))).isTrue();
		manual.runAll();

		advanceMinutes(2);
		assertThat(service.offerOwn(MEMBER_ID, cache.findLatest(MEMBER_ID))).isFalse();

		assertThat(storedFetchedAt()).isEqualTo(NOW);
		assertThat(manual.pending()).isZero();
		assertThat(fakeGrass.callCount()).isEqualTo(1);
	}

	@Test
	void 읽은_뒤_갱신이_끝났으면_옛_값이라_갱신_중이라_답하고_다시_부르지_않는다() {
		GrassAutoRefreshService service = service(3, manual);
		storeGrass(minutesAgo(30));
		Optional<GrassSnapshot> old = cache.findLatest(MEMBER_ID);
		service.offerOwn(MEMBER_ID, old);
		manual.runAll();

		assertThat(service.offerOwn(MEMBER_ID, old)).isTrue();

		assertThat(manual.pending()).isZero();
		assertThat(service.isPending(MEMBER_ID)).isFalse();
		// 상한 3 중 판정용 1번과 전체 이력 1번만 썼다
		assertThat(service.reserveCall()).isTrue();
		assertThat(service.reserveCall()).isFalse();
	}

	@Test
	void 실패하면_갱신_시각은_옛_시각_그대로이고_10분_동안_갱신_중이_아니다() {
		GrassAutoRefreshService service = service();
		storeGrass(minutesAgo(30));
		fakeGrass.failWith(HoldReason.API_ERROR);
		assertThat(service.offerOwn(MEMBER_ID, cache.findLatest(MEMBER_ID))).isTrue();
		manual.runAll();

		assertThat(storedFetchedAt()).isEqualTo(minutesAgo(30));
		assertThat(service.offerOwn(MEMBER_ID, cache.findLatest(MEMBER_ID))).isFalse();
		advanceMinutes(9);
		assertThat(service.offerOwn(MEMBER_ID, cache.findLatest(MEMBER_ID))).isFalse();
		assertThat(fakeGrass.callCount()).isEqualTo(1);

		advanceMinutes(10);
		assertThat(service.offerOwn(MEMBER_ID, cache.findLatest(MEMBER_ID))).isTrue();
	}

	@Test
	void 새_값을_저장하지_못하면_10분_동안_다시_부르지_않는다() {
		GrassAutoRefreshService service = service();
		storeGrass(minutesAgo(30));
		Map<String, String> before = Map.copyOf(store);
		service.offerOwn(MEMBER_ID, cache.findLatest(MEMBER_ID));
		// GitHub 응답 뒤 저장만 실패한 상태를 만든다
		when(redis.opsForValue().get(anyString())).thenAnswer(call -> before.get(call.<String>getArgument(0)));
		manual.runAll();

		assertThat(service.offerOwn(MEMBER_ID, cache.findLatest(MEMBER_ID))).isFalse();
		assertThat(fakeGrass.callCount()).isEqualTo(1);
	}

	@Test
	void 캐시_없음_월요일_동결_상한_대기열_넘침이면_본인도_갱신_중이_아니다() {
		assertThat(service().offerOwn(MEMBER_ID, Optional.empty())).isFalse();

		storeGrass(minutesAgo(90));
		Optional<GrassSnapshot> old = cache.findLatest(MEMBER_ID);
		assertThat(service(0, manual).offerOwn(MEMBER_ID, old)).isFalse();

		ExecutorService full = mock(ExecutorService.class);
		doThrow(new RejectedExecutionException()).when(full).execute(any());
		GrassAutoRefreshService rejecting = service(1500, full);
		assertThat(rejecting.offerOwn(MEMBER_ID, old)).isFalse();
		assertThat(rejecting.isPending(MEMBER_ID)).isFalse();

		// 2026-10-19 월요일 07:39:59
		fixAt(LocalDateTime.of(2026, 10, 19, 7, 39, 59));
		assertThat(service().offerOwn(MEMBER_ID, old)).isFalse();
		assertThat(manual.pending()).isZero();
	}

	// 상한 100에서 used번 쓴 뒤 seconds초 지난 본인 캐시를 맡기는가
	private boolean offeredOwn(int used, long seconds) {
		GrassAutoRefreshService service = service(100, new ManualExecutor());
		assertThat(service.reserveCalls(used)).isTrue();
		storeGrass(NOW.minusSeconds(seconds));
		return service.offerOwn(MEMBER_ID, cache.findLatest(MEMBER_ID));
	}

	@Test
	void 남은_상한이_정확히_40퍼센트면_2분이고_그보다_적으면_10분_기준이다() {
		assertThat(offeredOwn(60, 120)).isFalse();
		assertThat(offeredOwn(60, 121)).isTrue();

		assertThat(offeredOwn(61, 121)).isFalse();
		assertThat(offeredOwn(61, 600)).isFalse();
		assertThat(offeredOwn(61, 601)).isTrue();
	}

	@Test
	void 남은_상한이_정확히_20퍼센트면_10분이고_그보다_적으면_1시간_기준이다() {
		assertThat(offeredOwn(80, 600)).isFalse();
		assertThat(offeredOwn(80, 601)).isTrue();

		assertThat(offeredOwn(81, 601)).isFalse();
		assertThat(offeredOwn(81, 3600)).isFalse();
		assertThat(offeredOwn(81, 3601)).isTrue();
	}

	@Test
	void 새_시간이_되면_다시_2분_기준이다() {
		GrassAutoRefreshService service = service(100, manual);
		service.reserveCalls(100);
		advanceMinutes(60);
		storeGrass(NOW.plusMinutes(57));

		assertThat(service.offerOwn(MEMBER_ID, cache.findLatest(MEMBER_ID))).isTrue();
	}

	@Test
	void 자정이_지나_오늘이_없으면_2분이_안_됐어도_맡기고_남의_것은_그대로다() {
		GrassAutoRefreshService service = service();
		storeGrass(TODAY.atTime(23, 59, 30));
		fixAt(TODAY.atTime(23, 59, 59));
		assertThat(service.offerOwn(MEMBER_ID, cache.findLatest(MEMBER_ID))).isFalse();

		fixAt(TODAY.plusDays(1).atStartOfDay());
		assertThat(service.offer(MEMBER_ID, cache.findLatest(MEMBER_ID))).isFalse();
		assertThat(service.offerOwn(MEMBER_ID, cache.findLatest(MEMBER_ID))).isTrue();
		manual.runAll();

		assertThat(cache.findLatest(MEMBER_ID).orElseThrow().to()).isEqualTo(TODAY.plusDays(1));
		assertThat(service.offerOwn(MEMBER_ID, cache.findLatest(MEMBER_ID))).isFalse();
		assertThat(fakeGrass.callCount()).isEqualTo(1);
	}

	@Test
	void 오늘이_없으면_남은_상한이_적어도_맡기고_상한이_바닥이면_맡기지_않는다() {
		storeGrass(TODAY.atTime(23, 59, 30));
		fixAt(TODAY.plusDays(1).atTime(0, 0, 1));
		Optional<GrassSnapshot> yesterday = cache.findLatest(MEMBER_ID);

		GrassAutoRefreshService low = service(100, manual);
		low.reserveCalls(99);
		assertThat(low.offerOwn(MEMBER_ID, yesterday)).isTrue();

		GrassAutoRefreshService empty = service(100, manual);
		empty.reserveCalls(100);
		assertThat(empty.offerOwn(MEMBER_ID, yesterday)).isFalse();
	}

	// 실제 클라이언트는 응답에 빠진 날이 있으면 API_ERROR로 끝낸다(GitHubGrassClient.daysBetween)
	@Test
	void 받은_값에도_오늘이_없으면_실패로_세어_10분_쉰다() {
		GrassAutoRefreshService service = service();
		storeGrass(TODAY.atTime(23, 59, 30));
		LocalDateTime midnight = TODAY.plusDays(1).atStartOfDay();
		fixAt(midnight);
		fakeGrass.respondWith((login, from, to, call) -> FakeGrassClient.uniform(from, to.minusDays(1), 1));
		assertThat(service.offerOwn(MEMBER_ID, cache.findLatest(MEMBER_ID))).isTrue();
		manual.runAll();

		for (int second = 0; second < 600; second += 30) {
			fixAt(midnight.plusSeconds(second));
			assertThat(service.offerOwn(MEMBER_ID, cache.findLatest(MEMBER_ID))).isFalse();
		}
		assertThat(fakeGrass.callCount()).isEqualTo(1);
		fixAt(midnight.plusMinutes(10));
		assertThat(service.offerOwn(MEMBER_ID, cache.findLatest(MEMBER_ID))).isTrue();
	}

	@Test
	void 월요일_자정에는_오늘이_없어도_판정_40분_뒤까지_맡기지_않는다() {
		GrassAutoRefreshService service = service();
		// 2026-10-18 일요일에 받은 캐시
		LocalDate sunday = LocalDate.of(2026, 10, 18);
		fixAt(sunday.atTime(23, 59));
		cache.refresh(MEMBER_ID, 1007L, "user7");

		fixAt(sunday.plusDays(1).atStartOfDay());
		assertThat(service.offerOwn(MEMBER_ID, cache.findLatest(MEMBER_ID))).isFalse();
		fixAt(sunday.plusDays(1).atTime(7, 40));
		assertThat(service.offerOwn(MEMBER_ID, cache.findLatest(MEMBER_ID))).isTrue();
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
