package com.jandilog.chat.github.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

// 이슈가 아닌 소식(PR · 릴리스 · 배포)과 리뷰 알림을 켠다. 웹 화면이 배포되기 전에는 꺼 둔다.
// 꺼도 PR 모으기와 목록 조회는 그대로 한다
@ConfigurationProperties(prefix = "jandilog.github-news")
public record GithubNewsProperties(boolean enabled) {
}
