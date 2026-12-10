package com.jandilog.chat.dto;

// GraphQL ChatChannel 타입. unreadCount·muted는 보는 사람 기준. 시각은 KST ISO-8601
public record ChatChannelView(String id, String teamId, String name, int unreadCount, boolean muted,
		String createdAt) {
}
