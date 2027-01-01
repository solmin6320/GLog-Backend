package com.jandilog.chat.attachment.dto;

import com.jandilog.chat.attachment.domain.ChatAttachmentKind;

// GraphQL ChatAttachment. url(보기)·downloadUrl(내려받기)은 1시간짜리 presigned GET으로 조회·방송할 때마다 새로 서명한다
public record ChatAttachmentView(String id, ChatAttachmentKind kind, String name, String contentType, long size,
		String url, String downloadUrl) {
}
