package com.jandilog.common.validation;

import java.time.LocalDate;
import java.time.LocalDateTime;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;

// 날짜 입력(커서·weekStart)의 허용 범위 2000-01-01~2100-12-31 (2026-12-09 PM 결정, S1-02)
// 서비스 기간을 넉넉히 덮고, 극값이 DB까지 가서 INTERNAL_ERROR와 스택 로그를 내지 않게 한다
public final class InputDateRange {

	public static final LocalDate MIN = LocalDate.of(2000, 1, 1);
	public static final LocalDate MAX = LocalDate.of(2100, 12, 31);

	private InputDateRange() {
	}

	// 범위 밖이면 INVALID_INPUT
	public static LocalDate check(LocalDate date) {
		if (date.isBefore(MIN) || date.isAfter(MAX)) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		return date;
	}

	public static LocalDateTime check(LocalDateTime time) {
		check(time.toLocalDate());
		return time;
	}

}
