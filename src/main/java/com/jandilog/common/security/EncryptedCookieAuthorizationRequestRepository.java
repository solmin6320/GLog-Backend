package com.jandilog.common.security;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.http.ResponseCookie;
import org.springframework.security.oauth2.client.web.AuthorizationRequestRepository;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames;

import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

// OAuth 인증 요청을 서버 세션 대신 AES-GCM으로 암호화·서명한 쿠키에 담는다 (S2-02: 비로그인 시작 요청마다 세션이 쌓이던 문제)
// 쿠키는 콜백 경로에만 보내고 SameSite=Lax, Domain 없음(백엔드 호스트 전용). GitHub 콜백은 최상위 GET 이동이라 Lax에서도 실린다
public class EncryptedCookieAuthorizationRequestRepository
		implements AuthorizationRequestRepository<OAuth2AuthorizationRequest> {

	public static final String COOKIE_NAME = "jandilog_oauth2_request";
	static final String COOKIE_PATH = "/login/oauth2/code/";
	// GitHub 로그인·2단계 인증을 마칠 시간. 세션과 달리 서버 메모리를 쓰지 않는다
	static final Duration MAX_AGE = Duration.ofMinutes(5);
	// 정상 값은 1KB 안팎. 그보다 훨씬 큰 값은 복호화하지 않는다
	private static final int MAX_COOKIE_LENGTH = 4096;
	private static final String KEY_LABEL = "jandilog-oauth2-authorization-request-cookie-v1";
	private static final int IV_LENGTH = 12;
	private static final int TAG_BITS = 128;

	private static final ObjectMapper JSON = new ObjectMapper();
	private static final SecureRandom RANDOM = new SecureRandom();

	private final SecretKeySpec key;
	private final boolean secure;
	private final Clock clock;

	// 키는 JWT 서명 키에서 용도 라벨로 HMAC-SHA256 파생한다. 새 환경변수 없이 재시작 뒤에도 진행 중 로그인이 이어진다
	public EncryptedCookieAuthorizationRequestRepository(String secret, boolean secure, Clock clock) {
		this.key = new SecretKeySpec(deriveKey(secret), "AES");
		this.secure = secure;
		this.clock = clock;
	}

	@Override
	public OAuth2AuthorizationRequest loadAuthorizationRequest(HttpServletRequest request) {
		String state = request.getParameter(OAuth2ParameterNames.STATE);
		if (state == null) {
			return null;
		}
		OAuth2AuthorizationRequest stored = read(request);
		return stored != null && state.equals(stored.getState()) ? stored : null;
	}

	@Override
	public void saveAuthorizationRequest(OAuth2AuthorizationRequest authorizationRequest, HttpServletRequest request,
			HttpServletResponse response) {
		if (authorizationRequest == null) {
			expire(response);
			return;
		}
		String value = encrypt(toJson(authorizationRequest));
		response.addHeader("Set-Cookie", cookie(value, MAX_AGE).toString());
	}

	@Override
	public OAuth2AuthorizationRequest removeAuthorizationRequest(HttpServletRequest request,
			HttpServletResponse response) {
		OAuth2AuthorizationRequest loaded = loadAuthorizationRequest(request);
		if (loaded != null) {
			expire(response);
		}
		return loaded;
	}

	private void expire(HttpServletResponse response) {
		response.addHeader("Set-Cookie", cookie("", Duration.ZERO).toString());
	}

	private ResponseCookie cookie(String value, Duration maxAge) {
		return ResponseCookie.from(COOKIE_NAME, value)
				.path(COOKIE_PATH)
				.maxAge(maxAge)
				.httpOnly(true)
				.secure(secure)
				.sameSite("Lax")
				.build();
	}

	// 위조·변조·만료·형식 오류는 모두 "저장된 요청 없음"으로 본다
	private OAuth2AuthorizationRequest read(HttpServletRequest request) {
		Cookie[] cookies = request.getCookies();
		if (cookies == null) {
			return null;
		}
		for (Cookie cookie : cookies) {
			if (COOKIE_NAME.equals(cookie.getName())) {
				String value = cookie.getValue();
				if (value == null || value.isEmpty() || value.length() > MAX_COOKIE_LENGTH) {
					return null;
				}
				try {
					return fromJson(decrypt(value));
				} catch (GeneralSecurityException | RuntimeException | IOException e) {
					return null;
				}
			}
		}
		return null;
	}

	private String toJson(OAuth2AuthorizationRequest request) {
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("exp", clock.instant().plus(MAX_AGE).getEpochSecond());
		body.put("authorizationUri", request.getAuthorizationUri());
		body.put("clientId", request.getClientId());
		body.put("redirectUri", request.getRedirectUri());
		body.put("scopes", List.copyOf(request.getScopes()));
		body.put("state", request.getState());
		body.put("additionalParameters", stringValues(request.getAdditionalParameters()));
		body.put("attributes", stringValues(request.getAttributes()));
		body.put("authorizationRequestUri", request.getAuthorizationRequestUri());
		try {
			return JSON.writeValueAsString(body);
		} catch (IOException e) {
			throw new IllegalStateException("OAuth 인증 요청을 쿠키로 만들지 못했어요", e);
		}
	}

	// GitHub 인증 요청의 추가 파라미터·속성은 모두 문자열이다(registration_id, client, code_challenge 등)
	private static Map<String, String> stringValues(Map<String, Object> source) {
		Map<String, String> values = new LinkedHashMap<>();
		source.forEach((name, value) -> {
			if (value != null) {
				values.put(name, value.toString());
			}
		});
		return values;
	}

	@SuppressWarnings("unchecked")
	private OAuth2AuthorizationRequest fromJson(String json) throws IOException {
		Map<String, Object> body = JSON.readValue(json, Map.class);
		if (!(body.get("exp") instanceof Number exp) || clock.instant().getEpochSecond() > exp.longValue()) {
			return null;
		}
		Map<String, Object> additionalParameters = (Map<String, Object>) body.get("additionalParameters");
		Map<String, Object> attributes = (Map<String, Object>) body.get("attributes");
		return OAuth2AuthorizationRequest.authorizationCode()
				.authorizationUri((String) body.get("authorizationUri"))
				.clientId((String) body.get("clientId"))
				.redirectUri((String) body.get("redirectUri"))
				.scopes(new LinkedHashSet<>((List<String>) body.get("scopes")))
				.state((String) body.get("state"))
				.additionalParameters(additionalParameters)
				.attributes(attributes)
				.authorizationRequestUri((String) body.get("authorizationRequestUri"))
				.build();
	}

	private String encrypt(String plain) {
		try {
			byte[] iv = new byte[IV_LENGTH];
			RANDOM.nextBytes(iv);
			Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
			cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
			cipher.updateAAD(COOKIE_NAME.getBytes(StandardCharsets.US_ASCII));
			byte[] sealed = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
			byte[] out = ByteBuffer.allocate(iv.length + sealed.length).put(iv).put(sealed).array();
			return Base64.getUrlEncoder().withoutPadding().encodeToString(out);
		} catch (GeneralSecurityException e) {
			throw new IllegalStateException("OAuth 인증 요청을 암호화하지 못했어요", e);
		}
	}

	private String decrypt(String value) throws GeneralSecurityException {
		byte[] in = Base64.getUrlDecoder().decode(value);
		if (in.length <= IV_LENGTH) {
			throw new GeneralSecurityException("짧은 값");
		}
		Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
		cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, in, 0, IV_LENGTH));
		cipher.updateAAD(COOKIE_NAME.getBytes(StandardCharsets.US_ASCII));
		byte[] plain = cipher.doFinal(in, IV_LENGTH, in.length - IV_LENGTH);
		return new String(plain, StandardCharsets.UTF_8);
	}

	private static byte[] deriveKey(String secret) {
		if (secret == null || secret.isEmpty()) {
			throw new IllegalArgumentException("OAuth 쿠키 키를 만들 비밀값이 없어요");
		}
		try {
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
			return mac.doFinal(KEY_LABEL.getBytes(StandardCharsets.US_ASCII));
		} catch (GeneralSecurityException e) {
			throw new IllegalStateException(e);
		}
	}

}
