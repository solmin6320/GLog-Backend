package com.jandilog.chat.attachment.support;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

// 첨부 통합 테스트는 실제 S3 대신 메모리 저장소를 쓴다
@TestConfiguration(proxyBeanMethods = false)
public class ChatAttachmentTestConfig {

	@Bean
	@Primary
	InMemoryChatObjectStorage inMemoryChatObjectStorage() {
		return new InMemoryChatObjectStorage();
	}

}
