package com.jandilog.common.validation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;

// 사유 입력(면제 요청·거절·정정·면제 기간 공통) 빈 칸 규칙 (화면설계서 5-2-8)
class InputRulesReasonTest {

	private static void assertCode(Runnable action, ErrorCode expected) {
		assertThatThrownBy(action::run).isInstanceOfSatisfying(ApiException.class,
				e -> assertThat(e.getErrorCode()).isEqualTo(expected));
	}

	@ParameterizedTest
	@NullAndEmptySource
	@ValueSource(strings = {" ", "\t\n", " ", "​", "­", "　", "﻿⁠",
			" ​ ­ "})
	void 사유가_비었거나_빈_칸_글자뿐이면_넘겨받은_필수_오류다(String raw) {
		assertCode(() -> InputRules.reason(raw, 200, ErrorCode.REASON_REQUIRED), ErrorCode.REASON_REQUIRED);
		assertCode(() -> InputRules.reason(raw, 200, ErrorCode.REJECT_REASON_REQUIRED), ErrorCode.REJECT_REASON_REQUIRED);
	}

	@Test
	void 사유는_앞뒤_빈_칸_글자를_지우고_가운데는_그대로_둔다() {
		assertThat(InputRules.reason("​병가 입니다­ ", 200, ErrorCode.REASON_REQUIRED))
				.isEqualTo("병가 입니다");
	}

	@Test
	void 사유_길이는_앞뒤_빈_칸_글자를_뺀_글자_수로_센다() {
		String ten = "가".repeat(10);

		assertThat(InputRules.reason(" " + ten + "​", 10, ErrorCode.REASON_REQUIRED)).isEqualTo(ten);
		assertCode(() -> InputRules.reason(ten + "나", 10, ErrorCode.REASON_REQUIRED), ErrorCode.INVALID_INPUT);
	}

}
