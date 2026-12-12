package com.jandilog.chat.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.text.Normalizer;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.jandilog.chat.domain.ChatChannel;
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
	void 첨부가_있는_메시지는_빈_본문을_받지만_4000자와_제어_문자_규칙은_그대로다() {
		assertThat(ChatMessageService.normalizeContent(" ​ ", true)).isEmpty();
		assertThat(ChatMessageService.normalizeContent(null, true)).isEmpty();
		assertThat(ChatMessageService.normalizeContent(" 설명 ", true)).isEqualTo("설명");
		assertError(() -> ChatMessageService.normalizeContent("가".repeat(4001), true), ErrorCode.INVALID_INPUT);
		assertError(() -> ChatMessageService.normalizeContent("a\u0000b", true), ErrorCode.INVALID_INPUT);
		assertError(() -> ChatMessageService.normalizeContent(" ", false), ErrorCode.INVALID_INPUT);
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

	// ----- C-05 한글 채움 문자 -----

	@Test
	void 한글_채움_문자만_있는_메시지와_채널_이름은_빈_칸이다() {
		for (String filler : new String[] {"\u3164", "\u115F", "\u1160", "\uFFA0", "\u3164 \uFFA0"}) {
			assertError(() -> ChatMessageService.normalizeContent(filler), ErrorCode.INVALID_INPUT);
			assertError(() -> ChatChannelService.normalizeName(filler), ErrorCode.CHAT_CHANNEL_NAME_REQUIRED);
		}
		assertThat(ChatMessageService.normalizeContent("\u3164안녕\u3164")).isEqualTo("안녕");
	}

	// ----- C-07 제어 문자 -----

	@Test
	void 채널_이름에_제어_문자가_있으면_입력_오류다() {
		assertError(() -> ChatChannelService.normalizeName("ab\u0000c"), ErrorCode.INVALID_INPUT);
		assertError(() -> ChatChannelService.normalizeName("a\nb"), ErrorCode.INVALID_INPUT);
		assertError(() -> ChatChannelService.normalizeName("a\tb"), ErrorCode.INVALID_INPUT);
		assertError(() -> ChatChannelService.normalizeName("a\u001Bb"), ErrorCode.INVALID_INPUT);
		// DEL·C1 (S2-C17)
		assertError(() -> ChatChannelService.normalizeName("a\u007Fb"), ErrorCode.INVALID_INPUT);
		assertError(() -> ChatChannelService.normalizeName("a\u0085b"), ErrorCode.INVALID_INPUT);
		assertError(() -> ChatChannelService.normalizeName("a\u009Bb"), ErrorCode.INVALID_INPUT);
		assertThat(ChatChannelService.normalizeName("a\u00A0b")).isEqualTo("a\u00A0b");
	}

	@Test
	void 메시지는_줄바꿈과_탭만_허용하고_다른_제어_문자는_입력_오류다() {
		assertThat(ChatMessageService.normalizeContent("첫 줄\n둘째\t줄\r\n셋째")).isEqualTo("첫 줄\n둘째\t줄\r\n셋째");
		assertError(() -> ChatMessageService.normalizeContent("a\u0000b"), ErrorCode.INVALID_INPUT);
		assertError(() -> ChatMessageService.normalizeContent("a\u0007b"), ErrorCode.INVALID_INPUT);
		assertError(() -> ChatMessageService.normalizeContent("a\u001Fb"), ErrorCode.INVALID_INPUT);
		assertError(() -> ChatMessageService.normalizeContent("a\u007Fb"), ErrorCode.INVALID_INPUT);
		assertError(() -> ChatMessageService.normalizeContent("a\u0085b"), ErrorCode.INVALID_INPUT);
		assertError(() -> ChatMessageService.normalizeContent("a\u009Fb"), ErrorCode.INVALID_INPUT);
	}

	// ----- C-06 중복 검사 키 -----

	@Test
	void 겉보기_같은_채널_이름은_같은_중복_검사_키가_된다() {
		String general = ChatChannel.keyOf("General");
		assertThat(ChatChannel.keyOf("\uFF47\uFF45\uFF4E\uFF45\uFF52\uFF41\uFF4C")).isEqualTo(general);
		assertThat(ChatChannel.keyOf("gen\u200Beral")).isEqualTo(general);
		assertThat(ChatChannel.keyOf("gen\u00ADeral")).isEqualTo(general);

		String ilban = ChatChannel.keyOf("일반");
		assertThat(ilban).isEqualTo("일반");
		assertThat(ChatChannel.keyOf("일\u200B반")).isEqualTo(ilban);
		assertThat(ChatChannel.keyOf("일반\u3164")).isEqualTo(ilban);
		assertThat(ChatChannel.keyOf(Normalizer.normalize("일반", Normalizer.Form.NFD))).isEqualTo(ilban);
	}

	@Test
	void 서식_문자와_CGJ와_변형_선택자는_중복_검사_키에서_지운다() {
		String general = ChatChannel.keyOf("general");
		// LRM·RLM·ALM, LRI…PDI, RLO, U+2061, U+180E, 태그 문자, CGJ, 변형 선택자 (C-06, S2-C17)
		for (String variant : List.of("general\u200E", "\u200Fgeneral", "gen\u061Ceral", "\u2066general\u2069",
				"gen\u202Eeral", "gen\u2061eral", "gen\u180Eeral", "general\uDB40\uDC67", "gen\u034Feral",
				"general\uFE0F", "general\uFE00", "general\uDB40\uDD00")) {
			assertThat(ChatChannel.keyOf(variant)).as(variant).isEqualTo(general);
		}
		// 보이는 글자는 그대로 둔다
		assertThat(ChatChannel.keyOf("gener\u0430l")).isNotEqualTo(general);
		assertThat(ChatChannel.keyOf("caf\u00E9")).isEqualTo("caf\u00E9");
	}

	@Test
	void 표시_이름은_앞뒤_빈_칸만_지우고_그대로_둔다() {
		assertThat(ChatChannelService.normalizeName(" \uFF47en\u200Beral ")).isEqualTo("\uFF47en\u200Beral");
	}

	@Test
	void NFKC로_늘어나_중복_검사_키가_컬럼보다_길면_입력_오류다() {
		// U+FDFA는 NFKC로 18자가 된다
		assertError(() -> ChatChannelService.normalizeName("\uFDFA".repeat(5)), ErrorCode.INVALID_INPUT);
		assertThat(ChatChannelService.normalizeName("\uFDFA".repeat(4))).isEqualTo("\uFDFA".repeat(4));
	}

	private static void assertError(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, ErrorCode code) {
		assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class,
				e -> assertThat(e.getErrorCode()).isEqualTo(code));
	}

}
