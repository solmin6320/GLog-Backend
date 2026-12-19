package com.jandilog.judgment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.dto.GrassDay;
import com.jandilog.judgment.dto.GrassRefreshResult;
import com.jandilog.judgment.dto.GrassSnapshot;
import com.jandilog.member.domain.Member;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.testsupport.auth.MutableClock;
import com.jandilog.testsupport.judgment.FakeGrassClient;

// 잔디 [새로고침] (2026-12-12 사용자 결정): 성공, 10분 안 재시도 거부와 retryAfterSeconds, Redis 장애, GitHub 실패와 간격 유지
class GrassManualRefreshServiceTest {

	private static final ZoneId KST = ZoneId.of("Asia/Seoul");
	private static final LocalDateTime NOW = LocalDateTime.of(2026, 10, 14, 12, 0);
	private static final LocalDate TODAY = NOW.toLocalDate();
	private static final long MEMBER_ID = 7L;
	private static final String LOGIN = "octocat";

	private final Map<String, String> store = new ConcurrentHashMap<>();
	private final MutableClock clock = new MutableClock();
	private final FakeGrassClient fakeGrass = new FakeGrassClient();
	private final List<Object> events = new java.util.concurrent.CopyOnWriteArrayList<>();
	private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
	private StringRedisTemplate redis;
	private ValueOperations<String, String> operations;
	private GrassHistoryClient historyClient;
	private GrassFetchFailures failures;
	private GrassCacheService cache;
	private GrassHistoryCacheService history;
	private GrassManualRefreshService service;
	private MemberRepository memberRepository;
	private GrassMondayFreeze freeze;
	private GrassAutoRefreshService budget;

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
		when(operations.setIfAbsent(anyString(), anyString(), any(Duration.class)))
				.thenAnswer(call -> store.putIfAbsent(call.getArgument(0), call.getArgument(1)) == null);
		when(redis.getExpire(anyString(), eq(TimeUnit.SECONDS))).thenReturn(420L);
		failures = new GrassFetchFailures(clock);
		cache = new GrassCacheService(redis, fakeGrass, clock, objectMapper, failures);
		historyClient = mock(GrassHistoryClient.class);
		history = new GrassHistoryCacheService(redis, historyClient, clock, objectMapper);
		memberRepository = mock(MemberRepository.class);
		Member member = Member.createActive(1007L, LOGIN, "옥토캣", LocalDateTime.of(2026, 1, 1, 0, 0));
		ReflectionTestUtils.setField(member, "id", MEMBER_ID);
		when(memberRepository.findById(MEMBER_ID)).thenReturn(Optional.of(member));
		when(memberRepository.findById(8L)).thenReturn(Optional.empty());
		freeze = new GrassMondayFreeze(clock, "0 0 7 * * MON");
		useHourlyLimit(1500);
	}

	// 시간당 예산을 정한 자동 갱신 서비스와 함께 새로 만든다. 예산만 쓰고 자동 갱신은 맡기지 않는다
	private void useHourlyLimit(int hourlyLimit) {
		if (budget != null) {
			budget.stop();
		}
		budget = new GrassAutoRefreshService(memberRepository, cache, history, failures, freeze, clock, hourlyLimit,
				GrassAutoRefreshService.newExecutor());
		service = new GrassManualRefreshService(redis, memberRepository, cache, history, failures, freeze, budget,
				clock, events::add);
	}

	@AfterEach
	void tearDown() {
		fakeGrass.reset();
		budget.stop();
	}

	private static List<GrassDay> days(LocalDate from, LocalDate to, int count) {
		List<GrassDay> days = new ArrayList<>();
		for (LocalDate day = from; !day.isAfter(to); day = day.plusDays(1)) {
			days.add(new GrassDay(day, count));
		}
		return days;
	}

	private ApiException refreshFails() {
		return catchThrowableOfType(ApiException.class, () -> service.refreshMine(MEMBER_ID));
	}

	@Test
	void 성공하면_오늘_캐시를_덮어쓰고_갱신_시각과_다음_시각을_준다() {
		GrassRefreshResult result = service.refreshMine(MEMBER_ID);

		assertThat(result.fetchedAt()).isEqualTo("2026-10-14T12:00:00");
		assertThat(result.nextAvailableAt()).isEqualTo("2026-10-14T12:10:00");
		assertThat(cache.find(MEMBER_ID, TODAY)).isPresent();
		assertThat(fakeGrass.calls().get(0).from()).isEqualTo(GrassCacheService.defaultFrom(TODAY));
		verify(operations).setIfAbsent("grassrefresh:7", "2026-10-14T12:00:00", Duration.ofMinutes(10));
		// 성공하면 내 프로필 GitHub 정보도 다시 불러오게 알린다
		assertThat(events).containsExactly(new GrassManuallyRefreshedEvent(MEMBER_ID));
	}

	@Test
	void 거부되면_GitHub_프로필_갱신을_알리지_않는다() {
		fixAt(LocalDateTime.of(2026, 10, 12, 7, 39));

		refreshFails();

		assertThat(events).isEmpty();
	}

	private void fixAt(LocalDateTime kst) {
		clock.fixAt(kst.atZone(KST).toInstant());
	}

	@Test
	void 월요일_07시39분은_간격_키를_잡지_않고_07시40분까지_남은_초로_거부한다() {
		// 2026-10-12 월요일
		fixAt(LocalDateTime.of(2026, 10, 12, 7, 39));

		ApiException e = refreshFails();

		assertThat(e.getErrorCode()).isEqualTo(ErrorCode.GRASS_REFRESH_TOO_SOON);
		assertThat(e.getExtensions()).containsEntry("retryAfterSeconds", 60L)
				.containsEntry("reason", "JUDGMENT_PROTECTION");
		assertThat(fakeGrass.callCount()).isZero();
		verify(operations, never()).setIfAbsent(anyString(), anyString(), any(Duration.class));
	}

	@Test
	void 월요일_00시는_7시간_40분_남은_초로_거부한다() {
		fixAt(LocalDateTime.of(2026, 10, 12, 0, 0));

		assertThat(refreshFails().getExtensions()).containsEntry("retryAfterSeconds", 7 * 3600L + 40 * 60L);
	}

	@Test
	void 월요일_07시도_판정_뒤_보류_재시도가_끝나기_전이라_거부한다() {
		fixAt(LocalDateTime.of(2026, 10, 12, 7, 0));

		ApiException e = refreshFails();

		assertThat(e.getErrorCode()).isEqualTo(ErrorCode.GRASS_REFRESH_TOO_SOON);
		assertThat(e.getExtensions()).containsEntry("retryAfterSeconds", 40 * 60L);
		assertThat(fakeGrass.callCount()).isZero();
	}

	@Test
	void 월요일_07시40분부터는_누를_수_있다() {
		fixAt(LocalDateTime.of(2026, 10, 12, 7, 40));

		GrassRefreshResult result = service.refreshMine(MEMBER_ID);

		assertThat(result.fetchedAt()).isEqualTo("2026-10-12T07:40:00");
		assertThat(fakeGrass.callCount()).isEqualTo(1);
	}

	@Test
	void 일요일_23시59분은_누를_수_있다() {
		fixAt(LocalDateTime.of(2026, 10, 11, 23, 59));

		assertThat(service.refreshMine(MEMBER_ID).nextAvailableAt()).isEqualTo("2026-10-12T00:09:00");
		assertThat(fakeGrass.callCount()).isEqualTo(1);
	}

	@Test
	void 간격_키를_잡는_동안_월요일_00시를_넘기면_GitHub를_부르지_않고_간격_키를_돌려준다() {
		useHourlyLimit(1);
		fixAt(LocalDateTime.of(2026, 10, 11, 23, 59, 59));
		when(operations.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenAnswer(call -> {
			fixAt(LocalDateTime.of(2026, 10, 12, 0, 0, 1));
			return true;
		});

		ApiException e = refreshFails();

		assertThat(e.getErrorCode()).isEqualTo(ErrorCode.GRASS_REFRESH_TOO_SOON);
		assertThat(e.getExtensions()).containsEntry("retryAfterSeconds", 7 * 3600L + 40 * 60L - 1)
				.containsEntry("reason", "JUDGMENT_PROTECTION");
		assertThat(fakeGrass.callCount()).isZero();
		assertThat(cache.find(MEMBER_ID, LocalDate.of(2026, 10, 12))).isEmpty();
		verify(redis).delete("grassrefresh:7");
	}

	@Test
	void 시간당_예산이_바닥이면_간격_키를_잡지_않고_다음_정시까지_남은_초로_거부한다() {
		useHourlyLimit(1);
		service.refreshMine(MEMBER_ID);
		store.remove(GrassManualRefreshService.key(MEMBER_ID));
		clock.fixAt(NOW.plusMinutes(11).atZone(KST).toInstant());

		ApiException e = refreshFails();

		assertThat(e.getErrorCode()).isEqualTo(ErrorCode.GRASS_REFRESH_TOO_SOON);
		assertThat(e.getExtensions()).containsEntry("retryAfterSeconds", 2940L).containsEntry("reason", "GLOBAL_QUOTA");
		assertThat(fakeGrass.callCount()).isEqualTo(1);
		assertThat(store).doesNotContainKey(GrassManualRefreshService.key(MEMBER_ID));
		verify(operations, times(1)).setIfAbsent(anyString(), anyString(), any(Duration.class));

		// 13:00 KST 새 창에서는 다시 누를 수 있다
		clock.fixAt(NOW.plusMinutes(60).atZone(KST).toInstant());
		assertThat(service.refreshMine(MEMBER_ID).fetchedAt()).isEqualTo("2026-10-14T13:00:00");
	}

	@Test
	void 자동_갱신이_예산을_다_쓰면_새로고침도_거부한다() {
		useHourlyLimit(1);
		assertThat(budget.reserveCall()).isTrue();

		ApiException e = refreshFails();

		assertThat(e.getErrorCode()).isEqualTo(ErrorCode.GRASS_REFRESH_TOO_SOON);
		assertThat(e.getExtensions()).containsEntry("retryAfterSeconds", 3600L).containsEntry("reason", "GLOBAL_QUOTA");
		assertThat(fakeGrass.callCount()).isZero();
	}

	@Test
	void 간격에_막히거나_Redis를_못_쓰면_잡은_예산을_돌려준다() {
		useHourlyLimit(2);
		service.refreshMine(MEMBER_ID);

		assertThat(refreshFails().getErrorCode()).isEqualTo(ErrorCode.GRASS_REFRESH_TOO_SOON);
		when(operations.setIfAbsent(anyString(), anyString(), any(Duration.class)))
				.thenThrow(new RedisConnectionFailureException("down"));
		assertThat(refreshFails().getErrorCode()).isEqualTo(ErrorCode.INTERNAL_ERROR);

		assertThat(budget.reserveCall()).isTrue();
		assertThat(budget.reserveCall()).isFalse();
	}

	@Test
	void 오늘_캐시가_있어도_다시_불러_덮어쓴다() {
		service.refreshMine(MEMBER_ID);
		store.remove(GrassManualRefreshService.key(MEMBER_ID));
		clock.fixAt(NOW.plusMinutes(11).atZone(KST).toInstant());

		GrassRefreshResult result = service.refreshMine(MEMBER_ID);

		assertThat(fakeGrass.callCount()).isEqualTo(2);
		assertThat(result.fetchedAt()).isEqualTo("2026-10-14T12:11:00");
		assertThat(cache.find(MEMBER_ID, TODAY).orElseThrow().days()).allMatch(d -> d.count() == 2);
	}

	@Test
	void 간격_안에_다시_누르면_남은_초와_함께_거부하고_GitHub를_부르지_않는다() {
		service.refreshMine(MEMBER_ID);

		ApiException e = refreshFails();

		assertThat(e.getErrorCode()).isEqualTo(ErrorCode.GRASS_REFRESH_TOO_SOON);
		assertThat(e.getExtensions()).containsEntry("retryAfterSeconds", 420L).containsEntry("reason", "INTERVAL");
		assertThat(fakeGrass.callCount()).isEqualTo(1);
	}

	@Test
	void 남은_시간을_알_수_없으면_보수적으로_답한다() {
		store.put(GrassManualRefreshService.key(MEMBER_ID), "2026-10-14T11:59:00");
		when(redis.getExpire(anyString(), eq(TimeUnit.SECONDS))).thenReturn(-2L);

		assertThat(refreshFails().getExtensions()).containsEntry("retryAfterSeconds", 1L);

		when(redis.getExpire(anyString(), eq(TimeUnit.SECONDS))).thenReturn(-1L);
		assertThat(refreshFails().getExtensions()).containsEntry("retryAfterSeconds", 600L);
	}

	@Test
	void Redis를_쓰지_못하면_GitHub를_부르지_않고_내부_오류로_거부한다() {
		when(operations.setIfAbsent(anyString(), anyString(), any(Duration.class)))
				.thenThrow(new RedisConnectionFailureException("down"));

		assertThat(refreshFails().getErrorCode()).isEqualTo(ErrorCode.INTERNAL_ERROR);
		assertThat(fakeGrass.callCount()).isZero();
	}

	@Test
	void GitHub_조회_실패는_GRASS_FETCH_FAILED이고_간격은_남는다() {
		fakeGrass.failWith(HoldReason.API_ERROR);

		assertThat(refreshFails().getErrorCode()).isEqualTo(ErrorCode.GRASS_FETCH_FAILED);
		assertThat(events).isEmpty();
		assertThat(failures.lastFailure(MEMBER_ID, LOGIN)).contains(HoldReason.API_ERROR);

		fakeGrass.reset();
		assertThat(refreshFails().getErrorCode()).isEqualTo(ErrorCode.GRASS_REFRESH_TOO_SOON);
		assertThat(fakeGrass.callCount()).isZero();
	}

	@Test
	void 아이디_불일치는_GRASS_IDENTITY_MISMATCH이고_잔디_상태와_같은_기록을_남긴다() {
		fakeGrass.failWith(HoldReason.IDENTITY_MISMATCH);

		assertThat(refreshFails().getErrorCode()).isEqualTo(ErrorCode.GRASS_IDENTITY_MISMATCH);
		assertThat(failures.lastFailure(MEMBER_ID, LOGIN)).contains(HoldReason.IDENTITY_MISMATCH);
		assertThat(store).containsKey(GrassManualRefreshService.key(MEMBER_ID));
	}

	@Test
	void 없는_회원은_간격_키도_잡지_않고_거부한다() {
		ApiException e = catchThrowableOfType(ApiException.class, () -> service.refreshMine(8L));

		assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FORBIDDEN);
		verify(operations, never()).setIfAbsent(anyString(), anyString(), any(Duration.class));
	}

	@Test
	void 전체_이력이_있으면_최근_구간만_합치고_전체_이력은_다시_부르지_않는다() throws Exception {
		LocalDate from = LocalDate.of(2025, 1, 1);
		store.put(GrassHistoryCacheService.key(MEMBER_ID), new GrassSnapshotJson(objectMapper).write(
				new GrassSnapshot(MEMBER_ID, from, TODAY, TODAY.atTime(6, 0), days(from, TODAY, 5))));

		service.refreshMine(MEMBER_ID);

		GrassSnapshot merged = history.find(MEMBER_ID).orElseThrow();
		assertThat(merged.fetchedAt()).isEqualTo(NOW);
		assertThat(merged.days()).filteredOn(d -> d.date().isBefore(GrassCacheService.defaultFrom(TODAY)))
				.allMatch(d -> d.count() == 5);
		verify(historyClient, never()).fetchAllDailyContributions(anyLong(), anyString(), any());
	}

	@Test
	void 전체_이력이_없으면_한_번_채운다() {
		LocalDate from = LocalDate.of(2025, 1, 1);
		when(historyClient.fetchAllDailyContributions(1007L, LOGIN, TODAY)).thenReturn(days(from, TODAY, 3));

		service.refreshMine(MEMBER_ID);

		assertThat(history.find(MEMBER_ID).orElseThrow().from()).isEqualTo(from);
	}

	@Test
	void 전체_이력_채우기가_실패해도_성공으로_답한다() {
		when(historyClient.fetchAllDailyContributions(1007L, LOGIN, TODAY))
				.thenThrow(new GrassFetchException(HoldReason.API_ERROR, "실패"));

		GrassRefreshResult result = service.refreshMine(MEMBER_ID);

		assertThat(result.fetchedAt()).isEqualTo("2026-10-14T12:00:00");
		assertThat(history.find(MEMBER_ID)).isEmpty();
	}

}
