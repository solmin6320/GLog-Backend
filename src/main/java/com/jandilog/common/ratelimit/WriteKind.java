package com.jandilog.common.ratelimit;

import java.util.Arrays;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

// 회원별 빈도 제한을 거는 루트 필드와 Redis 키 이름 (2026-12-12 사용자 결정, 수정·삭제는 2026-12-13 P-03, 아이디 초대는 2026-12-14).
// 글 검색(POST_SEARCH)만 Query이고 나머지는 Mutation이다 (2026-12-26 사용자 결정)
public enum WriteKind {

	// 스레드 답글 포함. 채팅 보내기는 GraphQL로만 받는다(STOMP SEND는 거부, C-01)
	CHAT_MESSAGE("sendChatMessage", "chat-message"),
	POST_CREATE("createPost", "post"),
	COMMENT_CREATE("createComment", "comment"),
	TEAM_CREATE("createTeam", "team"),
	// 채팅 이미지 업로드 주소 발급. 필드는 feature/chat-attachments에서 생긴다
	CHAT_ATTACHMENT_UPLOAD("createChatAttachmentUpload", "chat-attachment"),
	CHAT_MESSAGE_EDIT("editChatMessage", "chat-message-edit"),
	CHAT_MESSAGE_DELETE("deleteChatMessage", "chat-message-delete"),
	POST_UPDATE("updatePost", "post-update"),
	POST_DELETE("deletePost", "post-delete"),
	COMMENT_UPDATE("updateComment", "comment-update"),
	COMMENT_DELETE("deleteComment", "comment-delete"),
	// 아이디 초대 (2026-12-14 사용자 결정, 팀원 누구나 초대)
	TEAM_INVITE("inviteToTeam", "team-invite"),
	// 팀 이미지 업로드 주소 발급 (2026-12-27 사용자 결정)
	TEAM_IMAGE_UPLOAD("createTeamImageUpload", "team-image-upload"),
	// 검색어가 있는 글 목록 조회 (2026-12-26 사용자 결정)
	POST_SEARCH("posts", "post-search");

	private static final Map<String, WriteKind> BY_FIELD = Arrays.stream(values())
			.filter(kind -> kind != POST_SEARCH)
			.collect(Collectors.toUnmodifiableMap(WriteKind::fieldName, Function.identity()));

	private final String fieldName;
	private final String keyName;

	WriteKind(String fieldName, String keyName) {
		this.fieldName = fieldName;
		this.keyName = keyName;
	}

	public String fieldName() {
		return fieldName;
	}

	public String keyName() {
		return keyName;
	}

	// Mutation 루트 필드 이름으로 찾는다. 제한 대상이 아니면 null
	public static WriteKind ofField(String fieldName) {
		return BY_FIELD.get(fieldName);
	}

}
