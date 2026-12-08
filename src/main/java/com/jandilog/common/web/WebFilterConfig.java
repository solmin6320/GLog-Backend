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

}
