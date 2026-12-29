package com.jandilog.chat.attachment.dto;

import java.util.List;

import com.jandilog.chat.attachment.domain.ChatAttachmentKind;

// GraphQL ChatAttachmentUpload. requiredHeaders는 PUT에 그대로 실어야 하는 서명 헤더, expiresAt은 KST ISO-8601
public record ChatAttachmentUploadView(String attachmentId, ChatAttachmentKind kind, String name, String uploadUrl,
		List<Header> requiredHeaders, String expiresAt) {

	public record Header(String name, String value) {
	}

}
