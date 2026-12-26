package com.jandilog.common.validation;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.Locale;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.judgment.domain.JudgmentWeek;

// 면제·정정·관리자 입력의 공통 검증. 규칙을 어기면 ApiException
public final class InputRules {

	static final int KEYWORD_MAX_LENGTH = 50;

	private InputRules() {
	}

	// GraphQL ID 문자열을 양수 id로. 숫자가 아니면 없는 대상과 같게 본다 (E-53)
	public static long id(String raw) {
		try {
			long id = Long.parseLong(raw == null ? "" : raw.strip());
			if (id > 0) {
				return id;
			}
		} catch (NumberFormatException e) {
			// 아래에서 같은 오류로 처리
		}
		throw new ApiException(ErrorCode.NOT_FOUND);
	}

	// 주차는 월요일 yyyy-MM-dd (기능명세서 1-0, 주 단위로만 등록). 날짜 허용 범위 밖이면 잘못된 입력
	public static LocalDate weekStart(String raw) {
		try {
			LocalDate date = LocalDate.parse(raw == null ? "" : raw.strip());
			if (JudgmentWeek.isMonday(date)) {
				return InputDateRange.check(date);
			}
		} catch (DateTimeException e) {
			// 아래에서 같은 오류로 처리
		}
		throw new ApiException(ErrorCode.INVALID_INPUT);
	}

	// 관리자 검색어(50자 이하). 앞뒤 빈 칸 글자를 빼고 비었으면 null, 길면 잘못된 입력
	public static String keyword(String raw) {
		String keyword = trimBlank(raw);
		if (keyword.isEmpty()) {
			return null;
		}
		if (keyword.codePointCount(0, keyword.length()) > KEYWORD_MAX_LENGTH) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		return keyword;
	}

	// keyword(null이면 전체)를 부분 일치 LIKE 패턴으로. 소문자로 맞추고 와일드카드는 글자 그대로 찾는다 (이스케이프 '!')
	public static String likePattern(String keyword) {
		if (keyword == null) {
			return "%";
		}
		return "%" + likeEscape(keyword) + "%";
	}

	// 소문자로 맞추고 LIKE 와일드카드(%, _)와 이스케이프 문자 '!'를 글자 그대로 찾게 바꾼다. 역슬래시는 ESCAPE '!'에서 보통 글자다
	public static String likeEscape(String value) {
		return value.toLowerCase(Locale.ROOT)
				.replace("!", "!!")
				.replace("%", "!%")
				.replace("_", "!_");
	}

	// 빈 칸으로 보는 글자인가: 공백류(유니코드 공백 포함), 제로폭 문자(U+200B~U+200D, U+2060, U+FEFF), 소프트 하이픈 (S1-01),
	// 한글 채움 문자(U+3164, U+115F, U+1160, U+FFA0, C-05)
	public static boolean isBlankChar(int codePoint) {
		return Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint) || isInvisibleChar(codePoint);
	}

	// 제로폭 문자, 소프트 하이픈, 한글 채움 문자
	public static boolean isInvisibleChar(int codePoint) {
		return (codePoint >= 0x200B && codePoint <= 0x200D) || codePoint == 0x2060 || codePoint == 0xFEFF
				|| codePoint == 0x00AD || isHangulFiller(codePoint);
	}

	// 한글 채움, 초성 채움, 중성 채움, 반각 한글 채움
	private static boolean isHangulFiller(int codePoint) {
		return codePoint == 0x3164 || codePoint == 0x115F || codePoint == 0x1160 || codePoint == 0xFFA0;
	}

	// 제어 문자(U+0000~U+001F, DEL·C1 U+007F~U+009F)가 있는가. allowLineBreakAndTab이면 줄바꿈(LF·CR)과 탭은 뺀다 (C-07, S2-C17)
	public static boolean hasControlChar(String value, boolean allowLineBreakAndTab) {
		return value.chars().anyMatch(c -> (c < 0x20 || (c >= 0x7F && c <= 0x9F))
				&& !(allowLineBreakAndTab && (c == '\n' || c == '\r' || c == '\t')));
	}

	// DB에 저장하거나 찾을 수 없는 글자가 있는가: NUL(PostgreSQL이 거부), 짝이 없는 서로게이트(MongoDB가 거부)
	public static boolean hasUnstorableChar(String value) {
		return value.codePoints().anyMatch(c -> c == 0 || (c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE));
	}

	// null이거나 빈 칸 글자만 있는가
	public static boolean isBlank(String value) {
		return value == null || value.codePoints().allMatch(InputRules::isBlankChar);
	}

	// 앞뒤의 빈 칸 글자를 지운다. null은 빈 문자열
	public static String trimBlank(String value) {
		if (value == null) {
			return "";
		}
		int start = 0;
		int end = value.length();
		while (start < end && isBlankChar(value.codePointAt(start))) {
			start += Character.charCount(value.codePointAt(start));
		}
		while (end > start && isBlankChar(value.codePointBefore(end))) {
			end -= Character.charCount(value.codePointBefore(end));
		}
		return value.substring(start, end);
	}

	// 앞뒤 빈 칸 글자를 뺀 사유. 비었으면 requiredError, maxLength(글자 수)를 넘으면 잘못된 입력
	public static String reason(String raw, int maxLength, ErrorCode requiredError) {
		String reason = trimBlank(raw);
		if (reason.isEmpty()) {
			throw new ApiException(requiredError);
		}
		if (reason.codePointCount(0, reason.length()) > maxLength) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		return reason;
	}

}
