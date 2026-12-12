package com.jandilog.common.ratelimit;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

// 회원별 1분 쓰기 상한 (2026-12-12 사용자 결정). jandilog.write-limit.* 로 바꾼다
@ConfigurationProperties(prefix = "jandilog.write-limit")
public record WriteLimitProperties(
		@DefaultValue("30") int chatMessage,
		@DefaultValue("5") int postCreate,
		@DefaultValue("20") int commentCreate,
		@DefaultValue("3") int teamCreate,
		@DefaultValue("20") int chatAttachmentUpload) {

	public WriteLimitProperties {
		if (chatMessage < 1 || postCreate < 1 || commentCreate < 1 || teamCreate < 1 || chatAttachmentUpload < 1) {
			throw new IllegalArgumentException("jandilog.write-limit.* 값은 1 이상이어야 해요");
		}
	}

	public int limitOf(WriteKind kind) {
		return switch (kind) {
			case CHAT_MESSAGE -> chatMessage;
			case POST_CREATE -> postCreate;
			case COMMENT_CREATE -> commentCreate;
			case TEAM_CREATE -> teamCreate;
			case CHAT_ATTACHMENT_UPLOAD -> chatAttachmentUpload;
		};
	}

}
