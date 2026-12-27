package com.jandilog.profile.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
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
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import tools.jackson.databind.ObjectMapper;
import com.jandilog.judgment.dto.GrassDay;
import com.jandilog.judgment.dto.GrassSnapshot;
import com.jandilog.judgment.repository.JudgmentSourceRepository;
import com.jandilog.judgment.service.GrassAutoRefreshService;
import com.jandilog.judgment.service.GrassCacheService;
import com.jandilog.judgment.service.GrassFetchFailures;
import com.jandilog.judgment.service.GrassHistoryCacheService;
import com.jandilog.judgment.service.GrassHistoryClient;
import com.jandilog.judgment.service.GrassViewFillService;
import com.jandilog.member.domain.Member;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.profile.dto.ActivityLogDay;
import com.jandilog.profile.dto.ActivityPeriod;
import com.jandilog.profile.dto.ProfileGrass;
import com.jandilog.profile.dto.ProfileView;
import com.jandilog.profile.repository.ProfileActivityRepository;
import com.jandilog.team.query.TeamReadModel;
import com.jandilog.testsupport.auth.MutableClock;
import com.jandilog.testsupport.judgment.FakeGrassClient;
import com.jandilog.warning.service.WarningRecalculationService;

// GitHub 가입일 joinedOn (2026-12-27 사용자 결정): 전체 이력 캐시로만 알고, 프로필 잔디와 활동 내역이 같은 값이다
class GrassJoinedOnTest {

	private static final ZoneId KST = ZoneId.of("Asia/Seoul");
	// 2026-10-14 수요일 12:00 KST. 2주 캐시 구간은 10-05~10-14
	private static final LocalDateTime NOW = LocalDateTime.of(2026, 10, 14, 12, 0);
	private static final LocalDate TODAY = NOW.toLocalDate();
	private static final LocalDate JOINED = LocalDate.of(2026, 3, 30);
	private static final long MEMBER_ID = 7L;
	private static final long VIEWER_ID = 8L;
	private static final String LOGIN = "octocat";
	private static final String HISTORY_KEY = GrassHistoryCacheService.key(MEMBER_ID);

	private final Map<String, String> store = new ConcurrentHashMap<>();
	private final MutableClock clock = new MutableClock();
	private ValueOperations<String, String> operations;
	private GrassCacheService twoWeeks;
	private GrassHistoryCacheService history;
	private GrassHistoryClient historyClient;
	private ProfileService profiles;
	private ActivityLogService activityLogs;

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

		ObjectMapper objectMapper = new ObjectMapper();
		GrassFetchFailures failures = new GrassFetchFailures(clock);
		twoWeeks = new GrassCacheService(redis, new FakeGrassClient(), clock, objectMapper, failures);
		historyClient = mock(GrassHistoryClient.class);
		history = new GrassHistoryCacheService(redis, historyClient, clock, objectMapper);

		Member member = Member.createActive(1007L, LOGIN, LOGIN, LocalDateTime.of(2026, 1, 1, 0, 0));
		ReflectionTestUtils.setField(member, "id", MEMBER_ID);
		MemberRepository members = mock(MemberRepository.class);
		when(members.findById(MEMBER_ID)).thenReturn(Optional.of(member));
		JudgmentSourceRepository source = mock(JudgmentSourceRepository.class);
		ProfileActivityRepository activity = mock(ProfileActivityRepository.class);
		GrassViewFillService fill = mock(GrassViewFillService.class);
		GrassAutoRefreshService autoRefresh = mock(GrassAutoRefreshService.class);
		profiles = new ProfileService(members, activity, twoWeeks, history, mock(WarningRecalculationService.class),
				mock(TeamReadModel.class), fill, failures, autoRefresh, source, clock);
		activityLogs = new ActivityLogService(members, source, activity, twoWeeks, history, fill, autoRefresh,
				profiles, clock);
	}

	private void storeTwoWeeks() {
		twoWeeks.refresh(MEMBER_ID, 1007L, LOGIN);
	}

	private void storeHistory(LocalDate joined) {
		when(historyClient.fetchAllDailyContributions(any(), anyString(), any()))
				.thenReturn(days(joined, TODAY));
		history.refresh(MEMBER_ID, 1007L, LOGIN);
	}

	private static List<GrassDay> days(LocalDate from, LocalDate to) {
		return from.datesUntil(to.plusDays(1)).map(date -> new GrassDay(date, 1)).toList();
	}

	private ProfileGrass grass(boolean mine) {
		return profiles.grass(new ProfileView(MEMBER_ID, LOGIN, LOGIN, null, mine));
	}

	// 활동 내역의 가입일. 본인·남, 이번 주·올해 순
	private List<String> activityJoinedOn() {
		List<String> values = new ArrayList<>();
		for (ActivityPeriod period : ActivityPeriod.values()) {
			values.add(activityLogs.mine(MEMBER_ID, period).joinedOn());
			values.add(activityLogs.of(VIEWER_ID, Long.toString(MEMBER_ID), period).joinedOn());
		}
		return values;
	}

	// 본인·남의 프로필과 활동 내역 네 가지가 모두 같은 값인지 본다
	private void assertJoinedOnEverywhere(String expected) {
		assertThat(grass(true).joinedOn()).isEqualTo(expected);
		assertThat(grass(false).joinedOn()).isEqualTo(expected);
		assertThat(activityJoinedOn()).hasSize(4).allSatisfy(value -> assertThat(value).isEqualTo(expected));
	}

	@Test
	void 전체_이력이_있으면_첫_날이_가입일이다() {
		storeTwoWeeks();
		storeHistory(JOINED);

		assertJoinedOnEverywhere("2026-03-30");
	}

	@Test
	void 이번_주에_가입했어도_2주_캐시의_첫_날이_아니라_가입일이다() {
		storeTwoWeeks();
		storeHistory(TODAY.minusDays(1));

		assertJoinedOnEverywhere("2026-10-13");
	}

	// 2주 캐시가 없으면 가입 전 날이 어느 캐시에도 없다
	@Test
	void 이번_주에_가입하고_2주_캐시가_없으면_가입_전_날은_0이고_오늘_뒤는_null이다() {
		storeHistory(TODAY.minusDays(1));

		assertThat(activityLogs.of(VIEWER_ID, Long.toString(MEMBER_ID), ActivityPeriod.THIS_WEEK).days())
				.extracting(ActivityLogDay::contributionCount)
				.containsExactly(0, 1, 1, null, null, null, null);
	}

	@Test
	void 최근_구간을_합쳐도_가입일은_그대로다() {
		LocalDate joined = TODAY.minusDays(1);
		storeHistory(joined);
		LocalDate from = GrassCacheService.defaultFrom(TODAY);

		assertThat(history.mergeRecent(MEMBER_ID, new GrassSnapshot(MEMBER_ID, from, TODAY, NOW, days(from, TODAY))))
				.isTrue();

		assertJoinedOnEverywhere(joined.toString());
	}

	@Test
	void 두_주_캐시만_있으면_첫_날을_가입일로_주지_않는다() {
		storeTwoWeeks();

		assertThat(grass(true).from()).isEqualTo("2026-10-05");
		assertJoinedOnEverywhere(null);
	}

	@Test
	void 전체_이력이_깨졌으면_null이다() {
		storeTwoWeeks();
		store.put(HISTORY_KEY, "{깨짐");

		assertJoinedOnEverywhere(null);
	}

	@Test
	void 전체_이력을_읽지_못하면_null이다() {
		storeTwoWeeks();
		storeHistory(JOINED);
		when(operations.get(HISTORY_KEY)).thenThrow(new RedisConnectionFailureException("읽기 실패 시험"));

		assertJoinedOnEverywhere(null);
	}

	@Test
	void 캐시가_둘_다_없거나_Redis를_전혀_읽지_못하면_잔디도_활동_내역의_가입일도_null이다() {
		assertThat(grass(true)).isNull();
		assertThat(grass(false)).isNull();
		assertThat(activityJoinedOn()).hasSize(4).containsOnlyNulls();

		when(operations.get(anyString())).thenThrow(new RedisConnectionFailureException("읽기 실패 시험"));
		assertThat(grass(true)).isNull();
		assertThat(grass(false)).isNull();
		assertThat(activityJoinedOn()).hasSize(4).containsOnlyNulls();
		verifyNoInteractions(historyClient);
	}

}
