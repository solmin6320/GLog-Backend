package com.jandilog.common.security;

import java.io.IOException;

import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

// 등록되지 않은 registrationId로 로그인을 시작하면 404로 끝낸다. 스택 로그는 남기지 않는다 (S1-04)
public class UnknownRegistrationFilter extends OncePerRequestFilter {

	private static final String REGISTRATION_ID = "registrationId";

	private final RequestMatcher matcher = PathPatternRequestMatcher.withDefaults()
			.matcher("/oauth2/authorization/{" + REGISTRATION_ID + "}");
	private final ClientRegistrationRepository registrations;

	public UnknownRegistrationFilter(ClientRegistrationRepository registrations) {
		this.registrations = registrations;
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		RequestMatcher.MatchResult result = matcher.matcher(request);
		if (result.isMatch() && registrations.findByRegistrationId(result.getVariables().get(REGISTRATION_ID)) == null) {
			response.sendError(HttpStatus.NOT_FOUND.value());
			return;
		}
		chain.doFilter(request, response);
	}

}
