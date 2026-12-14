package com.jandilog.judgment.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.jandilog.judgment.dto.GrassDay;
import com.jandilog.judgment.dto.GrassSnapshot;

// 2주 캐시와 전체 이력 캐시 병합: 같은 날은 더 최근에 받은 쪽, 같은 시각이면 2주 캐시
class MergedGrassTest {

	private static final LocalDateTime MORNING = LocalDateTime.of(2026, 12, 14, 6, 0);
	private static final LocalDateTime NOON = LocalDateTime.of(2026, 12, 14, 12, 0);

	// from~to를 count로 채운 스냅샷
	private static GrassSnapshot snapshot(LocalDate from, LocalDate to, int count, LocalDateTime fetchedAt) {
		List<GrassDay> days = from.datesUntil(to.plusDays(1)).map(date -> new GrassDay(date, count)).toList();
		return new GrassSnapshot(1L, from, to, fetchedAt, days);
	}

	private static final LocalDate RECENT_FROM = LocalDate.of(2026, 12, 7);
	private static final LocalDate TODAY = LocalDate.of(2026, 12, 14);
	private static final LocalDate HISTORY_FROM = LocalDate.of(2026, 11, 1);

	@Test
	void 둘_다_없으면_빈_값이다() {
		assertThat(MergedGrass.of(Optional.empty(), Optional.empty())).isEmpty();
	}

	@Test
	void 하나만_있으면_그_캐시를_그대로_쓴다() {
		MergedGrass recentOnly = MergedGrass.of(Optional.of(snapshot(RECENT_FROM, TODAY, 2, NOON)), Optional.empty())
				.orElseThrow();
		assertThat(recentOnly.day(TODAY).count()).isEqualTo(2);
		assertThat(recentOnly.day(RECENT_FROM.minusDays(1))).isNull();
		assertThat(recentOnly.fetchedAt()).isEqualTo(NOON);

		MergedGrass historyOnly = MergedGrass.of(Optional.empty(), Optional.of(snapshot(HISTORY_FROM, TODAY, 3, MORNING)))
				.orElseThrow();
		assertThat(historyOnly.day(HISTORY_FROM).count()).isEqualTo(3);
		assertThat(historyOnly.fetchedAt()).isEqualTo(MORNING);
	}

	@Test
	void 겹친_날은_더_최근에_받은_2주_캐시를_쓰고_나머지는_전체_이력으로_채운다() {
		MergedGrass merged = MergedGrass.of(Optional.of(snapshot(RECENT_FROM, TODAY, 2, NOON)),
				Optional.of(snapshot(HISTORY_FROM, TODAY, 3, MORNING))).orElseThrow();

		assertThat(merged.day(TODAY).count()).isEqualTo(2);
		assertThat(merged.day(RECENT_FROM).count()).isEqualTo(2);
		assertThat(merged.day(RECENT_FROM.minusDays(1)).count()).isEqualTo(3);
		assertThat(merged.day(HISTORY_FROM).count()).isEqualTo(3);
		assertThat(merged.day(HISTORY_FROM.minusDays(1))).isNull();
		assertThat(merged.fetchedAt()).isEqualTo(NOON);
	}

	@Test
	void 전체_이력이_더_최근이면_겹친_날도_전체_이력을_쓴다() {
		MergedGrass merged = MergedGrass.of(Optional.of(snapshot(RECENT_FROM, TODAY.minusDays(1), 2, MORNING)),
				Optional.of(snapshot(HISTORY_FROM, TODAY, 3, NOON))).orElseThrow();

		assertThat(merged.day(RECENT_FROM).count()).isEqualTo(3);
		assertThat(merged.day(TODAY).count()).isEqualTo(3);
		assertThat(merged.fetchedAt()).isEqualTo(NOON);
	}

	@Test
	void 받은_시각이_같으면_2주_캐시를_쓴다() {
		MergedGrass merged = MergedGrass.of(Optional.of(snapshot(RECENT_FROM, TODAY, 2, NOON)),
				Optional.of(snapshot(HISTORY_FROM, TODAY, 3, NOON))).orElseThrow();

		assertThat(merged.day(TODAY).count()).isEqualTo(2);
	}

	@Test
	void 두_구간_사이가_비면_그_구간은_덮지_않는다() {
		MergedGrass merged = MergedGrass.of(Optional.of(snapshot(RECENT_FROM, TODAY, 2, NOON)),
				Optional.of(snapshot(HISTORY_FROM, LocalDate.of(2026, 11, 30), 3, MORNING))).orElseThrow();

		assertThat(merged.covers(HISTORY_FROM, LocalDate.of(2026, 11, 30))).isTrue();
		assertThat(merged.covers(RECENT_FROM, TODAY)).isTrue();
		assertThat(merged.covers(LocalDate.of(2026, 11, 30), RECENT_FROM)).isFalse();
		assertThat(merged.day(LocalDate.of(2026, 12, 3))).isNull();
	}

}
