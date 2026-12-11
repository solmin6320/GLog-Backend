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

import com.jandilog.common.pagination.CursorPage;
import com.jandilog.common.security.AuthenticatedMember;
import com.jandilog.notification.dto.NotificationResponse;
import com.jandilog.notification.service.NotificationService;
import com.jandilog.post.dto.BoardAuthor;
import com.jandilog.post.service.BoardAuthorService;

// 사이트 안 알림 목록·안 읽은 수·읽음 (기능명세서 12장)
@Controller
public class NotificationController {

	private final NotificationService notificationService;
	private final BoardAuthorService authorService;

	public NotificationController(NotificationService notificationService, BoardAuthorService authorService) {
		this.notificationService = notificationService;
		this.authorService = authorService;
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
		return notificationService.markRead(member.id(), ids);
	}

	@MutationMapping
	@PreAuthorize("hasRole('MEMBER')")
	public long markAllNotificationsRead(@AuthenticationPrincipal AuthenticatedMember member) {
		return notificationService.markAllRead(member.id());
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
