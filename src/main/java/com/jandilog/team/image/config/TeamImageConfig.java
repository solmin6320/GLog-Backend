package com.jandilog.team.image.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

// 팀 이미지 설정 바인딩
@Configuration
@EnableConfigurationProperties(TeamImageProperties.class)
public class TeamImageConfig {

}
