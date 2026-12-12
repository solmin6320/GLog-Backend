package com.jandilog.chat.attachment.domain;

// PENDING: 발급만 함, ATTACHED: 메시지에 붙음, DELETING: S3 객체를 지울 차례
public enum ChatAttachmentStatus {
	PENDING,
	ATTACHED,
	DELETING
}
