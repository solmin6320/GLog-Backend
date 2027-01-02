package com.jandilog.notification.service;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import com.jandilog.chat.github.pull.service.ReviewNoticeEvent;
import com.jandilog.chat.realtime.ChatRealtimePublisher;
import com.jandilog.chat.service.ChatChannelDeletedEvent;
import com.jandilog.chat.service.ChatChannelReadEvent;
import com.jandilog.chat.service.ChatMessageCreatedEvent;
import com.jandilog.chat.service.ChatMessageDeletedEvent;
import com.jandilog.chat.service.ChatMessageEditedEvent;
import com.jandilog.notification.domain.Notification;
import com.jandilog.notification.dto.NotificationPush;

import jakarta.annotation.PreDestroy;

// 채팅 메시지가 저장되면 알림을 만들고 받는 사람마다 /user/queue/notifications 로 보낸다 (DB명세서 4-7).
// 보내기 요청과 떼어 스레드 하나·상한 있는 큐에서 처리한다 (A-02). 큐가 차면 버리고 warn을 남긴다.
// 메시지 수정·삭제와 채널 삭제의 preview 정리(A-03)도 같은 큐에 넣어, 아직 만들지 않은 알림보다 먼저 돌지 않게 한다
@Component
public class ChatNotificationListener {

	private static final Logger log = LoggerFactory.getLogger(ChatNotificationListener.class);

	static final int QUEUE_CAPACITY = 1000;
	static final Duration DROP_LOG_INTERVAL = Duration.ofMinutes(1);

	private final NotificationService notificationService;
	private final ChatRealtimePublisher publisher;
	private final AtomicLong dropped = new AtomicLong();
	private final AtomicLong lastDropLogNanos = new AtomicLong(System.nanoTime() - DROP_LOG_INTERVAL.toNanos());
	private final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
			new ArrayBlockingQueue<>(QUEUE_CAPACITY), runnable -> {
				Thread thread = new Thread(runnable, "chat-notification");
				thread.setDaemon(true);
				return thread;
			});

	public ChatNotificationListener(NotificationService notificationService, ChatRealtimePublisher publisher) {
		this.notificationService = notificationService;
		this.publisher = publisher;
	}

	// 트랜잭션 안에서 발행되면 커밋 뒤에, 밖이면 바로 큐에 넣는다
	@TransactionalEventListener(fallbackExecution = true)
	public void onChatMessageCreated(ChatMessageCreatedEvent event) {
		enqueue(() -> create(event), "알림 만들기", event.messageId());
	}

	@TransactionalEventListener(fallbackExecution = true)
	public void onChatMessageEdited(ChatMessageEditedEvent event) {
		enqueue(() -> notificationService.updatePreview(event.messageId(), event.preview()), "preview 수정",
				event.messageId());
	}

	@TransactionalEventListener(fallbackExecution = true)
	public void onChatMessageDeleted(ChatMessageDeletedEvent event) {
		enqueue(() -> notificationService.markMessageDeleted(event.messageId()), "preview 삭제 표시",
				event.messageId());
	}

	@TransactionalEventListener(fallbackExecution = true)
	public void onChatChannelDeleted(ChatChannelDeletedEvent event) {
		enqueue(() -> notificationService.markChannelDeleted(event.channelId()), "채널 preview 삭제 표시",
				"channel:" + event.channelId());
	}

	@TransactionalEventListener(fallbackExecution = true)
	public void onChatChannelRead(ChatChannelReadEvent event) {
		enqueue(() -> markChannelRead(event), "채널 알림 읽음", "channel:" + event.channelId());
	}

	@TransactionalEventListener(fallbackExecution = true)
	public void onReviewNotice(ReviewNoticeEvent event) {
		enqueue(() -> review(event), "리뷰 알림", "pullRequest:" + event.pullRequestId());
	}

	// 알림 실패가 메시지 보내기를 실패로 만들지 않게 기록만 한다
	private void enqueue(Runnable task, String what, String target) {
		try {
			executor.execute(() -> {
				try {
					task.run();
				} catch (RuntimeException e) {
					log.error("채팅 알림 처리 실패 ({}: {})", what, target, e);
				}
			});
		} catch (RejectedExecutionException e) {
			logDropped(what, target);
		}
	}

	// 큐가 찬 동안 로그가 넘치지 않게 1분에 한 번, 그동안 버린 건수를 모아 남긴다 (P-04)
	private void logDropped(String what, String target) {
		dropped.incrementAndGet();
		long now = System.nanoTime();
		long last = lastDropLogNanos.get();
		if (now - last >= DROP_LOG_INTERVAL.toNanos() && lastDropLogNanos.compareAndSet(last, now)) {
			log.warn("채팅 알림 큐가 차서 버렸어요 ({}건, 마지막 {}: {}, 대기 {}건)", dropped.getAndSet(0), what, target,
					executor.getQueue().size());
		}
	}

	private void create(ChatMessageCreatedEvent event) {
		Map<Long, NotificationPush> pushes = notificationService.toPushes(notificationService.createFor(event));
		pushes.forEach(this::push);
	}

	// 리뷰 알림을 만들어 보내거나, 끝난 리뷰 알림을 읽음으로 바꾸고 남은 수를 보낸다
	private void review(ReviewNoticeEvent event) {
		if (event.type() == null) {
			notificationService.markReviewDone(event.pullRequestId(), event.githubIds()).forEach(
					memberId -> push(memberId, new NotificationPush(null, notificationService.unreadCount(memberId))));
			return;
		}
		for (Notification created : notificationService.createReview(event.type(), event.teamId(),
				event.pullRequestId(), event.label(), event.url(), event.githubIds())) {
			push(created.getMemberId(), notificationService.toPush(created));
		}
	}

	private void push(long memberId, NotificationPush push) {
		try {
			publisher.toUser(memberId, push);
		} catch (RuntimeException e) {
			log.warn("알림을 실시간으로 보내지 못했어요. (memberId={})", memberId, e);
		}
	}

	// 바뀐 알림이 있을 때만 남은 안 읽은 수를 그 회원의 모든 화면에 보낸다
	private void markChannelRead(ChatChannelReadEvent event) {
		long changed = notificationService.markChannelRead(event.memberId(), event.channelId(), event.messageId());
		if (changed > 0) {
			publisher.toUser(event.memberId(),
					new NotificationPush(null, notificationService.unreadCount(event.memberId())));
		}
	}

	// 지금까지 넣은 작업이 끝날 때까지 기다린다(스레드 하나라 순서대로 돈다). 시간 안에 끝나면 true
	public boolean awaitIdle(Duration timeout) {
		try {
			Future<?> marker = executor.submit(() -> {
			});
			marker.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
			return true;
		} catch (RejectedExecutionException | ExecutionException | TimeoutException e) {
			return false;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		}
	}

	@PreDestroy
	public void stop() {
		executor.shutdown();
		try {
			if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
				executor.shutdownNow();
			}
		} catch (InterruptedException e) {
			executor.shutdownNow();
			Thread.currentThread().interrupt();
		}
	}

}
