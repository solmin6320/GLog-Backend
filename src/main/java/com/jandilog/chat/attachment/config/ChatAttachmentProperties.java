package com.jandilog.chat.attachment.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

// 채팅 이미지 첨부 S3 설정. 버킷이 비어 있으면 첨부 기능만 꺼진다. 자격 증명은 SDK 기본 체인(운영은 EC2 인스턴스 역할)
@ConfigurationProperties(prefix = "jandilog.chat-attachment")
public record ChatAttachmentProperties(String bucket, String region) {

	static final String DEFAULT_REGION = "ap-northeast-2";

	public ChatAttachmentProperties {
		bucket = bucket == null ? "" : bucket.strip();
		region = region == null || region.isBlank() ? DEFAULT_REGION : region.strip();
	}

	public boolean enabled() {
		return !bucket.isEmpty();
	}

}
