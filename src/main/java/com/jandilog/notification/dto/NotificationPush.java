package com.jandilog.notification.dto;

// /user/queue/notifications 로 보내는 새 알림과 안 읽은 알림 수
public record NotificationPush(NotificationResponse notification, long unreadCount) {
}
