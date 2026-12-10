package com.jandilog.chat.github.service;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

// GitHub 웹훅 X-Hub-Signature-256(sha256=HMAC-SHA256 16진수) 검증 (DB명세서 1-20)
public final class GithubSignatureVerifier {

	private static final String PREFIX = "sha256=";
	private static final String ALGORITHM = "HmacSHA256";
	// GitHub가 보내는 형식 그대로: 소문자 접두사 + 소문자 16진수 64자, 앞뒤 공백 없음 (S2-C10)
	private static final Pattern HEADER = Pattern.compile("sha256=[0-9a-f]{64}");

	private GithubSignatureVerifier() {
	}

	// 헤더가 없거나 형식이 틀리거나 값이 다르면 false. 비교는 상수 시간
	public static boolean verify(String secret, byte[] body, String signatureHeader) {
		if (secret == null || secret.isEmpty() || body == null || signatureHeader == null
				|| !HEADER.matcher(signatureHeader).matches()) {
			return false;
		}
		byte[] expected = sign(secret, body).getBytes(StandardCharsets.US_ASCII);
		byte[] actual = signatureHeader.substring(PREFIX.length()).getBytes(StandardCharsets.US_ASCII);
		return MessageDigest.isEqual(expected, actual);
	}

	// 본문의 HMAC-SHA256 소문자 16진수
	public static String sign(String secret, byte[] body) {
		try {
			Mac mac = Mac.getInstance(ALGORITHM);
			mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), ALGORITHM));
			return HexFormat.of().formatHex(mac.doFinal(body));
		} catch (NoSuchAlgorithmException | InvalidKeyException e) {
			throw new IllegalStateException(e);
		}
	}

}
