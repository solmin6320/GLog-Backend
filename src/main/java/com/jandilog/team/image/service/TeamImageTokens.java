package com.jandilog.team.image.service;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.regex.Pattern;

// 읽기 주소의 무작위 값. 192비트를 주소에 쓸 수 있는 32자로 만든다. 로그에 남기지 않는다
public final class TeamImageTokens {

	private static final int BYTES = 24;
	private static final Pattern FORMAT = Pattern.compile("[A-Za-z0-9_-]{32}");
	private static final SecureRandom RANDOM = new SecureRandom();

	private TeamImageTokens() {
	}

	public static String next() {
		byte[] bytes = new byte[BYTES];
		RANDOM.nextBytes(bytes);
		return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
	}

	public static boolean isValid(String token) {
		return token != null && FORMAT.matcher(token).matches();
	}

}
