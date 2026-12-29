package com.jandilog.chat.service;

// 채널 읽음 위치가 앞으로 옮겨진 뒤 발행하는 Spring 이벤트 (알림 읽음용, 기능명세서 12장).
// messageId는 읽은 최상위 메시지의 Mongo _id 16진수
public record ChatChannelReadEvent(long memberId, long channelId, String messageId) {
}
