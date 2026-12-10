package com.jandilog.chat.dto;

import java.util.List;

// GraphQL ChatThread 타입: 최상위 메시지와 그 답글(오래된 순) 한 페이지
public record ChatThreadView(ChatMessageView parent, List<ChatMessageView> items, String nextCursor) {
}
