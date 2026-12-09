package com.jandilog.common.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;

import jakarta.servlet.http.Cookie;

// OAuth 인증 요청을 세션 없이 암호화 쿠키로 잇는다 (S2-02)
class EncryptedCookieAuthorizationRequestRepositoryTest {

	private static final String SECRET = "test-only-jwt-secret-key-0123456789-abcdefghijklmnopqrstuvwxyz";
	private static final Instant NOW = Instant.parse("2026-12-09T00:00:00Z");

	private final EncryptedCookieAuthorizationRequestRepository repository = repositoryAt(NOW);

	private static EncryptedCookieAuthorizationRequestRepository repositoryAt(Instant now) {
		return new EncryptedCookieAuthorizationRequestRepository(SECRET, true, Clock.fixed(now, ZoneOffset.UTC));
	}

	private static OAuth2AuthorizationRequest authorizationRequest(String state) {
		return OAuth2AuthorizationRequest.authorizationCode()
				.authorizationUri("https://github.com/login/oauth/authorize")
				.clientId("test-client")
				.redirectUri("https://api.example.com/login/oauth2/code/github")
				.scopes(Set.of("read:user"))
				.state(state)
				.attributes(attributes -> {
					attributes.put("registration_id", "github");
					attributes.put(ClientAwareAuthorizationRequestRepository.CLIENT_ATTRIBUTE, "APP");
					attributes.put(ClientAwareAuthorizationRequestRepository.CODE_CHALLENGE_ATTRIBUTE, "C".repeat(43));
				})
				.build();
	}

	private static String savedCookieValue(EncryptedCookieAuthorizationRequestRepository repo, String state) {
		MockHttpServletRequest start = new MockHttpServletRequest("GET", "/oauth2/authorization/github");
		MockHttpServletResponse response = new MockHttpServletResponse();
		repo.saveAuthorizationRequest(authorizationRequest(state), start, response);
		assertThat(start.getSession(false)).as("세션이 생기면 안 된다").isNull();
		return response.getCookie(EncryptedCookieAuthorizationRequestRepository.COOKIE_NAME).getValue();
	}

	private static MockHttpServletRequest callback(String state, String cookieValue) {
		MockHttpServletRequest request = new MockHttpServletRequest("GET", "/login/oauth2/code/github");
		request.setParameter("state", state);
		if (cookieValue != null) {
			request.setCookies(new Cookie(EncryptedCookieAuthorizationRequestRepository.COOKIE_NAME, cookieValue));
		}
		return request;
	}

	@Test
	void 저장한_인증_요청을_콜백에서_그대로_꺼낸다() {
		String value = savedCookieValue(repository, "s1");

		OAuth2AuthorizationRequest loaded = repository.loadAuthorizationRequest(callback("s1", value));

		OAuth2AuthorizationRequest expected = authorizationRequest("s1");
		assertThat(loaded).isNotNull();
		assertThat(loaded.getState()).isEqualTo("s1");
		assertThat(loaded.getClientId()).isEqualTo(expected.getClientId());
		assertThat(loaded.getRedirectUri()).isEqualTo(expected.getRedirectUri());
		assertThat(loaded.getAuthorizationUri()).isEqualTo(expected.getAuthorizationUri());
		assertThat(loaded.getScopes()).containsExactly("read:user");
		assertThat(loaded.getAuthorizationRequestUri()).isEqualTo(expected.getAuthorizationRequestUri());
		assertThat(loaded.getAttributes()).isEqualTo(expected.getAttributes());
	}

	@Test
	void 쿠키는_HttpOnly_Secure_SameSite_Lax이고_콜백_경로에만_간다() {
		MockHttpServletResponse response = new MockHttpServletResponse();
		repository.saveAuthorizationRequest(authorizationRequest("s2"), new MockHttpServletRequest(), response);

		String header = response.getHeader("Set-Cookie");
		assertThat(header).startsWith(EncryptedCookieAuthorizationRequestRepository.COOKIE_NAME + "=")
				.contains("Path=/login/oauth2/code/").contains("Max-Age=300").contains("HttpOnly").contains("Secure")
				.contains("SameSite=Lax").doesNotContainIgnoringCase("Domain=");
		// 평문 state·challenge가 쿠키에 그대로 보이지 않는다
		assertThat(header).doesNotContain("C".repeat(43)).doesNotContain("test-client");
	}

	@Test
	void state가_다르거나_없으면_꺼내지_않는다() {
		String value = savedCookieValue(repository, "s3");

		assertThat(repository.loadAuthorizationRequest(callback("other", value))).isNull();
		MockHttpServletRequest noState = callback("s3", value);
		noState.removeParameter("state");
		assertThat(repository.loadAuthorizationRequest(noState)).isNull();
	}

	@Test
	void 쿠키가_없거나_변조되면_꺼내지_않는다() {
		String value = savedCookieValue(repository, "s4");
		char last = value.charAt(value.length() - 1);
		String tampered = value.substring(0, value.length() - 1) + (last == 'A' ? 'B' : 'A');

		assertThat(repository.loadAuthorizationRequest(callback("s4", null))).isNull();
		assertThat(repository.loadAuthorizationRequest(callback("s4", tampered))).isNull();
		assertThat(repository.loadAuthorizationRequest(callback("s4", "not-base64!!"))).isNull();
		assertThat(repository.loadAuthorizationRequest(callback("s4", "A".repeat(5000)))).isNull();
	}

	@Test
	void 다른_키로_만든_쿠키는_꺼내지_않는다() {
		EncryptedCookieAuthorizationRequestRepository other = new EncryptedCookieAuthorizationRequestRepository(
				SECRET + "-other", true, Clock.fixed(NOW, ZoneOffset.UTC));
		String value = savedCookieValue(other, "s5");

		assertThat(repository.loadAuthorizationRequest(callback("s5", value))).isNull();
	}

	@Test
	void 만든_지_5분이_지나면_꺼내지_않는다() {
		String value = savedCookieValue(repository, "s6");

		assertThat(repositoryAt(NOW.plusSeconds(300)).loadAuthorizationRequest(callback("s6", value))).isNotNull();
		assertThat(repositoryAt(NOW.plusSeconds(301)).loadAuthorizationRequest(callback("s6", value))).isNull();
	}

	@Test
	void 꺼내면_쿠키를_지우는_응답을_보낸다() {
		String value = savedCookieValue(repository, "s7");
		MockHttpServletResponse response = new MockHttpServletResponse();

		assertThat(repository.removeAuthorizationRequest(callback("s7", value), response)).isNotNull();

		List<String> headers = response.getHeaders("Set-Cookie");
		assertThat(headers).hasSize(1);
		assertThat(headers.get(0)).startsWith(EncryptedCookieAuthorizationRequestRepository.COOKIE_NAME + "=;")
				.contains("Max-Age=0").contains("Path=/login/oauth2/code/");
	}

	@Test
	void 로컬에서_Secure를_끄면_쿠키에도_Secure가_붙지_않는다() {
		EncryptedCookieAuthorizationRequestRepository local = new EncryptedCookieAuthorizationRequestRepository(
				SECRET, false, Clock.fixed(NOW, ZoneOffset.UTC));
		MockHttpServletResponse response = new MockHttpServletResponse();
		local.saveAuthorizationRequest(authorizationRequest("s8"), new MockHttpServletRequest(), response);

		assertThat(response.getHeader("Set-Cookie")).doesNotContain("Secure");
	}

}
