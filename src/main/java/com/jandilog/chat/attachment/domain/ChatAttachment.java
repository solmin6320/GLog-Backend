package com.jandilog.chat.attachment.domain;

import java.time.Instant;

import org.bson.types.ObjectId;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

// MongoDB chat_attachments 문서. 업로드 주소를 발급할 때 PENDING으로 만들고, 메시지에 붙이면 ATTACHED + messageId,
// 메시지·채널·팀을 지우거나 24시간 붙이지 않으면 DELETING. S3 객체를 지운 뒤 문서도 지운다
@Document("chat_attachments")
public class ChatAttachment {

	@Id
	private ObjectId id;

	private long uploaderId;

	private long teamId;

	private long channelId;

	// chat/{teamId}/{channelId}/{uuid}
	private String key;

	private String contentType;

	// 고친 원래 파일 이름. 이름 없이 올린 이미지는 없음
	private String name;

	private long size;

	private ChatAttachmentStatus status;

	private ObjectId messageId;

	private Instant createdAt;

	private Instant attachedAt;

	private Instant deletingAt;

	protected ChatAttachment() {
	}

	public static ChatAttachment pending(ObjectId id, long uploaderId, long teamId, long channelId, String key,
			String contentType, String name, long size, Instant now) {
		ChatAttachment attachment = new ChatAttachment();
		attachment.id = id;
		attachment.uploaderId = uploaderId;
		attachment.teamId = teamId;
		attachment.channelId = channelId;
		attachment.key = key;
		attachment.contentType = contentType;
		attachment.name = name;
		attachment.size = size;
		attachment.status = ChatAttachmentStatus.PENDING;
		attachment.createdAt = now;
		return attachment;
	}

	public ObjectId getId() {
		return id;
	}

	public long getUploaderId() {
		return uploaderId;
	}

	public long getTeamId() {
		return teamId;
	}

	public long getChannelId() {
		return channelId;
	}

	public String getKey() {
		return key;
	}

	public String getContentType() {
		return contentType;
	}

	public String getName() {
		return name;
	}

	public long getSize() {
		return size;
	}

	public ChatAttachmentStatus getStatus() {
		return status;
	}

	public ObjectId getMessageId() {
		return messageId;
	}

	public Instant getCreatedAt() {
		return createdAt;
	}

	public Instant getAttachedAt() {
		return attachedAt;
	}

	public Instant getDeletingAt() {
		return deletingAt;
	}

}
