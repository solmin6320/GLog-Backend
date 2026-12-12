package com.jandilog.chat.service;

// 채팅 메시지를 고친 뒤 발행한다 (알림 preview 정리용, A-03). messageId는 Mongo _id 16진수, preview는 새 본문 앞 100자
public record ChatMessageEditedEvent(String messageId, String preview) {
}
