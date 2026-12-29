package com.jandilog.notification.dto;

// /user/queue/notifications 로 보내는 새 알림과 안 읽은 알림 수. 채널이나 스레드를 읽어 수만 바뀌었으면 notification은 null
public record NotificationPush(NotificationResponse notification, long unreadCount) {
}
