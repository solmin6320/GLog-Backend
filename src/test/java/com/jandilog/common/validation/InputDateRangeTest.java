package com.jandilog.common.validation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.time.LocalDateTime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;

// 날짜 입력 허용 범위 2000-01-01~2100-12-31 (S1-02, 2026-12-09 PM 결정)
class InputDateRangeTest {

	private static void assertInvalid(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
		assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class,
				e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.INVALID_INPUT));
	}

	@Test
	void 경계_날짜와_시각은_통과한다() {
		assertThat(InputDateRange.check(LocalDate.of(2000, 1, 1))).isEqualTo(LocalDate.of(2000, 1, 1));
		assertThat(InputDateRange.check(LocalDate.of(2100, 12, 31))).isEqualTo(LocalDate.of(2100, 12, 31));
		assertThat(InputDateRange.check(LocalDateTime.of(2100, 12, 31, 23, 59, 59)))
				.isEqualTo(LocalDateTime.of(2100, 12, 31, 23, 59, 59));
	}

	@Test
	void 범위_밖_날짜와_시각은_잘못된_입력이다() {
		assertInvalid(() -> InputDateRange.check(LocalDate.of(1999, 12, 31)));
		assertInvalid(() -> InputDateRange.check(LocalDate.of(2101, 1, 1)));
		assertInvalid(() -> InputDateRange.check(LocalDate.MIN));
		assertInvalid(() -> InputDateRange.check(LocalDateTime.MAX));
		assertInvalid(() -> InputDateRange.check(LocalDateTime.of(1999, 12, 31, 23, 59)));
	}

	// 월요일이라 형식 검사를 통과하던 극값 (sec1/12-dates.mjs)
	@ParameterizedTest
	@ValueSource(strings = { "+6000000-01-03", "+999999999-01-04", "1999-12-27", "2101-01-03" })
	void 월요일이어도_범위_밖_weekStart는_잘못된_입력이다(String weekStart) {
		assertInvalid(() -> InputRules.weekStart(weekStart));
	}

	@Test
	void 범위_안_월요일_weekStart는_그대로다() {
		assertThat(InputRules.weekStart("2026-12-07")).isEqualTo(LocalDate.of(2026, 12, 7));
		assertThat(InputRules.weekStart("2000-01-03")).isEqualTo(LocalDate.of(2000, 1, 3));
	}

}
