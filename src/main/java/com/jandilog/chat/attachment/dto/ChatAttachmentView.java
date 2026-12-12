package com.jandilog.chat.attachment.dto;

// GraphQL ChatAttachment. url은 1시간짜리 presigned GET으로 조회·방송할 때마다 새로 서명한다
public record ChatAttachmentView(String id, String contentType, long size, String url) {
}
