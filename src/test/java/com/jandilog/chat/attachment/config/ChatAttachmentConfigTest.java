package com.jandilog.chat.attachment.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import com.jandilog.chat.attachment.storage.ChatObjectStorage;
import com.jandilog.chat.attachment.storage.DisabledChatObjectStorage;
import com.jandilog.chat.attachment.storage.S3ChatObjectStorage;
import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;

// 버킷 설정에 따라 첨부 저장소를 켜고 끈다. 네트워크·자격 증명 없이 만든다
class ChatAttachmentConfigTest {

	private final ChatAttachmentConfig config = new ChatAttachmentConfig();

	@Test
	void 버킷이_비었으면_첨부가_꺼지고_리전은_서울이_기본이다() {
		for (String bucket : new String[] { null, "", "   " }) {
			ChatAttachmentProperties properties = new ChatAttachmentProperties(bucket, null);
			assertThat(properties.enabled()).isFalse();
			assertThat(properties.region()).isEqualTo("ap-northeast-2");
			assertThat(config.chatObjectStorage(properties)).isInstanceOf(DisabledChatObjectStorage.class);
		}
		assertThat(new ChatAttachmentProperties("b", " ").region()).isEqualTo("ap-northeast-2");
	}

	@Test
	void 버킷이_있으면_S3_저장소를_만든다() throws Exception {
		ChatAttachmentProperties properties = new ChatAttachmentProperties(" chat-bucket ", "ap-northeast-2");
		assertThat(properties.bucket()).isEqualTo("chat-bucket");

		ChatObjectStorage storage = config.chatObjectStorage(properties);

		assertThat(storage).isInstanceOf(S3ChatObjectStorage.class);
		assertThat(storage.enabled()).isTrue();
		((AutoCloseable) storage).close();
	}

	@Test
	void 꺼진_저장소는_모든_호출을_CHAT_ATTACHMENT_UNAVAILABLE로_거부한다() {
		DisabledChatObjectStorage storage = new DisabledChatObjectStorage();

		assertUnavailable(() -> storage.presignUpload("k", "image/png", 1, Duration.ofMinutes(5)));
		assertUnavailable(() -> storage.presignDownload("k", Duration.ofHours(1)));
		assertUnavailable(() -> storage.head("k"));
		assertUnavailable(() -> storage.readHead("k", 16));
		assertUnavailable(() -> storage.delete("k"));
		assertUnavailable(() -> storage.deletePrefix("chat/"));
	}

	private static void assertUnavailable(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
		assertThatThrownBy(call).isInstanceOf(ApiException.class)
				.satisfies(e -> assertThat(((ApiException) e).getErrorCode())
						.isEqualTo(ErrorCode.CHAT_ATTACHMENT_UNAVAILABLE));
	}

}
