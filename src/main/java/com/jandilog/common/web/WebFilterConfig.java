package com.jandilog.common.web;

import java.time.Clock;

import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

import com.jandilog.common.security.SecurityErrorResponder;

// 서블릿 필터 등록. 본문 상한은 Spring Security 필터(-100)보다 먼저 돈다
@Configuration
public class WebFilterConfig {

	@Bean
	FilterRegistrationBean<GraphQlBodyLimitFilter> graphQlBodyLimitFilter(SecurityErrorResponder errorResponder,
			Clock clock) {
		FilterRegistrationBean<GraphQlBodyLimitFilter> registration = new FilterRegistrationBean<>(
				new GraphQlBodyLimitFilter(errorResponder, clock));
		registration.addUrlPatterns("/graphql");
		registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
		return registration;
	}

	// GitHub 웹훅 본문도 Caddy와 같은 1,000,000바이트 상한·10초 마감으로 먼저 읽는다 (기능명세서 12장, S2-C09)
	@Bean
	FilterRegistrationBean<GraphQlBodyLimitFilter> githubWebhookBodyLimitFilter(SecurityErrorResponder errorResponder,
			Clock clock) {
		FilterRegistrationBean<GraphQlBodyLimitFilter> registration = new FilterRegistrationBean<>(
				GraphQlBodyLimitFilter.forGithubWebhook(errorResponder, clock));
		// 같은 필터 클래스라 이름을 따로 줘야 두 번째 등록이 빠지지 않는다
		registration.setName("githubWebhookBodyLimitFilter");
		registration.addUrlPatterns("/webhooks/github/*");
		registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
		return registration;
	}

}
