package com.jandilog.judgment.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;

import org.junit.jupiter.api.Test;

// 월요일 00:00~정기 판정 시각 + 40분 잔디 갱신 금지 구간 (2026-12-12 PM 결정, 보안 검토 L2). 판정 시각은 weekly-cron에서 읽는다
class GrassMondayFreezeTest {

	private static final ZoneId KST = ZoneId.of("Asia/Seoul");

	private static GrassMondayFreeze at(LocalDateTime kst, String cron) {
		return new GrassMondayFreeze(Clock.fixed(kst.atZone(KST).toInstant(), KST), cron);
	}

	@Test
	void 기본_cron이면_월요일_00시부터_07시40분_전까지다() {
		// 2026-10-12 월요일
		assertThat(at(LocalDateTime.of(2026, 10, 12, 0, 0), "0 0 7 * * MON").remaining())
				.contains(Duration.ofHours(7).plusMinutes(40));
		assertThat(at(LocalDateTime.of(2026, 10, 12, 7, 0), "0 0 7 * * MON").remaining())
				.contains(Duration.ofMinutes(40));
		assertThat(at(LocalDateTime.of(2026, 10, 12, 7, 39, 59), "0 0 7 * * MON").remaining())
				.contains(Duration.ofSeconds(1));
		assertThat(at(LocalDateTime.of(2026, 10, 12, 7, 40), "0 0 7 * * MON").active()).isFalse();
		assertThat(at(LocalDateTime.of(2026, 10, 11, 23, 59), "0 0 7 * * MON").active()).isFalse();
		assertThat(at(LocalDateTime.of(2026, 10, 13, 3, 0), "0 0 7 * * MON").active()).isFalse();
	}

	@Test
	void 끝_시각은_판정_cron의_월요일_첫_실행_시각_40분_뒤다() {
		assertThat(GrassMondayFreeze.judgmentTimeOf("0 30 8 * * MON")).isEqualTo(LocalTime.of(8, 30));
		assertThat(GrassMondayFreeze.endOf("0 30 8 * * MON")).isEqualTo(LocalTime.of(9, 10));
		assertThat(GrassMondayFreeze.endOf("0 0 7 * * MON")).isEqualTo(LocalTime.of(7, 40));
	}

	@Test
	void cron을_읽지_못하거나_월요일에_실행이_없으면_07시40분이다() {
		assertThat(GrassMondayFreeze.endOf("-")).isEqualTo(LocalTime.of(7, 40));
		assertThat(GrassMondayFreeze.endOf(null)).isEqualTo(LocalTime.of(7, 40));
		assertThat(GrassMondayFreeze.endOf("0 0 7 * * TUE")).isEqualTo(LocalTime.of(7, 40));
	}

	@Test
	void 판정_시각_40분_뒤가_자정을_넘기면_월요일_끝까지다() {
		assertThat(GrassMondayFreeze.endOf("0 30 23 * * MON")).isEqualTo(LocalTime.MAX);
		assertThat(at(LocalDateTime.of(2026, 10, 12, 23, 59, 59), "0 30 23 * * MON").active()).isTrue();
		assertThat(at(LocalDateTime.of(2026, 10, 13, 0, 0), "0 30 23 * * MON").active()).isFalse();
	}

}
