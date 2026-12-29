package com.jandilog.chat.attachment;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.jandilog.chat.attachment.service.ChatAttachmentService;
import com.jandilog.chat.attachment.storage.ChatObjectStorage;
import com.jandilog.chat.attachment.storage.DisabledChatObjectStorage;
import com.jandilog.chat.dto.ChatMessageView;
import com.jandilog.chat.support.ChatIntegrationTest;
import com.jandilog.common.exception.ErrorCode;

// CHAT_S3_BUCKET이 없는 기본 설정: 첨부만 꺼지고(CHAT_ATTACHMENT_UNAVAILABLE) 앱 기동과 기존 채팅은 그대로 동작한다
class ChatAttachmentDisabledIntegrationTest extends ChatIntegrationTest {

	private static final String CREATE_UPLOAD = """
			mutation($channelId: ID!) {
			  createChatAttachmentUpload(channelId: $channelId, contentType: "image/png", size: 10) { attachmentId }
			}""";

	@Autowired
	private ChatObjectStorage storage;
	@Autowired
	private ChatAttachmentService attachmentService;

	@Test
	void 버킷이_없으면_꺼진_저장소를_쓴다() {
		assertThat(storage).isInstanceOf(DisabledChatObjectStorage.class);
		assertThat(storage.enabled()).isFalse();
	}

	@Test
	void 발급과_첨부_보내기는_UNAVAILABLE이고_글만_보내기와_삭제는_그대로다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);

		assertApiError(() -> attachmentService.createUpload(leader, general, "image/png", 10),
				ErrorCode.CHAT_ATTACHMENT_UNAVAILABLE);
		assertGraphQlError(gql(leader, CREATE_UPLOAD, Map.of("channelId", Long.toString(general))),
				ErrorCode.CHAT_ATTACHMENT_UNAVAILABLE);
		assertApiError(() -> messageService.send(leader, general, "사진", null, List.of(new ObjectId().toHexString())),
				ErrorCode.CHAT_ATTACHMENT_UNAVAILABLE);

		ChatMessageView sent = send(leader, general, "글만");
		assertThat(sent.attachments()).isEmpty();
		assertThat(messageQueryService.messages(leader, general, null).items().get(0).attachments()).isEmpty();
		messageService.delete(leader, sent.id());
		long other = Long.parseLong(channelService.create(leader, team.id(), "다른").id());
		channelService.delete(leader, other);
		assertThat(messageQueryService.messages(leader, general, null).items()).isEmpty();
	}

	@Test
	void 권한과_입력_검사는_꺼져_있어도_먼저_본다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);

		assertApiError(() -> attachmentService.createUpload(member(), general, "image/png", 10), ErrorCode.FORBIDDEN);
		assertApiError(() -> attachmentService.createUpload(leader, general, "image/bmp", 10),
				ErrorCode.INVALID_INPUT);
	}

}
