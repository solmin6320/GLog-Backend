package com.jandilog.chat.attachment.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import com.jandilog.team.service.TeamDeletedEvent;

// 팀 삭제가 커밋되면 그 팀의 채팅 첨부를 삭제 대상으로 바꾸고 S3 접두사를 뒤에서 지운다. 메시지는 남긴다
@Component
public class ChatAttachmentTeamListener {

	private static final Logger log = LoggerFactory.getLogger(ChatAttachmentTeamListener.class);

	private final ChatAttachmentService attachmentService;

	public ChatAttachmentTeamListener(ChatAttachmentService attachmentService) {
		this.attachmentService = attachmentService;
	}

	@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
	public void onTeamDeleted(TeamDeletedEvent event) {
		try {
			attachmentService.onTeamDeleted(event.teamId());
		} catch (RuntimeException e) {
			log.error("삭제된 팀의 채팅 첨부를 정리하지 못했어요. 정리 작업이 다시 지워요. (teamId={})", event.teamId(), e);
		}
	}

}
