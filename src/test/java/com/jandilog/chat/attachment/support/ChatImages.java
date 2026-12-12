package com.jandilog.chat.attachment.support;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

// 형식별 앞부분만 맞춘 가짜 이미지 바이트
public final class ChatImages {

	private ChatImages() {
	}

	public static byte[] png(int size) {
		return fill(new byte[] { (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A }, size);
	}

	public static byte[] jpeg(int size) {
		return fill(new byte[] { (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0 }, size);
	}

	public static byte[] gif(int size) {
		return fill("GIF89a".getBytes(StandardCharsets.US_ASCII), size);
	}

	public static byte[] webp(int size) {
		byte[] head = "RIFF\0\0\0\0WEBPVP8 ".getBytes(StandardCharsets.US_ASCII);
		return fill(head, size);
	}

	// 이미지가 아닌 내용(HTML)
	public static byte[] html(int size) {
		return fill("<html><script>".getBytes(StandardCharsets.US_ASCII), size);
	}

	private static byte[] fill(byte[] head, int size) {
		byte[] bytes = Arrays.copyOf(head, Math.max(size, 0));
		for (int i = head.length; i < bytes.length; i++) {
			bytes[i] = (byte) (i % 251);
		}
		return bytes;
	}

}
