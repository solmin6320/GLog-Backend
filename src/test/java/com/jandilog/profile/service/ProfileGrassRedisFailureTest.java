package com.jandilog.profile.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.jandilog.judgment.repository.JudgmentSourceRepository;
import com.jandilog.judgment.service.GrassAutoRefreshService;
import com.jandilog.judgment.service.GrassCacheService;
import com.jandilog.judgment.service.GrassCacheState;
import com.jandilog.judgment.service.GrassFetchFailures;
import com.jandilog.judgment.service.GrassHistoryCacheService;
import com.jandilog.judgment.service.GrassHistoryClient;
import com.jandilog.judgment.service.GrassViewFillService;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.profile.dto.ProfileGrass;
import com.jandilog.profile.dto.ProfileView;
import com.jandilog.profile.repository.ProfileActivityRepository;
import com.jandilog.team.query.TeamReadModel;
import com.jandilog.testsupport.auth.MutableClock;
import com.jandilog.testsupport.judgment.FakeGrassClient;
import com.jandilog.warning.service.WarningRecalculationService;

// Redis 장애 때 본인 프로필 잔디: 전체 이력을 읽지 못하면 채우지 않고, Redis 읽기 횟수도 남의 프로필과 같다
class ProfileGrassRedisFailureTest {

	private static final ZoneId KST = ZoneId.of("Asia/Seoul");
	// 2026-10-14 수요일 12:00 KST. 2주 캐시 구간은 10-05~10-14
	private static final LocalDateTime NOW = LocalDateTime.of(2026, 10, 14, 12, 0);
	private static final LocalDate TODAY = NOW.toLocalDate();
	private static final long MEMBER_ID = 7L;
	private static final String LOGIN = "octocat";

	private final Map<String, String> store = new ConcurrentHashMap<>();
	private final MutableClock clock = new MutableClock();
	private final FakeGrassClient fakeGrass = new FakeGrassClient();
	private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
	private ValueOperations<String, String> operations;
	private GrassCacheService grass;
	private GrassHistoryClient historyClient;
	private GrassViewFillService fill;
	private ProfileService service;

	@BeforeEach
	@SuppressWarnings("unchecked")
	void setUp() {
		clock.fixAt(NOW.atZone(KST).toInstant());
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		operations = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(operations);
		when(operations.get(anyString())).thenAnswer(call -> store.get(call.<String>getArgument(0)));
		doAnswer(call -> store.put(call.getArgument(0), call.getArgument(1))).when(operations)
				.set(anyString(), anyString(), any(Duration.class));
		grass = new GrassCacheService(redis, fakeGrass, clock, objectMapper, new GrassFetchFailures(clock));
		historyClient = mock(GrassHistoryClient.class);
		GrassHistoryCacheService history = new GrassHistoryCacheService(redis, historyClient, clock, objectMapper);
		fill = mock(GrassViewFillService.class);
		service = new ProfileService(mock(MemberRepository.class), mock(ProfileActivityRepository.class), grass,
				history, mock(WarningRecalculationService.class), mock(TeamReadModel.class), fill,
				new GrassFetchFailures(clock), mock(GrassAutoRefreshService.class), mock(JudgmentSourceRepository.class),
				clock);
	}

	@AfterEach
	void tearDown() {
		fakeGrass.reset();
	}

	private static ProfileView mine() {
		return new ProfileView(MEMBER_ID, "옥토캣", LOGIN, null, true);
	}

	private static ProfileView other() {
		return new ProfileView(MEMBER_ID, "옥토캣", LOGIN, null, false);
	}

	private void failAllReads() {
		when(operations.get(anyString())).thenThrow(new RedisConnectionFailureException("읽기 실패 시험"));
	}

	// 가짜 GitHub 응답으로 오늘 2주 캐시를 채우고 호출 기록은 지운다
	private void storeTwoWeeks() {
		grass.refresh(MEMBER_ID, 1007L, LOGIN);
		fakeGrass.reset();
		clearInvocations(operations);
	}

	@Test
	void 오늘_키를_읽지_못하면_어제_키는_읽지_않고_UNREADABLE이다() {
		failAllReads();

		assertThat(grass.latestState(MEMBER_ID)).isEqualTo(GrassCacheState.UNREADABLE);

		verify(operations, times(1)).get(anyString());
		verify(operations, never()).get(GrassCacheService.key(MEMBER_ID, TODAY.minusDays(1)));
	}

	@Test
	void 화면_채움도_오늘_키_한_번만_읽고_GitHub를_부르지_않는다() {
		failAllReads();

		assertThat(grass.fillForView(MEMBER_ID, 1007L, LOGIN)).isFalse();

		verify(operations, times(1)).get(anyString());
		assertThat(fakeGrass.callCount()).isZero();
	}

	@Test
	void 오늘_키가_없으면_어제_키를_읽는다() {
		assertThat(grass.latestState(MEMBER_ID)).isEqualTo(GrassCacheState.ABSENT);

		verify(operations).get(GrassCacheService.key(MEMBER_ID, TODAY));
		verify(operations).get(GrassCacheService.key(MEMBER_ID, TODAY.minusDays(1)));
	}

	@Test
	void Redis를_읽지_못하면_본인_프로필도_채우지_않고_읽기_횟수가_남의_프로필과_같다() {
		failAllReads();

		assertThat(service.grass(other())).isNull();
		int otherReads = readCount();
		clearInvocations(operations);

		assertThat(service.grass(mine())).isNull();

		assertThat(readCount()).isEqualTo(otherReads);
		verify(fill, never()).fillOwn(anyLong());
		assertThat(fakeGrass.callCount()).isZero();
		verify(historyClient, never()).fetchAllDailyContributions(any(), anyString(), any());
	}

	@Test
	void 전체_이력만_읽지_못하면_채우지_않고_2주_캐시로_답한다() {
		storeTwoWeeks();
		when(operations.get(GrassHistoryCacheService.key(MEMBER_ID)))
				.thenThrow(new RedisConnectionFailureException("읽기 실패 시험"));

		ProfileGrass result = service.grass(mine());

		assertThat(result).isNotNull();
		verify(fill, never()).fillOwn(anyLong());
		verify(operations, times(1)).get(GrassHistoryCacheService.key(MEMBER_ID));
	}

	@Test
	void 전체_이력이_확실히_없을_때만_본인_프로필에서_채운다() {
		service.grass(mine());

		verify(fill).fillOwn(MEMBER_ID);
		// 전체 이력은 한 번만 읽는다
		verify(operations, times(1)).get(eq(GrassHistoryCacheService.key(MEMBER_ID)));
	}

	private int readCount() {
		return (int) mockingDetails(operations).getInvocations().stream()
				.filter(invocation -> invocation.getMethod().getName().equals("get"))
				.count();
	}

}
