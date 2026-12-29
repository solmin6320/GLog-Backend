package com.jandilog.chat.attachment.domain;

import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

// 첨부의 원래 파일 이름. 저장할 이름으로 고치고, 내려받기 응답의 Content-Disposition을 만든다
public final class ChatFileName {

	public static final int MAX_LENGTH = 100;

	private static final String DEFAULT_NAME = "파일";
	// 이보다 긴 확장자는 확장자로 보지 않고 자른다
	private static final int MAX_EXTENSION_LENGTH = 20;

	// 글자 방향 바꾸기 같은 보이지 않는 문자. 확장자를 속이는 데 쓰인다
	private static final Pattern INVISIBLE = Pattern.compile("\\p{Cf}");
	private static final Pattern CONTROL = Pattern.compile("[\\p{Cc}\\p{Zl}\\p{Zp}]");
	private static final Pattern FORBIDDEN = Pattern.compile("[\\\\/:*?\"<>|\\p{Cs}]");
	// Windows는 끝의 점과 공백을 떼고 연다
	private static final Pattern EDGES = Pattern.compile("^\\s+|[\\s.]+$", Pattern.UNICODE_CHARACTER_CLASS);
	private static final Pattern NOT_PLAIN = Pattern.compile("[^A-Za-z0-9 ._()-]");

	private ChatFileName() {
	}

	// 쓸 수 없는 문자를 바꾸고 100자로 줄인다. 확장자는 남긴다
	public static String clean(String raw) {
		String name = Normalizer.normalize(raw, Normalizer.Form.NFC);
		name = INVISIBLE.matcher(name).replaceAll("");
		name = CONTROL.matcher(name).replaceAll(" ");
		name = FORBIDDEN.matcher(name).replaceAll("_");
		name = trim(shorten(trim(name)));
		return name.isEmpty() ? DEFAULT_NAME : name;
	}

	// 마지막 점 뒤, 소문자. 없으면 빈 문자열
	public static String extension(String name) {
		int dot = name.lastIndexOf('.');
		return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
	}

	// 브라우저에서 열지 않고 내려받게 한다. 한글 이름은 filename*에 넣는다
	public static String attachmentDisposition(String name) {
		return "attachment; filename=\"" + NOT_PLAIN.matcher(name).replaceAll("_") + "\"; filename*=UTF-8''"
				+ percentEncoded(name);
	}

	private static String trim(String name) {
		return EDGES.matcher(name).replaceAll("");
	}

	private static String shorten(String name) {
		int length = name.codePointCount(0, name.length());
		if (length <= MAX_LENGTH) {
			return name;
		}
		int dot = name.lastIndexOf('.');
		String tail = dot < 0 ? "" : name.substring(dot);
		int tailLength = tail.codePointCount(0, tail.length());
		if (tailLength > MAX_EXTENSION_LENGTH + 1) {
			tail = "";
			tailLength = 0;
		}
		return name.substring(0, name.offsetByCodePoints(0, MAX_LENGTH - tailLength)) + tail;
	}

	private static String percentEncoded(String name) {
		StringBuilder encoded = new StringBuilder();
		for (byte b : name.getBytes(StandardCharsets.UTF_8)) {
			int c = b & 0xFF;
			if (c >= '0' && c <= '9' || c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c == '-' || c == '.' || c == '_') {
				encoded.append((char) c);
			} else {
				encoded.append(String.format("%%%02X", c));
			}
		}
		return encoded.toString();
	}

}
