package com.jandilog.common.ratelimit;

import java.util.stream.IntStream;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

// 회원별 쓰기 상한 (2026-12-12 사용자 결정, 하루 상한·수정·삭제·웹훅은 2026-12-13, 글 검색은 2026-12-26, 팀 이미지는 2026-12-27). jandilog.write-limit.* 로 바꾼다.
// 1분 상한은 종류마다, 하루(KST) 상한은 채팅·글·댓글 쓰기와 아이디 초대, 팀 이미지 업로드 주소만, githubWebhook은 레포 연결 하나당 1분 상한
@ConfigurationProperties(prefix = "jandilog.write-limit")
public record WriteLimitProperties(
		@DefaultValue("30") int chatMessage,
		@DefaultValue("5") int postCreate,
		@DefaultValue("20") int commentCreate,
		@DefaultValue("3") int teamCreate,
		@DefaultValue("20") int chatAttachmentUpload,
		@DefaultValue("30") int chatMessageEdit,
		@DefaultValue("30") int chatMessageDelete,
		@DefaultValue("30") int postUpdate,
		@DefaultValue("30") int postDelete,
		@DefaultValue("30") int commentUpdate,
		@DefaultValue("30") int commentDelete,
		@DefaultValue("10") int teamInvite,
		@DefaultValue("10") int teamImageUpload,
		@DefaultValue("60") int postSearch,
		@DefaultValue Daily daily,
		@DefaultValue("60") int githubWebhook) {

	public WriteLimitProperties {
		boolean invalid = IntStream.of(chatMessage, postCreate, commentCreate, teamCreate, chatAttachmentUpload,
				chatMessageEdit, chatMessageDelete, postUpdate, postDelete, commentUpdate, commentDelete, teamInvite,
				teamImageUpload, postSearch, githubWebhook)
				.anyMatch(limit -> limit < 1);
		if (invalid || daily == null) {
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
			case CHAT_MESSAGE_EDIT -> chatMessageEdit;
			case CHAT_MESSAGE_DELETE -> chatMessageDelete;
			case POST_UPDATE -> postUpdate;
			case POST_DELETE -> postDelete;
			case COMMENT_UPDATE -> commentUpdate;
			case COMMENT_DELETE -> commentDelete;
			case TEAM_INVITE -> teamInvite;
			case TEAM_IMAGE_UPLOAD -> teamImageUpload;
			case POST_SEARCH -> postSearch;
		};
	}

	// 하루 상한. 하루 상한이 없는 종류는 0
	public int dailyLimitOf(WriteKind kind) {
		return switch (kind) {
			case CHAT_MESSAGE -> daily.chatMessage();
			case POST_CREATE -> daily.postCreate();
			case COMMENT_CREATE -> daily.commentCreate();
			case TEAM_INVITE -> daily.teamInvite();
			case TEAM_IMAGE_UPLOAD -> daily.teamImageUpload();
			default -> 0;
		};
	}

	// 회원별 하루(KST 자정 기준) 쓰기 상한 (2026-12-13 사용자 결정, P-01, 아이디 초대는 2026-12-14)
	public record Daily(
			@DefaultValue("1000") int chatMessage,
			@DefaultValue("50") int postCreate,
			@DefaultValue("300") int commentCreate,
			@DefaultValue("50") int teamInvite,
			@DefaultValue("30") int teamImageUpload) {

		public Daily {
			if (chatMessage < 1 || postCreate < 1 || commentCreate < 1 || teamInvite < 1 || teamImageUpload < 1) {
				throw new IllegalArgumentException("jandilog.write-limit.daily.* 값은 1 이상이어야 해요");
			}
		}

	}

}
