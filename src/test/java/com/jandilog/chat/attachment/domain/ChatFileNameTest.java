package com.jandilog.chat.attachment.domain;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

// 첨부 파일 이름 고치기·100자 줄이기·내려받기 머리말
class ChatFileNameTest {

	@ParameterizedTest
	@CsvSource({
			"보고서 최종.pdf, 보고서 최종.pdf",
			"a/b\\c:d*e?f<g>h|i.txt, a_b_c_d_e_f_g_h_i.txt",
			"../../etc/passwd, .._.._etc_passwd",
			".gitignore, .gitignore",
			"setup.exe. ., setup.exe",
			"..., 파일" })
	void 쓸_수_없는_문자를_바꾸고_끝의_점과_공백을_뗀다(String raw, String expected) {
		assertThat(ChatFileName.clean(raw)).isEqualTo(expected);
	}

	@Test
	void 줄바꿈과_따옴표와_방향_바꾸기_문자와_깨진_글자를_없앤다() {
		assertThat(ChatFileName.clean("a\r\nb\"c.txt")).isEqualTo("a  b_c.txt");
		// 화면에 'reportexe.pdf'로 보이게 뒤집은 이름
		assertThat(ChatFileName.clean("report\u202Efdp.exe")).isEqualTo("reportfdp.exe");
		assertThat(ChatFileName.clean("a\uD83D.txt")).isEqualTo("a_.txt");
		assertThat(ChatFileName.clean("\u200B")).isEqualTo("파일");
	}

	@Test
	void 맥에서_풀어_쓴_한글_이름을_합친다() {
		assertThat(ChatFileName.clean("\u1112\u1161\u11AB\u1100\u1173\u11AF.txt")).isEqualTo("한글.txt");
	}

	@Test
	void 백_자를_넘으면_확장자를_남기고_줄인다() {
		String name = ChatFileName.clean("가".repeat(150) + ".pptx");
		assertThat(name).isEqualTo("가".repeat(95) + ".pptx");
		// 이모지를 반으로 자르지 않는다
		String emoji = ChatFileName.clean("😀".repeat(150) + ".zip");
		assertThat(emoji.codePointCount(0, emoji.length())).isEqualTo(100);
		assertThat(emoji).endsWith("😀.zip");
		assertThat(ChatFileName.clean("나".repeat(100))).hasSize(100);
	}

	@Test
	void 너무_긴_확장자는_자르고_잘린_이름으로_확장자를_다시_본다() {
		String name = ChatFileName.clean("a".repeat(96) + ".exe" + "z".repeat(30));
		assertThat(name).isEqualTo("a".repeat(96) + ".exe");
		assertThat(ChatExecutable.hasExecutableExtension(name)).isTrue();
	}

	@Test
	void 내려받기_머리말은_한글_이름을_UTF_8로_싣고_따옴표를_벗어나지_못한다() {
		assertThat(ChatFileName.attachmentDisposition("한 글.pdf"))
				.isEqualTo("attachment; filename=\"_ _.pdf\"; filename*=UTF-8''%ED%95%9C%20%EA%B8%80.pdf");
		assertThat(ChatFileName.attachmentDisposition("a'b;c%d.txt"))
				.isEqualTo("attachment; filename=\"a_b_c_d.txt\"; filename*=UTF-8''a%27b%3Bc%25d.txt");
	}

}
