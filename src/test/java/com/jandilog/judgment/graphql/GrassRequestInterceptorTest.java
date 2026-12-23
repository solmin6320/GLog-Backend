package com.jandilog.judgment.graphql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.graphql.server.WebGraphQlRequest;
import org.springframework.graphql.server.WebGraphQlResponse;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;

import com.jandilog.common.security.AuthenticatedMember;
import com.jandilog.common.security.MemberAuthenticationToken;
import com.jandilog.judgment.service.GrassRequestRefreshService;
import com.jandilog.member.domain.MemberRole;
import com.jandilog.member.domain.MemberStatus;

import reactor.core.publisher.Mono;

class GrassRequestInterceptorTest {

	private final GrassRequestRefreshService service = mock(GrassRequestRefreshService.class);
	private final GrassRequestInterceptor interceptor = new GrassRequestInterceptor(service);
	private final WebGraphQlRequest request = mock(WebGraphQlRequest.class);
	private final WebGraphQlResponse response = mock(WebGraphQlResponse.class);

	@AfterEach
	void clearContext() {
		SecurityContextHolder.clearContext();
	}

	private static void login(MemberStatus status) {
		SecurityContextHolder.getContext().setAuthentication(new MemberAuthenticationToken(
				new AuthenticatedMember(7L, status, MemberRole.MEMBER), null, List.of()));
	}

	@Test
	void 활성_회원의_요청은_처리가_끝난_뒤에_맡긴다() {
		login(MemberStatus.ACTIVE);

		WebGraphQlResponse result = interceptor.intercept(request, next -> Mono.fromSupplier(() -> {
			verify(service, never()).onRequest(anyLong());
			return response;
		})).block();

		assertThat(result).isSameAs(response);
		verify(service).onRequest(7L);
	}

	@Test
	void 비로그인과_이용_정지_회원은_맡기지_않고_응답은_그대로다() {
		assertThat(interceptor.intercept(request, next -> Mono.just(response)).block()).isSameAs(response);
		SecurityContextHolder.getContext().setAuthentication(new AnonymousAuthenticationToken("key", "anonymousUser",
				AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS")));
		assertThat(interceptor.intercept(request, next -> Mono.just(response)).block()).isSameAs(response);
		login(MemberStatus.SUSPENDED);
		assertThat(interceptor.intercept(request, next -> Mono.just(response)).block()).isSameAs(response);

		verifyNoInteractions(service);
	}

	@Test
	void 맡기기가_실패해도_응답과_원래_오류는_그대로다() {
		login(MemberStatus.ACTIVE);
		doThrow(new IllegalStateException("맡기기 실패")).when(service).onRequest(7L);

		assertThat(interceptor.intercept(request, next -> Mono.just(response)).block()).isSameAs(response);
		assertThatThrownBy(() -> interceptor
				.intercept(request, next -> Mono.error(new IllegalArgumentException("원래 오류"))).block())
				.isInstanceOf(IllegalArgumentException.class).hasMessage("원래 오류");
	}

}
