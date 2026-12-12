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

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

// 버킷 설정에 따라 첨부 저장소를 켜고 끈다. 네트워크·자격 증명 없이 만든다
class ChatAttachmentConfigTest {

	private final ChatAttachmentConfig config = new ChatAttachmentConfig();

	@Test
	void 버킷이_비었으면_첨부가_꺼지고_리전은_서울이_기본이다() {
		for (String bucket : new String[] { null, "", "   " }) {
			ChatAttachmentProperties properties = new ChatAttachmentProperties(bucket, null, null);
			assertThat(properties.enabled()).isFalse();
			assertThat(properties.region()).isEqualTo("ap-northeast-2");
			assertThat(config.chatObjectStorage(properties)).isInstanceOf(DisabledChatObjectStorage.class);
		}
		assertThat(new ChatAttachmentProperties("b", " ", null).region()).isEqualTo("ap-northeast-2");
	}

	@Test
	void 버킷이_있으면_S3_저장소를_만든다() throws Exception {
		ChatAttachmentProperties properties = new ChatAttachmentProperties(" chat-bucket ", "ap-northeast-2", null);
		assertThat(properties.bucket()).isEqualTo("chat-bucket");

		ChatObjectStorage storage = config.chatObjectStorage(properties);

		assertThat(storage).isInstanceOf(S3ChatObjectStorage.class);
		assertThat(storage.enabled()).isTrue();
		((AutoCloseable) storage).close();
	}

	@Test
	void S3_클라이언트는_시도_5초와_호출_10초_제한을_둔다() {
		StaticCredentialsProvider fake = StaticCredentialsProvider
				.create(AwsBasicCredentials.create("AKIATESTONLY00000000", "test-only-secret-key-0000000000000000000000"));

		try (S3Client s3 = ChatAttachmentConfig.s3Client(Region.AP_NORTHEAST_2, fake)) {
			ClientOverrideConfiguration override = s3.serviceClientConfiguration().overrideConfiguration();
			assertThat(override.apiCallTimeout()).contains(Duration.ofSeconds(10));
			assertThat(override.apiCallAttemptTimeout()).contains(Duration.ofSeconds(5));
		}
		assertThat(ChatAttachmentConfig.CONNECT_TIMEOUT).hasSeconds(3);
	}

	@Test
	void 하루_업로드_총량은_기본_200MB이고_1_미만은_기동을_막는다() {
		assertThat(new ChatAttachmentProperties("", null, null).dailyBytesPerMember()).isEqualTo(200L * 1024 * 1024);
		assertThat(new ChatAttachmentProperties("", null, 5L).dailyBytesPerMember()).isEqualTo(5L);
		assertThatThrownBy(() -> new ChatAttachmentProperties("", null, 0L))
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 꺼진_저장소는_모든_호출을_CHAT_ATTACHMENT_UNAVAILABLE로_거부한다() {
		DisabledChatObjectStorage storage = new DisabledChatObjectStorage();

		assertUnavailable(() -> storage.presignUpload("k", "image/png", 1, Duration.ofMinutes(5)));
		assertUnavailable(() -> storage.presignDownload("k", "image/png", "inline", Duration.ofHours(1)));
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
