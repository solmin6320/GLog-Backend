package com.jandilog.common.config;

import java.time.Clock;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.jandilog.common.time.TimeZones;

@Configuration
@EnableConfigurationProperties({AuthProperties.class, AdminProperties.class})
public class AppConfig {

	// 앱이 DB에 넣는 시각은 항상 KST (DB명세서 1-0)
	@Bean
	Clock clock() {
		return Clock.system(TimeZones.KST);
	}

}
