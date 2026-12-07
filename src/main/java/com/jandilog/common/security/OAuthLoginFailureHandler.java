package com.jandilog.common.security;

import java.io.IOException;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.stereotype.Component;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

// GitHub 인증 실패·취소 시 웹/앱으로 오류 구분만 싣고 돌려보낸다 (E-04)
@Component
public class OAuthLoginFailureHandler implements AuthenticationFailureHandler {

	private static final Logger log = LoggerFactory.getLogger(OAuthLoginFailureHandler.class);

	private static final int MAX_LOGGED_LENGTH = 64;
	private static final Pattern UNSAFE_LOG_CHARS = Pattern.compile("[^A-Za-z0-9_.-]");

	private final LoginRedirector redirector;

	public OAuthLoginFailureHandler(LoginRedirector redirector) {
		this.redirector = redirector;
	}

	@Override
	public void onAuthenticationFailure(HttpServletRequest request, HttpServletResponse response,
			AuthenticationException exception) throws IOException {
		HttpSession session = request.getSession(false);
		if (session != null) {
			session.invalidate();
		}
		// OAuth 오류 코드만 기록한다. 콜백의 error 값은 사용자가 넣을 수 있어 로그용으로 정리한다
		String errorCode = exception instanceof OAuth2AuthenticationException oauth
				? oauth.getError().getErrorCode() : exception.getClass().getSimpleName();
		log.warn("GitHub 로그인 실패: {}", forLog(errorCode));

		boolean cancelled = "access_denied".equals(errorCode);
		redirector.sendError(request, response, cancelled ? "cancelled" : "failed");
	}

	// 오류 코드 문자([A-Za-z0-9_.-]) 밖은 ?로 바꾸고 64자로 자른다. 줄바꿈으로 가짜 로그 줄을 만들지 못하게 한다
	static String forLog(String errorCode) {
		if (errorCode == null) {
			return "null";
		}
		String limited = errorCode.length() > MAX_LOGGED_LENGTH ? errorCode.substring(0, MAX_LOGGED_LENGTH) : errorCode;
		return UNSAFE_LOG_CHARS.matcher(limited).replaceAll("?");
	}

}
