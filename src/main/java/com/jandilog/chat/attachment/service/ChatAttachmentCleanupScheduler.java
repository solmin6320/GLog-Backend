package com.jandilog.chat.attachment.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

// 매일 04:30(KST) 채팅 첨부 정리. 06:00 잔디 갱신·07:00 판정 시간대를 피한다
@Component
public class ChatAttachmentCleanupScheduler {

	private static final Logger log = LoggerFactory.getLogger(ChatAttachmentCleanupScheduler.class);

	private final ChatAttachmentPurger purger;

	public ChatAttachmentCleanupScheduler(ChatAttachmentPurger purger) {
		this.purger = purger;
	}

	@Scheduled(cron = "${jandilog.chat-attachment.cleanup-cron:0 30 4 * * *}", zone = "Asia/Seoul")
	public void cleanup() {
		try {
			purger.cleanup();
		} catch (RuntimeException e) {
			log.error("채팅 첨부 정리에 실패했어요. 다음 정리 때 다시 해요.", e);
		}
	}

}
