package com.jandilog.common.security;

import org.springframework.security.oauth2.client.web.AuthorizationRequestRepository;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;

import com.jandilog.member.service.AuthCodeService;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

// 시작 요청의 client·code_challenge 파라미터를 인증 요청에 실어 두었다가, 콜백 때 request 속성으로 꺼내 준다
public class ClientAwareAuthorizationRequestRepository
		implements AuthorizationRequestRepository<OAuth2AuthorizationRequest> {

	public static final String CLIENT_ATTRIBUTE = LoginClient.class.getName();
	public static final String CODE_CHALLENGE_ATTRIBUTE = ClientAwareAuthorizationRequestRepository.class.getName()
			+ ".codeChallenge";

	private final AuthorizationRequestRepository<OAuth2AuthorizationRequest> delegate;

	// 실제 보관은 delegate(운영은 암호화 쿠키)가 맡는다
	public ClientAwareAuthorizationRequestRepository(AuthorizationRequestRepository<OAuth2AuthorizationRequest> delegate) {
		this.delegate = delegate;
	}

	public static LoginClient clientOf(HttpServletRequest request) {
		Object value = request.getAttribute(CLIENT_ATTRIBUTE);
		return LoginClient.from(value instanceof String s ? s : null);
	}

	// 형식에 맞는 S256 challenge만 돌려준다. 없으면 null
	public static String codeChallengeOf(HttpServletRequest request) {
		Object value = request.getAttribute(CODE_CHALLENGE_ATTRIBUTE);
		return value instanceof String s && AuthCodeService.isValidChallenge(s) ? s : null;
	}

	@Override
	public OAuth2AuthorizationRequest loadAuthorizationRequest(HttpServletRequest request) {
		return delegate.loadAuthorizationRequest(request);
	}

	@Override
	public void saveAuthorizationRequest(OAuth2AuthorizationRequest authorizationRequest,
			HttpServletRequest request, HttpServletResponse response) {
		if (authorizationRequest == null) {
			delegate.saveAuthorizationRequest(null, request, response);
			return;
		}
		LoginClient client = LoginClient.from(request.getParameter("client"));
		String challenge = request.getParameter("code_challenge");
		OAuth2AuthorizationRequest withClient = OAuth2AuthorizationRequest.from(authorizationRequest)
				.attributes(attributes -> {
					attributes.put(CLIENT_ATTRIBUTE, client.name());
					if (AuthCodeService.isValidChallenge(challenge)) {
						attributes.put(CODE_CHALLENGE_ATTRIBUTE, challenge);
					}
				})
				.build();
		delegate.saveAuthorizationRequest(withClient, request, response);
	}

	@Override
	public OAuth2AuthorizationRequest removeAuthorizationRequest(HttpServletRequest request,
			HttpServletResponse response) {
		return remember(delegate.removeAuthorizationRequest(request, response), request);
	}

	private OAuth2AuthorizationRequest remember(OAuth2AuthorizationRequest authorizationRequest,
			HttpServletRequest request) {
		if (authorizationRequest != null) {
			request.setAttribute(CLIENT_ATTRIBUTE, authorizationRequest.getAttribute(CLIENT_ATTRIBUTE));
			request.setAttribute(CODE_CHALLENGE_ATTRIBUTE, authorizationRequest.getAttribute(CODE_CHALLENGE_ATTRIBUTE));
		}
		return authorizationRequest;
	}

}
