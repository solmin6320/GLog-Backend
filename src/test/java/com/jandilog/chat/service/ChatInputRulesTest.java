package com.jandilog.chat.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;

// 채널 이름·메시지 입력 규칙과 알림 미리보기 (기능명세서 12장, 화면설계서 5-2-8)
class ChatInputRulesTest {

	@Test
	void 메시지는_앞뒤_빈_칸_글자를_지우고_4000자까지_받는다() {
		assertThat(ChatMessageService.normalizeContent("​ 내용  ")).isEqualTo("내용");
		assertThat(ChatMessageService.normalizeContent("😀".repeat(4000))).hasSize(8000);
		assertError(() -> ChatMessageService.normalizeContent("가".repeat(4001)), ErrorCode.INVALID_INPUT);
		assertError(() -> ChatMessageService.normalizeContent("­⁠"), ErrorCode.INVALID_INPUT);
	}

	@Test
	void 채널_이름은_빈_칸이면_전용_오류_20자를_넘으면_입력_오류다() {
		assertThat(ChatChannelService.normalizeName(" 잡담 ")).isEqualTo("잡담");
		assertError(() -> ChatChannelService.normalizeName("﻿"), ErrorCode.CHAT_CHANNEL_NAME_REQUIRED);
		assertError(() -> ChatChannelService.normalizeName("a".repeat(21)), ErrorCode.INVALID_INPUT);
	}

	@Test
	void 미리보기는_앞_100자를_코드포인트로_자른다() {
		assertThat(ChatMessageService.preview("짧음")).isEqualTo("짧음");
		assertThat(ChatMessageService.preview("😀".repeat(150))).isEqualTo("😀".repeat(100));
	}

	@Test
	void 메시지_id_형식이_틀리면_없는_메시지로_본다() {
		assertError(() -> ChatMessageService.parseId("xyz"), ErrorCode.NOT_FOUND);
		assertError(() -> ChatMessageService.parseId(null), ErrorCode.NOT_FOUND);
		assertThat(ChatMessageService.parseId("0123456789abcdef01234567").toHexString())
				.isEqualTo("0123456789abcdef01234567");
	}

	private static void assertError(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, ErrorCode code) {
		assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class,
				e -> assertThat(e.getErrorCode()).isEqualTo(code));
	}

}
