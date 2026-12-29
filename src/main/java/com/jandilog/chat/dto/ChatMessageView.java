package com.jandilog.chat.dto;

import java.util.List;

import com.jandilog.chat.attachment.dto.ChatAttachmentView;
import com.jandilog.chat.domain.ChatBot;
import com.jandilog.team.dto.TeamPersonResponse;

// GraphQL ChatMessage 타입이자 웹소켓으로 내보내는 메시지. 시각은 KST ISO-8601.
// 삭제 표시 자리(답글이 남은 삭제 메시지)는 author·bot·mentions·attachments를 비우고 content는 빈 문자열
public record ChatMessageView(
		String id,
		String channelId,
		String parentId,
		TeamPersonResponse author,
		ChatBot bot,
		String content,
		List<TeamPersonResponse> mentions,
		boolean mentionAll,
		int replyCount,
		String lastReplyAt,
		String createdAt,
		String editedAt,
		boolean deleted,
		List<ChatAttachmentView> attachments,
		String clientId) {
}
