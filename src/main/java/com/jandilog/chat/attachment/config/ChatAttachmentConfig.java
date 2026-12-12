package com.jandilog.chat.attachment.config;

import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.jandilog.chat.attachment.storage.ChatObjectStorage;
import com.jandilog.chat.attachment.storage.DisabledChatObjectStorage;
import com.jandilog.chat.attachment.storage.S3ChatObjectStorage;

import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

// 채팅 첨부 저장소. 버킷이 없으면 꺼진 저장소를 쓴다(앱 기동·기존 채팅은 그대로)
@Configuration
@EnableConfigurationProperties(ChatAttachmentProperties.class)
public class ChatAttachmentConfig {

	static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
	static final Duration SOCKET_TIMEOUT = Duration.ofSeconds(5);
	static final Duration API_CALL_ATTEMPT_TIMEOUT = Duration.ofSeconds(5);
	static final Duration API_CALL_TIMEOUT = Duration.ofSeconds(10);

	private static final Logger log = LoggerFactory.getLogger(ChatAttachmentConfig.class);

	// 자격 증명은 SDK 기본 체인. 클라이언트 생성 때는 자격 증명을 읽지 않는다
	@Bean
	public ChatObjectStorage chatObjectStorage(ChatAttachmentProperties properties) {
		if (!properties.enabled()) {
			log.info("CHAT_S3_BUCKET이 없어 채팅 이미지 첨부를 끕니다.");
			return new DisabledChatObjectStorage();
		}
		Region region = Region.of(properties.region());
		DefaultCredentialsProvider credentials = DefaultCredentialsProvider.builder().build();
		S3Presigner presigner = S3Presigner.builder().region(region).credentialsProvider(credentials).build();
		log.info("채팅 이미지 첨부를 켭니다. (region={})", properties.region());
		return new S3ChatObjectStorage(s3Client(region, credentials), presigner, properties.bucket());
	}

	// S3 장애 때 요청 스레드가 오래 묶이지 않게 연결 3초, 시도 5초, 호출 10초(재시도 포함)로 끊는다 (보안 검토 L-2)
	static S3Client s3Client(Region region, AwsCredentialsProvider credentials) {
		return S3Client.builder().region(region).credentialsProvider(credentials)
				.httpClientBuilder(UrlConnectionHttpClient.builder().connectionTimeout(CONNECT_TIMEOUT)
						.socketTimeout(SOCKET_TIMEOUT))
				.overrideConfiguration(c -> c.apiCallTimeout(API_CALL_TIMEOUT)
						.apiCallAttemptTimeout(API_CALL_ATTEMPT_TIMEOUT))
				.build();
	}

}
