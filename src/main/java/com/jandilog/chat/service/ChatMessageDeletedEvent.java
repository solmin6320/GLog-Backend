package com.jandilog.chat.service;

// 채팅 메시지(답글 포함)를 지운 뒤 발행한다 (알림 preview 정리용, A-03). messageId는 Mongo _id 16진수
public record ChatMessageDeletedEvent(String messageId) {
}
