package com.jandilog.notification.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.jandilog.chat.service.ChatMessageCreatedEvent;
import com.jandilog.notification.domain.NotificationType;

// 알림 받는 사람과 종류: 우선순위·중복·끈 채널·멘션·스레드 참여자 (기능명세서 12장 구현 결정, DB명세서 3-4)
class NotificationTargetsTest {

	private static final long AUTHOR = 1;
	private static final List<Long> MEMBERS = List.of(1L, 2L, 3L, 4L);

	private static ChatMessageCreatedEvent message(Set<Long> mentions, boolean all) {
		return new ChatMessageCreatedEvent(10, 20, "a".repeat(24), null, AUTHOR, false, "본문", mentions, all, Set.of(), null);
	}

	private static ChatMessageCreatedEvent reply(Set<Long> mentions, boolean all, Set<Long> participants) {
		return new ChatMessageCreatedEvent(10, 20, "a".repeat(24), "b".repeat(24), AUTHOR, false, "답글", mentions, all,
				participants, null);
	}

	private static ChatMessageCreatedEvent bot(Set<Long> mentions, boolean all) {
		return new ChatMessageCreatedEvent(10, 20, "a".repeat(24), null, null, true, "봇", mentions, all, Set.of(), null);
	}

	@Test
	void 최상위_메시지는_보낸_사람을_뺀_팀원_모두에게_채널_알림() {
		Map<Long, NotificationType> targets = NotificationTargets.decide(message(Set.of(), false), MEMBERS, Set.of());

		assertThat(targets).containsExactly(entry(2L, NotificationType.CHANNEL_MESSAGE),
				entry(3L, NotificationType.CHANNEL_MESSAGE), entry(4L, NotificationType.CHANNEL_MESSAGE));
	}

	@Test
	void 알림을_끈_사람은_채널_알림을_받지_않는다() {
		Map<Long, NotificationType> targets = NotificationTargets.decide(message(Set.of(), false), MEMBERS, Set.of(3L));

		assertThat(targets).containsOnlyKeys(2L, 4L);
	}

	@Test
	void 멘션은_끈_채널이어도_받고_한_사람에게_하나만_MENTION() {
		Map<Long, NotificationType> targets = NotificationTargets.decide(message(Set.of(3L), false), MEMBERS,
				Set.of(3L, 4L));

		assertThat(targets).containsExactly(entry(2L, NotificationType.CHANNEL_MESSAGE),
				entry(3L, NotificationType.MENTION));
	}

	@Test
	void 전체_멘션은_끈_사람까지_모두_MENTION이고_보낸_사람은_빠진다() {
		Map<Long, NotificationType> targets = NotificationTargets.decide(message(Set.of(), true), MEMBERS,
				Set.of(2L));

		assertThat(targets).containsExactly(entry(2L, NotificationType.MENTION), entry(3L, NotificationType.MENTION),
				entry(4L, NotificationType.MENTION));
	}

	@Test
	void 보낸_사람이_자기를_멘션해도_받지_않는다() {
		Map<Long, NotificationType> targets = NotificationTargets.decide(message(Set.of(AUTHOR), false), MEMBERS,
				Set.of());

		assertThat(targets).doesNotContainKey(AUTHOR);
	}

	@Test
	void 지금_팀원이_아닌_멘션_대상은_받지_않는다() {
		Map<Long, NotificationType> targets = NotificationTargets.decide(message(Set.of(99L), false), MEMBERS,
				Set.of());

		assertThat(targets).doesNotContainKey(99L);
	}

	@Test
	void 답글은_스레드_참여자만_THREAD_REPLY로_받고_채널_알림은_없다() {
		Map<Long, NotificationType> targets = NotificationTargets.decide(reply(Set.of(), false, Set.of(2L, 3L)),
				MEMBERS, Set.of());

		assertThat(targets).containsExactly(entry(2L, NotificationType.THREAD_REPLY),
				entry(3L, NotificationType.THREAD_REPLY));
	}

	@Test
	void 답글_알림도_끈_채널이면_오지_않는다() {
		Map<Long, NotificationType> targets = NotificationTargets.decide(reply(Set.of(), false, Set.of(2L, 3L)),
				MEMBERS, Set.of(3L));

		assertThat(targets).containsOnlyKeys(2L);
	}

	@Test
	void 답글에서_멘션이_스레드_알림보다_앞선다() {
		Map<Long, NotificationType> targets = NotificationTargets.decide(reply(Set.of(2L, 4L), false, Set.of(2L, 3L)),
				MEMBERS, Set.of(4L));

		assertThat(targets).containsExactly(entry(2L, NotificationType.MENTION),
				entry(3L, NotificationType.THREAD_REPLY), entry(4L, NotificationType.MENTION));
	}

	@Test
	void 봇_메시지는_팀원_모두에게_BOT이고_끈_사람은_빠진다() {
		Map<Long, NotificationType> targets = NotificationTargets.decide(bot(Set.of(), false), MEMBERS, Set.of(4L));

		assertThat(targets).containsExactly(entry(1L, NotificationType.BOT), entry(2L, NotificationType.BOT),
				entry(3L, NotificationType.BOT));
	}

	@Test
	void 봇_메시지의_멘션은_무시한다() {
		Map<Long, NotificationType> targets = NotificationTargets.decide(bot(Set.of(4L), true), MEMBERS, Set.of(4L));

		assertThat(targets).doesNotContainKey(4L);
		assertThat(targets.values()).containsOnly(NotificationType.BOT);
	}

}
