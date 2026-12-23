package com.jandilog.judgment.graphql;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.graphql.server.WebGraphQlInterceptor;
import org.springframework.graphql.server.WebGraphQlRequest;
import org.springframework.graphql.server.WebGraphQlResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import com.jandilog.common.security.AuthenticatedMember;
import com.jandilog.judgment.service.GrassRequestRefreshService;
import com.jandilog.member.domain.MemberStatus;

import reactor.core.publisher.Mono;

// 활성 회원의 GraphQL 요청이면 종류와 상관없이 본인 잔디 확인을 맡긴다 (2026-12-23 사용자 결정).
// 요청 처리가 끝난 뒤에 맡겨 [새로고침]·화면 채움과 GitHub를 겹쳐 부르지 않는다. 실패해도 응답은 그대로다
@Component
public class GrassRequestInterceptor implements WebGraphQlInterceptor {

	private static final Logger log = LoggerFactory.getLogger(GrassRequestInterceptor.class);

	private final GrassRequestRefreshService requestRefreshService;

	public GrassRequestInterceptor(GrassRequestRefreshService requestRefreshService) {
		this.requestRefreshService = requestRefreshService;
	}

	@Override
	public Mono<WebGraphQlResponse> intercept(WebGraphQlRequest request, Chain chain) {
		Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
		// 비로그인과 이용 정지 회원은 맡기지 않는다
		if (authentication == null || !(authentication.getPrincipal() instanceof AuthenticatedMember member)
				|| member.status() != MemberStatus.ACTIVE) {
			return chain.next(request);
		}
		return chain.next(request).doOnTerminate(() -> offer(member.id()));
	}

	private void offer(long memberId) {
		try {
			requestRefreshService.onRequest(memberId);
		}
		catch (RuntimeException e) {
			log.warn("요청 때 잔디 확인을 맡기지 못했어요 memberId={} type={}", memberId, e.getClass().getSimpleName());
		}
	}

}
