package com.jandilog.chat.domain;

import java.time.Instant;
import java.util.List;

import org.bson.types.ObjectId;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

// MongoDB chat_messages 문서 (DB명세서 3-3). 스레드는 1단계(parentId는 최상위 메시지).
// 삭제는 deletedAt만 찍는다. replyCount·lastReplyAt은 최상위 메시지만 쓴다
@Document("chat_messages")
public class ChatMessage {

	@Id
	private ObjectId id;

	private long teamId;

	private long channelId;

	private ObjectId parentId;

	// 봇 메시지면 null
	private Long authorId;

	private ChatBot bot;

	private String content;

	private List<Long> mentions;

	private boolean mentionAll;

	private int replyCount;

	private Instant lastReplyAt;

	private Instant createdAt;

	private Instant editedAt;

	private Instant deletedAt;

	protected ChatMessage() {
	}

	public static ChatMessage byMember(ObjectId id, long teamId, long channelId, ObjectId parentId, long authorId,
			String content, List<Long> mentions, boolean mentionAll, Instant now) {
		ChatMessage message = base(id, teamId, channelId, parentId, content, now);
		message.authorId = authorId;
		message.mentions = List.copyOf(mentions);
		message.mentionAll = mentionAll;
		return message;
	}

	public static ChatMessage byBot(ObjectId id, long teamId, long channelId, ChatBot bot, String content,
			Instant now) {
		ChatMessage message = base(id, teamId, channelId, null, content, now);
		message.bot = bot;
		message.mentions = List.of();
		return message;
	}

	private static ChatMessage base(ObjectId id, long teamId, long channelId, ObjectId parentId, String content,
			Instant now) {
		ChatMessage message = new ChatMessage();
		message.id = id;
		message.teamId = teamId;
		message.channelId = channelId;
		message.parentId = parentId;
		message.content = content;
		message.createdAt = now;
		return message;
	}

	public boolean isDeleted() {
		return deletedAt != null;
	}

	public boolean isReply() {
		return parentId != null;
	}

	public boolean isBot() {
		return authorId == null;
	}

	public ObjectId getId() {
		return id;
	}

	public long getTeamId() {
		return teamId;
	}

	public long getChannelId() {
		return channelId;
	}

	public ObjectId getParentId() {
		return parentId;
	}

	public Long getAuthorId() {
		return authorId;
	}

	public ChatBot getBot() {
		return bot;
	}

	public String getContent() {
		return content;
	}

	public List<Long> getMentions() {
		return mentions == null ? List.of() : mentions;
	}

	public boolean isMentionAll() {
		return mentionAll;
	}

	public int getReplyCount() {
		return replyCount;
	}

	public Instant getLastReplyAt() {
		return lastReplyAt;
	}

	public Instant getCreatedAt() {
		return createdAt;
	}

	public Instant getEditedAt() {
		return editedAt;
	}

	public Instant getDeletedAt() {
		return deletedAt;
	}

}
