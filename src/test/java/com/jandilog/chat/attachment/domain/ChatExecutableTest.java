package com.jandilog.chat.attachment.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.jandilog.chat.attachment.support.ChatFiles;

// 실행 파일 가리기: 확장자와 파일 앞부분
class ChatExecutableTest {

	@ParameterizedTest
	@ValueSource(strings = { "setup.exe", "SETUP.EXE", "사진.jpg.scr", "a.msi", "run.bat", "a.vbs", "app.apk", "a.jar",
			"a.dmg", "a.lnk", ".exe" })
	void 실행_파일_확장자를_거른다(String name) {
		assertThat(ChatExecutable.hasExecutableExtension(name)).isTrue();
	}

	@ParameterizedTest
	@ValueSource(strings = { "a.pdf", "a.zip", "Main.java", "index.js", "main.py", "deploy.sh", "a.exe.txt", "exe",
			"보고서.hwp", "logo.svg", "이름만" })
	void 문서와_압축과_소스_코드는_받는다(String name) {
		assertThat(ChatExecutable.hasExecutableExtension(name)).isFalse();
	}

	@Test
	void 이름을_바꾼_실행_파일을_앞부분으로_거른다() {
		byte[] windows = ChatFiles.windowsProgram(2000);
		assertThat(ChatExecutable.looksExecutable(windows, windows.length)).isTrue();
		for (int[] magic : new int[][] { { 0x7F, 'E', 'L', 'F' }, { 0xCF, 0xFA, 0xED, 0xFE }, { 0xCA, 0xFE, 0xBA, 0xBE },
				{ 'd', 'e', 'x', '\n' }, { 0x4C, 0, 0, 0, 1, 0x14, 2, 0 } }) {
			byte[] head = new byte[64];
			for (int i = 0; i < magic.length; i++) {
				head[i] = (byte) magic[i];
			}
			assertThat(ChatExecutable.looksExecutable(head, 5000)).isTrue();
		}
	}

	@Test
	void PE_표시가_읽은_앞부분_밖에_있어도_거른다() {
		byte[] head = Arrays.copyOf(new byte[] { 'M', 'Z' }, ChatExecutable.HEAD_LENGTH);
		head[0x3D] = 0x20;
		assertThat(ChatExecutable.looksExecutable(head, 100_000)).isTrue();
		// 파일보다 뒤를 가리키면 실행 파일이 아니다
		assertThat(ChatExecutable.looksExecutable(head, 5000)).isFalse();
	}

	@Test
	void MZ로_시작하는_글과_문서와_빈_앞부분은_받는다() {
		byte[] text = ("MZ세대 설문 결과\n" + "가나다 abc\n".repeat(300)).getBytes(StandardCharsets.UTF_8);
		assertThat(ChatExecutable.looksExecutable(text, text.length)).isFalse();
		assertThat(ChatExecutable.looksExecutable("MZ".getBytes(StandardCharsets.UTF_8), 2)).isFalse();
		assertThat(ChatExecutable.looksExecutable(new byte[0], 0)).isFalse();
		// 옛 한글·워드·엑셀 문서(OLE)와 ZIP
		assertThat(ChatExecutable.looksExecutable(
				new byte[] { (byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0, (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1 },
				5000)).isFalse();
		assertThat(ChatExecutable.looksExecutable(new byte[] { 'P', 'K', 3, 4 }, 5000)).isFalse();
	}

}
