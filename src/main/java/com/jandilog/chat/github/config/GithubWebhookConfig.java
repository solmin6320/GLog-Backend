package com.jandilog.chat.github.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

// 웹훅 설정 바인딩
@Configuration
@EnableConfigurationProperties({ GithubWebhookProperties.class, GithubNewsProperties.class })
public class GithubWebhookConfig {

}
