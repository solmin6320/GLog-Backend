package com.jandilog.common.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;

import com.jandilog.common.config.AuthProperties;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

// GitHub 화면에서 취소하면 cancelled, 그 밖의 실패는 failed로 돌려보낸다 (E-04)
class OAuthLoginFailureHandlerTest {

	private final OAuthLoginFailureHandler handler = new OAuthLoginFailureHandler(new LoginRedirector(
			new AuthProperties("https://jandi.example.com", "jandilog://auth",
					new AuthProperties.Jwt("unit-test-secret-key-0123456789-abcdefghijklmnopqrstuvwxyz", "jandilog", 60))));

	private MockHttpServletRequest request(LoginClient client) {
		MockHttpServletRequest request = new MockHttpServletRequest();
		request.setAttribute(ClientAwareAuthorizationRequestRepository.CLIENT_ATTRIBUTE, client.name());
		return request;
	}

	@Test
	void access_denied는_취소로_돌려보낸다() throws IOException {
		MockHttpServletResponse response = new MockHttpServletResponse();

		handler.onAuthenticationFailure(request(LoginClient.WEB), response,
				new OAuth2AuthenticationException(new OAuth2Error("access_denied")));

		assertThat(response.getHeader("Location")).isEqualTo("https://jandi.example.com/auth/callback?error=cancelled");
	}

	@Test
	void 그_밖의_OAuth_오류는_실패로_돌려보낸다() throws IOException {
		MockHttpServletResponse response = new MockHttpServletResponse();

		handler.onAuthenticationFailure(request(LoginClient.WEB), response,
				new OAuth2AuthenticationException(new OAuth2Error("invalid_request")));

		assertThat(response.getHeader("Location")).isEqualTo("https://jandi.example.com/auth/callback?error=failed");
	}

	@Test
	void OAuth가_아닌_예외도_실패로_돌려보낸다() throws IOException {
		MockHttpServletResponse response = new MockHttpServletResponse();

		handler.onAuthenticationFailure(request(LoginClient.WEB), response, new BadCredentialsException("x"));

		assertThat(response.getHeader("Location")).isEqualTo("https://jandi.example.com/auth/callback?error=failed");
	}

	@Test
	void 앱에서_시작했으면_딥링크로_돌려보낸다() throws IOException {
		MockHttpServletResponse response = new MockHttpServletResponse();

		handler.onAuthenticationFailure(request(LoginClient.APP), response,
				new OAuth2AuthenticationException(new OAuth2Error("access_denied")));

		assertThat(response.getHeader("Location")).isEqualTo("jandilog://auth?error=cancelled");
	}

	@Test
	void 인증을_잇던_세션은_버린다() throws IOException {
		MockHttpServletRequest request = request(LoginClient.WEB);
		MockHttpSession session = (MockHttpSession) request.getSession(true);

		handler.onAuthenticationFailure(request, new MockHttpServletResponse(), new BadCredentialsException("x"));

		assertThat(session.isInvalid()).isTrue();
	}

	@Test
	void 콜백_error에_줄바꿈을_넣어도_로그는_한_줄이고_64자를_넘지_않는다() throws IOException {
		ListAppender<ILoggingEvent> logs = new ListAppender<>();
		logs.start();
		Logger logger = (Logger) LoggerFactory.getLogger(OAuthLoginFailureHandler.class);
		logger.addAppender(logs);
		try {
			String forged = "access_denied\r\n2026-12-08 INFO 관리자 팀 기능 사용: action=가짜" + "x".repeat(200);

			handler.onAuthenticationFailure(request(LoginClient.WEB), new MockHttpServletResponse(),
					new OAuth2AuthenticationException(new OAuth2Error(forged)));

			assertThat(logs.list).hasSize(1);
			String message = logs.list.get(0).getFormattedMessage();
			assertThat(message).doesNotContain("\r", "\n", "관리자");
			assertThat(message).startsWith("GitHub 로그인 실패: access_denied??2026-12-08?INFO?");
			assertThat(message.length()).isLessThanOrEqualTo("GitHub 로그인 실패: ".length() + 64);
		} finally {
			logger.detachAppender(logs);
		}
	}

	@Test
	void 알려진_오류_코드는_그대로_남긴다() {
		assertThat(OAuthLoginFailureHandler.forLog("authorization_request_not_found"))
				.isEqualTo("authorization_request_not_found");
		assertThat(OAuthLoginFailureHandler.forLog("BadCredentialsException")).isEqualTo("BadCredentialsException");
		assertThat(OAuthLoginFailureHandler.forLog(null)).isEqualTo("null");
	}

}
