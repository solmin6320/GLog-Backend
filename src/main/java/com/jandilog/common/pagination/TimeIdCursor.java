package com.jandilog.common.pagination;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.validation.InputDateRange;

// 오래된 순 목록의 커서. 마지막 행의 (시각, id)를 담고, 첫 페이지는 모든 행보다 앞선 값이다
public record TimeIdCursor(LocalDateTime time, long id) {

	private static final TimeIdCursor FIRST = new TimeIdCursor(LocalDateTime.of(1970, 1, 1, 0, 0), 0);

	// 읽을 수 없는 값이면 입력 오류
	public static TimeIdCursor parse(String cursor) {
		String raw = CursorCodec.decode(cursor);
		if (raw == null) {
			return FIRST;
		}
		String[] parts = raw.split("\\|", -1);
		try {
			if (parts.length == 2) {
				return new TimeIdCursor(
						InputDateRange.check(LocalDateTime.parse(parts[0], DateTimeFormatter.ISO_LOCAL_DATE_TIME)),
						Long.parseLong(parts[1]));
			}
		} catch (NumberFormatException | DateTimeParseException e) {
			// 아래에서 같은 오류로 처리
		}
		throw new ApiException(ErrorCode.INVALID_INPUT);
	}

	public String encode() {
		return CursorCodec.encode(DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(time) + "|" + id);
	}

}
