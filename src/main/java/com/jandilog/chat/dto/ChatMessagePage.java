package com.jandilog.chat.dto;

import java.util.List;

// 채팅 메시지 한 페이지. nextCursor는 after로 이어 읽는 쪽(채널은 더 옛날, 스레드는 더 새것),
// prevCursor는 before로 이어 읽는 반대쪽. 그쪽에 더 없으면 null
public record ChatMessagePage(List<ChatMessageView> items, String nextCursor, String prevCursor) {
}
