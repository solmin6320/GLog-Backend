package com.jandilog.chat.attachment.support;

import java.time.Duration;
import java.util.List;
import java.util.Set;

import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import com.jandilog.chat.attachment.domain.ChatAttachment;
import com.jandilog.chat.attachment.dto.ChatAttachmentUploadView;
import com.jandilog.chat.attachment.service.ChatAttachmentPurger;
import com.jandilog.chat.attachment.service.ChatAttachmentService;
import com.jandilog.chat.attachment.service.ChatUploadQuota;
import com.jandilog.chat.dto.ChatMessageView;
import com.jandilog.chat.support.ChatIntegrationTest;

// 채팅 첨부 통합 테스트 바탕. 메모리 저장소를 쓰고, 발급 → 업로드 흉내 → 보내기 도우미를 둔다
@Import(ChatAttachmentTestConfig.class)
public abstract class ChatAttachmentIntegrationTest extends ChatIntegrationTest {

	@Autowired
	protected InMemoryChatObjectStorage storage;
	@Autowired
	protected ChatAttachmentService attachmentService;
	@Autowired
	protected ChatAttachmentPurger purger;
	@Autowired
	protected ChatUploadQuota quota;

	@BeforeEach
	protected void resetStorage() {
		storage.reset();
	}

	@AfterEach
	protected void clearUploadQuota() {
		Set<String> keys = redis.keys("chatupload:*");
		if (keys != null && !keys.isEmpty()) {
			redis.delete(keys);
		}
	}

	// 그 회원이 하루 총량에 잡은 바이트(날짜 키 합계)
	protected long quotaUsed(long memberId) {
		long total = 0;
		for (String key : redis.keys("chatupload:" + memberId + ":*")) {
			total += Long.parseLong(redis.opsForValue().get(key));
		}
		return total;
	}

	// 업로드 주소를 받고 그 키에 파일을 올린다. 첨부 id
	protected String uploaded(long memberId, long channelId, String contentType, byte[] bytes) {
		ChatAttachmentUploadView upload = attachmentService.createUpload(memberId, channelId, contentType,
				bytes.length);
		storage.put(record(upload.attachmentId()).getKey(), bytes, contentType);
		return upload.attachmentId();
	}

	// 브라우저가 알려 준 형식과 이름으로 파일을 올린다. 저장 형식은 늘 application/octet-stream
	protected String uploadedFile(long memberId, long channelId, String fileName, byte[] bytes) {
		ChatAttachmentUploadView upload = attachmentService.createUpload(memberId, channelId, "application/pdf",
				bytes.length, fileName);
		storage.put(record(upload.attachmentId()).getKey(), bytes, ChatAttachmentService.FILE_CONTENT_TYPE);
		return upload.attachmentId();
	}

	protected String uploadedPng(long memberId, long channelId) {
		return uploaded(memberId, channelId, "image/png", ChatImages.png(1024));
	}

	protected ChatMessageView sendWith(long senderId, long channelId, String content, List<String> attachmentIds) {
		return messageService.send(senderId, channelId, content, null, attachmentIds);
	}

	protected ChatAttachment record(String attachmentId) {
		return mongo.findById(new ObjectId(attachmentId), ChatAttachment.class);
	}

	// 뒤로 넘긴 S3 삭제가 끝날 때까지 기다린다
	protected void awaitPurge() {
		try {
			purger.awaitIdle(Duration.ofSeconds(10));
		} catch (Exception e) {
			throw new IllegalStateException("S3 삭제 대기 실패", e);
		}
	}

}
