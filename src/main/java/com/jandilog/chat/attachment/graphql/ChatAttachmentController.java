package com.jandilog.chat.attachment.graphql;

import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;

import com.jandilog.chat.attachment.dto.ChatAttachmentUploadView;
import com.jandilog.chat.attachment.service.ChatAttachmentService;
import com.jandilog.common.security.AuthenticatedMember;
import com.jandilog.common.validation.InputRules;

// 채팅 사진·파일 첨부 업로드 주소 발급 (기능명세서 12장 '첨부'). 권한 검사는 메시지 보내기와 같다
@Controller
public class ChatAttachmentController {

	private final ChatAttachmentService attachmentService;

	public ChatAttachmentController(ChatAttachmentService attachmentService) {
		this.attachmentService = attachmentService;
	}

	@MutationMapping
	@PreAuthorize("hasRole('MEMBER')")
	public ChatAttachmentUploadView createChatAttachmentUpload(@AuthenticationPrincipal AuthenticatedMember member,
			@Argument String channelId, @Argument String contentType, @Argument int size,
			@Argument String fileName) {
		return attachmentService.createUpload(member.id(), InputRules.id(channelId), contentType, size, fileName);
	}

}
