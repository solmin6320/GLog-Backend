package com.jandilog.member.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Optional;
import java.util.regex.Pattern;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

// 로그인 후 토큰 교환용 일회용 코드: Redis authcode:{code}, TTL 60초 (DB명세서 2장)
// 값은 memberId, 로그인 시작 때 code_challenge를 받았으면 memberId:challenge
@Service
public class AuthCodeService {

	private static final String KEY_PREFIX = "authcode:";
	private static final Duration TTL = Duration.ofSeconds(60);
	private static final int CODE_BYTES = 32;
	// 32바이트를 패딩 없이 base64url로 인코딩하면 43자. S256 challenge도 같은 형식
	private static final Pattern CODE_FORMAT = Pattern.compile("^[A-Za-z0-9_-]{43}$");
	// RFC 7636 code_verifier: 43~128자, unreserved 문자
	private static final Pattern VERIFIER_FORMAT = Pattern.compile("^[A-Za-z0-9._~-]{43,128}$");

	// 교환한 코드의 회원과 시작 때 묶은 challenge(없으면 null)
	public record AuthCode(long memberId, String codeChallenge) {
	}

	private final StringRedisTemplate redis;
	private final SecureRandom random = new SecureRandom();

	public AuthCodeService(StringRedisTemplate redis) {
		this.redis = redis;
	}

	public static boolean isValidChallenge(String challenge) {
		return challenge != null && CODE_FORMAT.matcher(challenge).matches();
	}

	// base64url(SHA-256(verifier))가 challenge와 같은지 본다 (S256)
	public static boolean verifies(String codeChallenge, String codeVerifier) {
		if (!isValidChallenge(codeChallenge) || codeVerifier == null
				|| !VERIFIER_FORMAT.matcher(codeVerifier).matches()) {
			return false;
		}
		byte[] expected = codeChallenge.getBytes(StandardCharsets.US_ASCII);
		byte[] actual = Base64.getUrlEncoder().withoutPadding()
				.encode(sha256(codeVerifier.getBytes(StandardCharsets.US_ASCII)));
		return MessageDigest.isEqual(expected, actual);
	}

	private static byte[] sha256(byte[] value) {
		try {
			return MessageDigest.getInstance("SHA-256").digest(value);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	public String issue(long memberId) {
		return issue(memberId, null);
	}

	// codeChallenge가 형식에 맞지 않으면 묶지 않는다
	public String issue(long memberId, String codeChallenge) {
		byte[] bytes = new byte[CODE_BYTES];
		random.nextBytes(bytes);
		String code = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
		String value = isValidChallenge(codeChallenge) ? memberId + ":" + codeChallenge : Long.toString(memberId);
		redis.opsForValue().set(KEY_PREFIX + code, value, TTL);
		return code;
	}

	// 조회와 삭제를 한 번에 해서 같은 코드의 두 번째 교환은 항상 빈 값 (E-05, E-06)
	public Optional<AuthCode> consume(String code) {
		if (code == null || !CODE_FORMAT.matcher(code).matches()) {
			return Optional.empty();
		}
		String value = redis.opsForValue().getAndDelete(KEY_PREFIX + code);
		if (value == null) {
			return Optional.empty();
		}
		int separator = value.indexOf(':');
		String memberPart = separator < 0 ? value : value.substring(0, separator);
		String challenge = separator < 0 ? null : value.substring(separator + 1);
		if (challenge != null && !isValidChallenge(challenge)) {
			return Optional.empty();
		}
		try {
			return Optional.of(new AuthCode(Long.parseLong(memberPart), challenge));
		} catch (NumberFormatException e) {
			return Optional.empty();
		}
	}

}
