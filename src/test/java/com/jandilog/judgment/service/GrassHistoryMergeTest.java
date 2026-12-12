package com.jandilog.judgment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.jandilog.judgment.dto.GrassDay;
import com.jandilog.judgment.dto.GrassSnapshot;

// 전체 이력 캐시에 최근 구간 합치기 (2026-12-12 잔디 최신화): 구간 안 날짜만 바꾸고 구간 밖은 그대로, TTL 26시간 다시
class GrassHistoryMergeTest {

	private static final ZoneId KST = ZoneId.of("Asia/Seoul");
	private static final LocalDate TODAY = LocalDate.of(2026, 10, 14);
	private static final LocalDateTime NOW = TODAY.atTime(12, 0);
	private static final LocalDateTime OLD_FETCHED_AT = TODAY.atTime(6, 0);
	private static final long MEMBER_ID = 7L;

	private final Map<String, String> store = new ConcurrentHashMap<>();
	private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
	private final GrassSnapshotJson codec = new GrassSnapshotJson(objectMapper);
	private ValueOperations<String, String> operations;
	private GrassHistoryCacheService history;

	@BeforeEach
	@SuppressWarnings("unchecked")
	void setUp() {
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		operations = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(operations);
		when(operations.get(anyString())).thenAnswer(call -> store.get(call.<String>getArgument(0)));
		doAnswer(call -> store.put(call.getArgument(0), call.getArgument(1))).when(operations)
				.set(anyString(), anyString(), any(Duration.class));
		history = new GrassHistoryCacheService(redis, mock(GrassHistoryClient.class),
				Clock.fixed(NOW.atZone(KST).toInstant(), KST), objectMapper);
	}

	private static GrassSnapshot snapshot(LocalDate from, LocalDate to, int count, LocalDateTime fetchedAt) {
		List<GrassDay> days = new ArrayList<>();
		for (LocalDate day = from; !day.isAfter(to); day = day.plusDays(1)) {
			days.add(new GrassDay(day, count));
		}
		return new GrassSnapshot(MEMBER_ID, from, to, fetchedAt, days);
	}

	private void putHistory(GrassSnapshot snapshot) throws Exception {
		store.put(GrassHistoryCacheService.key(MEMBER_ID), codec.write(snapshot));
	}

	@Test
	void 구간_안_날짜만_바뀌고_구간_밖은_그대로다() throws Exception {
		putHistory(snapshot(LocalDate.of(2025, 1, 1), TODAY, 5, OLD_FETCHED_AT));
		GrassSnapshot recent = snapshot(LocalDate.of(2026, 10, 5), TODAY, 2, NOW);

		assertThat(history.mergeRecent(MEMBER_ID, recent)).isTrue();

		GrassSnapshot merged = history.find(MEMBER_ID).orElseThrow();
		assertThat(merged.from()).isEqualTo(LocalDate.of(2025, 1, 1));
		assertThat(merged.to()).isEqualTo(TODAY);
		assertThat(merged.fetchedAt()).isEqualTo(NOW);
		assertThat(merged.days()).filteredOn(d -> d.date().isBefore(recent.from())).allMatch(d -> d.count() == 5);
		assertThat(merged.days()).filteredOn(d -> !d.date().isBefore(recent.from())).allMatch(d -> d.count() == 2);
		verify(operations).set(eq(GrassHistoryCacheService.key(MEMBER_ID)), anyString(), eq(Duration.ofHours(26)));
	}

	@Test
	void 전체_이력이_어제까지면_오늘까지_늘린다() throws Exception {
		putHistory(snapshot(LocalDate.of(2026, 1, 1), TODAY.minusDays(1), 5, OLD_FETCHED_AT.minusDays(1)));

		history.mergeRecent(MEMBER_ID, snapshot(LocalDate.of(2026, 10, 5), TODAY, 2, NOW));

		GrassSnapshot merged = history.find(MEMBER_ID).orElseThrow();
		assertThat(merged.to()).isEqualTo(TODAY);
		assertThat(merged.days()).hasSize((int) (TODAY.toEpochDay() - LocalDate.of(2026, 1, 1).toEpochDay() + 1));
	}

	@Test
	void 가입일이_구간_안이면_가입일_앞_날짜는_넣지_않는다() throws Exception {
		LocalDate joined = LocalDate.of(2026, 10, 9);
		putHistory(snapshot(joined, TODAY, 5, OLD_FETCHED_AT));

		history.mergeRecent(MEMBER_ID, snapshot(LocalDate.of(2026, 10, 5), TODAY, 2, NOW));

		GrassSnapshot merged = history.find(MEMBER_ID).orElseThrow();
		assertThat(merged.from()).isEqualTo(joined);
		assertThat(merged.days()).allMatch(d -> d.count() == 2);
	}

	@Test
	void 전체_이력이_없으면_저장하지_않는다() {
		assertThat(history.mergeRecent(MEMBER_ID, snapshot(LocalDate.of(2026, 10, 5), TODAY, 2, NOW))).isFalse();

		verify(operations, never()).set(anyString(), anyString(), any(Duration.class));
	}

	@Test
	void 두_구간_사이가_비면_합치지_않는다() throws Exception {
		putHistory(snapshot(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 10, 1), 5, OLD_FETCHED_AT.minusDays(13)));

		assertThat(history.mergeRecent(MEMBER_ID, snapshot(LocalDate.of(2026, 10, 5), TODAY, 2, NOW))).isFalse();

		assertThat(history.find(MEMBER_ID).orElseThrow().to()).isEqualTo(LocalDate.of(2026, 10, 1));
	}

	@Test
	void Redis를_읽지_못하면_건드리지_않는다() {
		when(operations.get(anyString())).thenThrow(new RedisConnectionFailureException("down"));

		assertThat(history.mergeRecent(MEMBER_ID, snapshot(LocalDate.of(2026, 10, 5), TODAY, 2, NOW))).isFalse();

		verify(operations, never()).set(anyString(), anyString(), any(Duration.class));
	}

}
