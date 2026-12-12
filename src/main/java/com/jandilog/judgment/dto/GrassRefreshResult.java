package com.jandilog.judgment.dto;

// GraphQL GrassRefreshResult. 두 시각 모두 KST ISO-8601(오프셋 없음)
public record GrassRefreshResult(String fetchedAt, String nextAvailableAt) {
}
