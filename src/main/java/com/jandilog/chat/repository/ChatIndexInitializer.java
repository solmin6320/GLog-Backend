package com.jandilog.chat.repository;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.index.PartialIndexFilter;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.stereotype.Component;

import com.jandilog.chat.attachment.domain.ChatAttachment;
import com.jandilog.chat.domain.ChatMessage;

// 기동할 때 chat_messages·chat_attachments 인덱스를 만든다 (DB명세서 3-3). 같은 정의는 다시 만들어도 변화가 없다
@Component
public class ChatIndexInitializer implements ApplicationRunner {

	private static final Logger log = LoggerFactory.getLogger(ChatIndexInitializer.class);

	private final MongoTemplate mongo;

	public ChatIndexInitializer(MongoTemplate mongo) {
		this.mongo = mongo;
	}

	@Override
	public void run(ApplicationArguments args) {
		List<Index> indexes = List.of(
				// 채널 목록(최상위, 최신순 커서)·안 읽은 수
				new Index().on("channelId", Sort.Direction.ASC).on("parentId", Sort.Direction.ASC)
						.on("_id", Sort.Direction.DESC).named("chat_channelId_parentId_id"),
				// 스레드 답글 목록
				new Index().on("parentId", Sort.Direction.ASC).on("_id", Sort.Direction.ASC)
						.named("chat_parentId_id"),
				// 같은 메시지를 두 번 저장하지 않게 막는다. clientId가 있는 메시지만
				new Index().on("authorId", Sort.Direction.ASC).on("clientId", Sort.Direction.ASC).unique()
						.partial(PartialIndexFilter.of(Criteria.where("clientId").exists(true)))
						.named("chat_authorId_clientId"));
		for (Index index : indexes) {
			try {
				mongo.indexOps(ChatMessage.class).createIndex(index);
			} catch (RuntimeException e) {
				log.error("MongoDB 인덱스를 만들지 못했어요. (collection=chat_messages)", e);
			}
		}
		List<Index> attachmentIndexes = List.of(
				// 회원별 붙이지 않은 업로드 수
				new Index().on("uploaderId", Sort.Direction.ASC).on("status", Sort.Direction.ASC)
						.named("chat_attachment_uploader_status"),
				// 메시지 삭제 때 그 메시지의 첨부
				new Index().on("messageId", Sort.Direction.ASC).named("chat_attachment_messageId"),
				// 정리: 상태별·만든 시각
				new Index().on("status", Sort.Direction.ASC).on("createdAt", Sort.Direction.ASC)
						.named("chat_attachment_status_createdAt"),
				// 채널·팀 삭제
				new Index().on("channelId", Sort.Direction.ASC).named("chat_attachment_channelId"),
				new Index().on("teamId", Sort.Direction.ASC).named("chat_attachment_teamId"));
		for (Index index : attachmentIndexes) {
			try {
				mongo.indexOps(ChatAttachment.class).createIndex(index);
			} catch (RuntimeException e) {
				log.error("MongoDB 인덱스를 만들지 못했어요. (collection=chat_attachments)", e);
			}
		}
	}

}
