package com.jandilog.member.service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.pagination.CursorCodec;
import com.jandilog.common.validation.InputDateRange;

// 관리자 회원 명단 커서 (Q-06). 마지막 행의 (가입 시각, id)를 Base64url로 감싼 불투명 문자열
record MemberListCursor(LocalDateTime createdAt, long id) {

	// 비었으면 첫 페이지라 null, 읽을 수 없는 값이면 입력 오류
	static MemberListCursor parse(String cursor) {
		String raw = CursorCodec.decode(cursor);
		if (raw == null) {
			return null;
		}
		String[] parts = raw.split("\\|", -1);
		try {
			if (parts.length == 2) {
				long id = Long.parseLong(parts[1]);
				if (id > 0) {
					return new MemberListCursor(
							InputDateRange.check(LocalDateTime.parse(parts[0], DateTimeFormatter.ISO_LOCAL_DATE_TIME)), id);
				}
			}
		} catch (NumberFormatException | DateTimeParseException e) {
			// 아래에서 같은 오류로 처리
		}
		throw new ApiException(ErrorCode.INVALID_INPUT);
	}

	String encode() {
		return CursorCodec.encode(DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(createdAt) + "|" + id);
	}

}
