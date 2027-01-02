package com.jandilog.notification.domain;

import java.time.Instant;

import org.bson.types.ObjectId;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

// MongoDB notifications 문서 (DB명세서 3-4). createdAt 기준 30일 뒤 TTL 인덱스로 지워진다.
// 팀장이 됐어요(TEAM_LEADER_ASSIGNED)는 채널·메시지 없이 팀만 담는다 (2026-12-14)
@Document("notifications")
public class Notification {

	@Id
	private ObjectId id;

	private long memberId;

	private NotificationType type;

	private long teamId;

	private Long channelId;

	private ObjectId messageId;

	private ObjectId parentId;

	private Long actorId;

	private String preview;

	// 리뷰 알림의 PR 주소와 저장한 PR의 id. 다른 알림은 null
	private String url;

	private Long pullRequestId;

	private Instant createdAt;

	private Instant readAt;

	protected Notification() {
	}

	public static Notification create(long memberId, NotificationType type, long teamId, Long channelId,
			ObjectId messageId, ObjectId parentId, Long actorId, String preview, Instant now) {
		Notification notification = new Notification();
		notification.id = new ObjectId();
		notification.memberId = memberId;
		notification.type = type;
		notification.teamId = teamId;
		notification.channelId = channelId;
		notification.messageId = messageId;
		notification.parentId = parentId;
		notification.actorId = actorId;
		notification.preview = preview;
		notification.createdAt = now;
		return notification;
	}

	// 팀장이 된 회원에게 보내는 알림. preview에 문구를 담는다
	public static Notification teamLeaderAssigned(long memberId, long teamId, String preview, Instant now) {
		return create(memberId, NotificationType.TEAM_LEADER_ASSIGNED, teamId, null, null, null, null, preview, now);
	}

	// 리뷰 알림. 채널 · 메시지 · 보낸 사람 없이 PR만 가리킨다
	public static Notification review(NotificationType type, long memberId, long teamId, long pullRequestId,
			String url, String preview, Instant now) {
		Notification notification = create(memberId, type, teamId, null, null, null, null, preview, now);
		notification.pullRequestId = pullRequestId;
		notification.url = url;
		return notification;
	}

	public void markRead(Instant now) {
		this.readAt = now;
	}

	public ObjectId getId() {
		return id;
	}

	public long getMemberId() {
		return memberId;
	}

	public NotificationType getType() {
		return type;
	}

	public long getTeamId() {
		return teamId;
	}

	public Long getChannelId() {
		return channelId;
	}

	public ObjectId getMessageId() {
		return messageId;
	}

	public ObjectId getParentId() {
		return parentId;
	}

	public Long getActorId() {
		return actorId;
	}

	public String getPreview() {
		return preview;
	}

	public String getUrl() {
		return url;
	}

	public Long getPullRequestId() {
		return pullRequestId;
	}

	public Instant getCreatedAt() {
		return createdAt;
	}

	public Instant getReadAt() {
		return readAt;
	}

}
