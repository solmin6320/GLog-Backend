package com.jandilog.judgment.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;

import org.junit.jupiter.api.Test;

// 잔디 조회 한도(62일) 경계 (Q-15·Q-16). 판정은 그 주 월요일부터 오늘까지를 한 번에 불러온다
class GrassLookupLimitTest {

	private static final LocalDate MONDAY = LocalDate.of(2026, 10, 5);

	@Test
	void 월요일부터_오늘까지_62일이면_한도_안이고_63일이면_한도_밖이다() {
		assertThat(GrassLookupLimit.isExpired(MONDAY, MONDAY.plusDays(61))).isFalse();
		assertThat(GrassLookupLimit.isExpired(MONDAY, MONDAY.plusDays(62))).isTrue();
		assertThat(GrassLookupLimit.isExpired(MONDAY, MONDAY)).isFalse();
	}

	@Test
	void 한도_안의_가장_이른_주는_가장_이른_날_이후의_첫_월요일이다() {
		// 오늘이 월요일이면 61일 전은 수요일이라 그 다음 월요일
		LocalDate today = MONDAY.plusWeeks(10);
		assertThat(GrassLookupLimit.earliestDay(today)).isEqualTo(MONDAY.plusWeeks(1).plusDays(2));
		assertThat(GrassLookupLimit.earliestWeekStart(today)).isEqualTo(MONDAY.plusWeeks(2));
		// 61일 전이 월요일이면 그 월요일
		LocalDate exact = MONDAY.plusDays(61);
		assertThat(GrassLookupLimit.earliestWeekStart(exact)).isEqualTo(MONDAY);
		assertThat(GrassLookupLimit.isExpired(GrassLookupLimit.earliestWeekStart(today), today)).isFalse();
		assertThat(GrassLookupLimit.isExpired(GrassLookupLimit.earliestWeekStart(today).minusWeeks(1), today)).isTrue();
	}

}
