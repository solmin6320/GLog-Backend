package com.jandilog.notification.repository;

import java.time.Duration;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.index.IndexDefinition;
import org.springframework.stereotype.Component;

import com.jandilog.notification.domain.Notification;

// 기동할 때 notifications 인덱스를 만든다 (DB명세서 3-4). 같은 정의는 다시 만들어도 변화가 없다
@Component
public class NotificationIndexInitializer implements ApplicationRunner {

	// 30일 뒤 자동 삭제 (2026-12-10 사용자 결정)
	static final Duration TTL = Duration.ofDays(30);

	private static final Logger log = LoggerFactory.getLogger(NotificationIndexInitializer.class);

	private final MongoTemplate mongo;

	public NotificationIndexInitializer(MongoTemplate mongo) {
		this.mongo = mongo;
	}

	@Override
	public void run(ApplicationArguments args) {
		List<IndexDefinition> definitions = List.of(
				new Index().on("memberId", Sort.Direction.ASC).on("_id", Sort.Direction.DESC)
						.named("notifications_memberId_id"),
				new Index().on("memberId", Sort.Direction.ASC).on("readAt", Sort.Direction.ASC)
						.named("notifications_memberId_readAt"),
				new Index().on("createdAt", Sort.Direction.ASC).expire(TTL).named("notifications_createdAt_ttl"),
				// 메시지 수정·삭제 때 그 메시지의 알림 preview를 바꾼다 (A-03)
				new Index().on("messageId", Sort.Direction.ASC).named("notifications_messageId"));
		// 인덱스 하나가 실패해도 나머지는 계속 만들고, 앱 기동은 막지 않는다
		for (IndexDefinition definition : definitions) {
			try {
				mongo.indexOps(Notification.class).createIndex(definition);
			} catch (RuntimeException e) {
				log.error("MongoDB 인덱스를 만들지 못했어요. (collection=notifications)", e);
			}
		}
	}

}
