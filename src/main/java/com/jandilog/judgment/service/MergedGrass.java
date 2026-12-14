package com.jandilog.judgment.service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import com.jandilog.judgment.dto.GrassDay;
import com.jandilog.judgment.dto.GrassSnapshot;

// 2주 캐시(grass:)와 전체 이력 캐시(grasshistory:)를 날짜별로 합친 잔디 (2026-12-14 사용자 결정, 기능명세서 5장).
// 같은 날이 둘 다 있으면 더 최근에 받은 쪽을 쓰고, 받은 시각이 같으면 2주 캐시를 쓴다.
// fetchedAt은 합친 캐시 중 가장 최근에 받은 시각이다
public final class MergedGrass {

	private final Map<LocalDate, GrassDay> days;
	private final LocalDateTime fetchedAt;

	private MergedGrass(Map<LocalDate, GrassDay> days, LocalDateTime fetchedAt) {
		this.days = days;
		this.fetchedAt = fetchedAt;
	}

	// 둘 다 없으면 빈 값
	public static Optional<MergedGrass> of(Optional<GrassSnapshot> recent, Optional<GrassSnapshot> history) {
		if (recent.isEmpty() && history.isEmpty()) {
			return Optional.empty();
		}
		if (history.isEmpty() || recent.isEmpty()) {
			GrassSnapshot only = recent.orElseGet(history::get);
			return Optional.of(new MergedGrass(byDate(only), only.fetchedAt()));
		}
		GrassSnapshot two = recent.get();
		GrassSnapshot all = history.get();
		boolean historyNewer = all.fetchedAt().isAfter(two.fetchedAt());
		GrassSnapshot older = historyNewer ? two : all;
		GrassSnapshot newer = historyNewer ? all : two;
		Map<LocalDate, GrassDay> merged = byDate(older);
		merged.putAll(byDate(newer));
		return Optional.of(new MergedGrass(merged, newer.fetchedAt()));
	}

	private static Map<LocalDate, GrassDay> byDate(GrassSnapshot snapshot) {
		Map<LocalDate, GrassDay> map = new HashMap<>();
		snapshot.days().forEach(day -> map.put(day.date(), day));
		return map;
	}

	// 그날이 어느 캐시에도 없으면 null
	public GrassDay day(LocalDate date) {
		return days.get(date);
	}

	// from~to 날짜가 모두 있는가
	public boolean covers(LocalDate from, LocalDate to) {
		for (LocalDate date = from; !date.isAfter(to); date = date.plusDays(1)) {
			if (!days.containsKey(date)) {
				return false;
			}
		}
		return true;
	}

	public LocalDateTime fetchedAt() {
		return fetchedAt;
	}

}
