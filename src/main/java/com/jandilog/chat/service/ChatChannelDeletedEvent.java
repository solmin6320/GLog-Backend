package com.jandilog.chat.service;

// 채널을 지우면서 메시지를 지울 때 발행한다 (알림 preview 정리용, A-03)
public record ChatChannelDeletedEvent(long channelId) {
}
