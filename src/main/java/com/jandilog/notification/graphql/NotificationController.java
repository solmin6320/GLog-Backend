package com.jandilog.notification.graphql;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.BatchMapping;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;

import com.jandilog.chat.realtime.ChatRealtimePublisher;
import com.jandilog.common.pagination.CursorPage;
import com.jandilog.common.security.AuthenticatedMember;
import com.jandilog.notification.dto.NotificationPush;
import com.jandilog.notification.dto.NotificationResponse;
import com.jandilog.notification.service.NotificationService;
import com.jandilog.post.dto.BoardAuthor;
import com.jandilog.post.service.BoardAuthorService;

// 사이트 안 알림 목록·안 읽은 수·읽음 (기능명세서 12장)
@Controller
public class NotificationController {

	private final NotificationService notificationService;
	private final BoardAuthorService authorService;
	private final ChatRealtimePublisher publisher;

	public NotificationController(NotificationService notificationService, BoardAuthorService authorService,
			ChatRealtimePublisher publisher) {
		this.notificationService = notificationService;
		this.authorService = authorService;
		this.publisher = publisher;
	}

	@QueryMapping
	@PreAuthorize("hasRole('MEMBER')")
	public CursorPage<NotificationResponse> myNotifications(@AuthenticationPrincipal AuthenticatedMember member,
			@Argument String after) {
		return notificationService.findPage(member.id(), after);
	}

	@QueryMapping
	@PreAuthorize("hasRole('MEMBER')")
	public long unreadNotificationCount(@AuthenticationPrincipal AuthenticatedMember member) {
		return notificationService.unreadCount(member.id());
	}

	@MutationMapping
	@PreAuthorize("hasRole('MEMBER')")
	public long markNotificationsRead(@AuthenticationPrincipal AuthenticatedMember member,
			@Argument List<String> ids) {
		return pushUnread(member.id(), notificationService.markRead(member.id(), ids));
	}

	@MutationMapping
	@PreAuthorize("hasRole('MEMBER')")
	public long markChatThreadRead(@AuthenticationPrincipal AuthenticatedMember member, @Argument String messageId,
			@Argument String replyId) {
		return pushUnread(member.id(), notificationService.markThreadRead(member.id(), messageId, replyId));
	}

	@MutationMapping
	@PreAuthorize("hasRole('MEMBER')")
	public long markAllNotificationsRead(@AuthenticationPrincipal AuthenticatedMember member) {
		return pushUnread(member.id(), notificationService.markAllRead(member.id()));
	}

	// 남은 안 읽은 수를 돌려주고, 바뀐 알림이 있으면 그 회원의 다른 화면에도 보낸다
	private long pushUnread(long memberId, long changed) {
		long unread = notificationService.unreadCount(memberId);
		if (changed > 0) {
			publisher.toUser(memberId, new NotificationPush(null, unread));
		}
		return unread;
	}

	@BatchMapping(typeName = "Notification")
	public Map<NotificationResponse, BoardAuthor> actor(List<NotificationResponse> notifications) {
		Map<Long, BoardAuthor> authors = authorService.findByIds(notifications.stream()
				.map(NotificationResponse::actorId).filter(Objects::nonNull).distinct().toList());
		Map<NotificationResponse, BoardAuthor> result = new LinkedHashMap<>();
		for (NotificationResponse notification : notifications) {
			BoardAuthor author = notification.actorId() == null ? null : authors.get(notification.actorId());
			result.put(notification, author);
		}
		return result;
	}

}
