package com.jandilog.common.config;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.List;

import org.springframework.boot.security.autoconfigure.actuate.web.servlet.EndpointRequest;
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint;
import org.springframework.boot.web.server.autoconfigure.ServerProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestRedirectFilter;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.web.OAuth2ProtectedResourceMetadataFilter;
import org.springframework.security.web.DefaultSecurityFilterChain;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import com.jandilog.common.security.ClientAwareAuthorizationRequestRepository;
import com.jandilog.common.security.EncryptedCookieAuthorizationRequestRepository;
import com.jandilog.common.security.MemberJwtAuthenticationConverter;
import com.jandilog.common.security.OAuthLoginFailureHandler;
import com.jandilog.common.security.OAuthLoginSuccessHandler;
import com.jandilog.common.security.SecurityErrorResponder;
import com.jandilog.common.security.UnknownRegistrationFilter;

@Configuration
@EnableWebSecurity
// 권한은 메서드 단위 @PreAuthorize (기능명세서 10장)
@EnableMethodSecurity
public class SecurityConfig {

	// GitHub OAuth 시작·콜백 경로. 인증 요청은 암호화 쿠키에 담고 서버 세션은 만들지 않는다 (S2-02)
	// CSRF는 끈다: GET 두 경로뿐이고 콜백은 state로 검증한다. 켜 두면 POST 요청마다 CSRF 토큰 세션이 생긴다
	@Bean
	@Order(1)
	SecurityFilterChain oauthLoginFilterChain(HttpSecurity http, OAuthLoginSuccessHandler successHandler,
			OAuthLoginFailureHandler failureHandler, ClientRegistrationRepository registrations,
			AuthProperties authProperties, ServerProperties serverProperties, Clock clock) throws Exception {
		boolean secureCookie = !Boolean.FALSE.equals(serverProperties.getServlet().getSession().getCookie().getSecure());
		EncryptedCookieAuthorizationRequestRepository cookieRepository = new EncryptedCookieAuthorizationRequestRepository(
				authProperties.jwt().secret(), secureCookie, clock);
		http.securityMatcher("/oauth2/**", "/login/oauth2/**")
				.authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
				.csrf(AbstractHttpConfigurer::disable)
				.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
				.addFilterBefore(new UnknownRegistrationFilter(registrations), OAuth2AuthorizationRequestRedirectFilter.class)
				.oauth2Login(oauth -> oauth
						.authorizationEndpoint(endpoint -> endpoint
								.authorizationRequestRepository(new ClientAwareAuthorizationRequestRepository(cookieRepository)))
						.successHandler(successHandler)
						.failureHandler(failureHandler));
		return http.build();
	}

	// 그 밖의 모든 요청: 세션 없이 Bearer JWT만 검사한다. 허용 목록 밖은 ACTIVE 회원(ROLE_MEMBER)만 통과.
	// /graphql은 일회용 코드 교환이 비로그인이라 URL에서는 열고, 권한은 @PreAuthorize와 RootFieldAccessGuard가 맡는다
	@Bean
	@Order(2)
	SecurityFilterChain apiFilterChain(HttpSecurity http, JwtDecoder jwtDecoder,
			MemberJwtAuthenticationConverter jwtConverter, SecurityErrorResponder errorResponder) throws Exception {
		http.cors(Customizer.withDefaults())
				// 쿠키 인증을 쓰지 않는 Bearer 전용 API
				.csrf(AbstractHttpConfigurer::disable)
				.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
				.authorizeHttpRequests(auth -> auth
						.requestMatchers(EndpointRequest.to(HealthEndpoint.class)).permitAll()
						.requestMatchers("/graphql", "/error").permitAll()
						// GitHub 웹훅은 토큰 없이 받고 서명(X-Hub-Signature-256)으로 검증한다 (기능명세서 12장)
						.requestMatchers(HttpMethod.POST, "/webhooks/github/*").permitAll()
						// 팀 이미지는 주소의 무작위 값을 아는 사람이면 로그인 없이 본다 (기능명세서 2장 '팀 이미지')
						.requestMatchers(HttpMethod.GET, "/team-images/*").permitAll()
						// 팀 채팅 웹소켓 핸드셰이크. 인증은 STOMP CONNECT에서 한다 (ChatStompInterceptor)
						.requestMatchers("/ws").permitAll()
						.anyRequest().hasRole("MEMBER"))
				.oauth2ResourceServer(resourceServer -> resourceServer
						.jwt(jwt -> jwt.decoder(jwtDecoder).jwtAuthenticationConverter(jwtConverter))
						.authenticationEntryPoint(errorResponder)
						.accessDeniedHandler(errorResponder))
				.exceptionHandling(handling -> handling
						.authenticationEntryPoint(errorResponder)
						.accessDeniedHandler(errorResponder));
		DefaultSecurityFilterChain chain = http.build();
		// 권한 검사 전에 /.well-known/oauth-protected-resource를 여는 필터를 뺀다. Security 7에는 끄는 설정이 없다
		chain.getFilters().removeIf(OAuth2ProtectedResourceMetadataFilter.class::isInstance);
		return chain;
	}

	// CORS는 웹 도메인 하나만 허용한다. 앱은 출처 개념이 없어 해당 없음 (기능명세서 10장)
	@Bean
	CorsConfigurationSource corsConfigurationSource(AuthProperties properties) {
		URI web = URI.create(properties.webBaseUrl());
		String origin = web.getScheme() + "://" + web.getAuthority();

		CorsConfiguration cors = new CorsConfiguration();
		cors.setAllowedOrigins(List.of(origin));
		cors.setAllowedMethods(List.of("GET", "POST", "OPTIONS"));
		cors.setAllowedHeaders(List.of("Authorization", "Content-Type"));
		cors.setAllowCredentials(false);
		cors.setMaxAge(Duration.ofHours(1));

		UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
		source.registerCorsConfiguration("/**", cors);
		return source;
	}

}
