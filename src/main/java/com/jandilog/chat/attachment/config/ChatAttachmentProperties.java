package com.jandilog.chat.attachment.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

// 채팅 이미지 첨부 S3 설정. 버킷이 비어 있으면 첨부 기능만 꺼진다. 자격 증명은 SDK 기본 체인(운영은 EC2 인스턴스 역할).
// dailyBytesPerMember: 회원당 하루(KST) 업로드 총량, 기본 200MB (2026-12-12 사용자 결정)
@ConfigurationProperties(prefix = "jandilog.chat-attachment")
public record ChatAttachmentProperties(String bucket, String region, Long dailyBytesPerMember) {

	static final String DEFAULT_REGION = "ap-northeast-2";
	public static final long DEFAULT_DAILY_BYTES_PER_MEMBER = 200L * 1024 * 1024;

	public ChatAttachmentProperties {
		bucket = bucket == null ? "" : bucket.strip();
		region = region == null || region.isBlank() ? DEFAULT_REGION : region.strip();
		dailyBytesPerMember = dailyBytesPerMember == null ? DEFAULT_DAILY_BYTES_PER_MEMBER : dailyBytesPerMember;
		if (dailyBytesPerMember < 1) {
			throw new IllegalArgumentException("jandilog.chat-attachment.daily-bytes-per-member는 1 이상이어야 해요");
		}
	}

	public boolean enabled() {
		return !bucket.isEmpty();
	}

}
