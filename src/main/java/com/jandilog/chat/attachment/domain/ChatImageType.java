package com.jandilog.chat.attachment.domain;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Optional;

// 받는 이미지 형식(png·jpg·gif·webp, 기능명세서 12장)과 파일 앞부분 매직 바이트
public enum ChatImageType {

	PNG("image/png", "png"),
	JPEG("image/jpeg", "jpg"),
	GIF("image/gif", "gif"),
	WEBP("image/webp", "webp");

	// 매직 바이트 확인에 읽는 앞부분 길이
	public static final int HEAD_LENGTH = 16;

	private static final byte[] PNG_MAGIC = { (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A };
	private static final byte[] JPEG_MAGIC = { (byte) 0xFF, (byte) 0xD8, (byte) 0xFF };
	private static final byte[] GIF87A = "GIF87a".getBytes(StandardCharsets.US_ASCII);
	private static final byte[] GIF89A = "GIF89a".getBytes(StandardCharsets.US_ASCII);
	private static final byte[] RIFF = "RIFF".getBytes(StandardCharsets.US_ASCII);
	private static final byte[] WEBP_TAG = "WEBP".getBytes(StandardCharsets.US_ASCII);

	private final String contentType;
	private final String extension;

	ChatImageType(String contentType, String extension) {
		this.contentType = contentType;
		this.extension = extension;
	}

	public String contentType() {
		return contentType;
	}

	// 이름을 받지 않은 이미지의 이름
	public String defaultName() {
		return "image." + extension;
	}

	// 보기 주소의 Content-Disposition. 업로드한 파일 이름 대신 고정 이름을 쓴다
	public String inlineDisposition() {
		return "inline; filename=\"" + defaultName() + "\"";
	}

	// 정확히 이 네 값만 받는다(대소문자·매개변수 없이)
	public static Optional<ChatImageType> of(String contentType) {
		for (ChatImageType type : values()) {
			if (type.contentType.equals(contentType)) {
				return Optional.of(type);
			}
		}
		return Optional.empty();
	}

	// 파일 앞부분이 이 형식의 시작인지
	public boolean matches(byte[] head) {
		if (head == null) {
			return false;
		}
		return switch (this) {
			case PNG -> startsWith(head, 0, PNG_MAGIC);
			case JPEG -> startsWith(head, 0, JPEG_MAGIC);
			case GIF -> startsWith(head, 0, GIF87A) || startsWith(head, 0, GIF89A);
			case WEBP -> startsWith(head, 0, RIFF) && startsWith(head, 8, WEBP_TAG);
		};
	}

	private static boolean startsWith(byte[] data, int offset, byte[] prefix) {
		return data.length >= offset + prefix.length
				&& Arrays.equals(data, offset, offset + prefix.length, prefix, 0, prefix.length);
	}

}
