package com.jandilog.chat.attachment.support;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

// 이미지가 아닌 가짜 파일 바이트
public final class ChatFiles {

	private ChatFiles() {
	}

	public static byte[] pdf(int size) {
		return Arrays.copyOf("%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII), size);
	}

	// PE 표시가 0x80에 있는 Windows 프로그램
	public static byte[] windowsProgram(int size) {
		byte[] bytes = Arrays.copyOf(new byte[] { 'M', 'Z' }, size);
		bytes[0x3C] = (byte) 0x80;
		bytes[0x80] = 'P';
		bytes[0x81] = 'E';
		return bytes;
	}

}
