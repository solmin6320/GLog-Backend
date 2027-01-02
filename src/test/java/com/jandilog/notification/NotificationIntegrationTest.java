package com.jandilog.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.mongodb.core.index.IndexInfo;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import tools.jackson.databind.JsonNode;
import com.jandilog.chat.domain.ChatBot;
import com.jandilog.chat.domain.RepoNewsKind;
import com.jandilog.chat.realtime.ChatRealtimePublisher;
import com.jandilog.chat.service.ChatChannelService;
import com.jandilog.chat.service.ChatMessageService;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.notification.domain.Notification;
import com.jandilog.notification.domain.NotificationType;
import com.jandilog.notification.dto.NotificationPush;
import com.jandilog.notification.service.NotificationService;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;
import com.jandilog.testsupport.chat.ChatNotifyIntegrationTest;

// 채팅 메시지 알림: 우선순위·중복·끈 채널·멘션·스레드 참여자, 실시간 전송, 목록·읽음 (기능명세서 12장, DB명세서 3-4·4-7)
class NotificationIntegrationTest extends ChatNotifyIntegrationTest {

	private static final String PAGE = """
			query($after: String) {
			  myNotifications(after: $after) {
			    items { id type accessible teamId teamName channelId channelName messageId parentId
			            actor { id nickname } preview createdAt read }
			    nextCursor
			  }
			}""";
	private static final String UNREAD = "{ unreadNotificationCount }";
	private static final String MARK = "mutation($ids: [ID!]!) { markNotificationsRead(ids: $ids) }";
	private static final String THREAD_READ = "mutation($m: ID!, $r: ID!) { markChatThreadRead(messageId: $m, replyId: $r) }";
	private static final String MARK_ALL = "mutation { markAllNotificationsRead }";

	@Autowired
	private ChatMessageService messageService;
	@Autowired
	private ChatChannelService channelService;
	@Autowired
	private NotificationService notificationService;
	@MockitoSpyBean
	private ChatRealtimePublisher publisher;

	private long leader;
	private CreatedTeam team;
	private long channelId;

	@BeforeEach
	void setUpTeam() {
		leader = memberWithLogin("ldr" + members.tag());
		team = chatTeam(leader);
		channelId = channel(team.id(), "일반-" + members.tag());
		clearInvocations(publisher);
	}

	private long teammate(String loginPrefix) {
		long id = memberWithLogin(loginPrefix + members.tag());
		inviteAndAccept(leader, team, id);
		return id;
	}

	private String send(long sender, String content, String parentId) {
		String id = messageService.send(sender, channelId, content, parentId).id();
		awaitNotifications();
		return id;
	}

	private static NotificationType onlyType(List<Notification> notifications) {
		assertThat(notifications).hasSize(1);
		return notifications.get(0).getType();
	}

	// ----- 규칙 -----

	@Test
	void 새_메시지는_보낸_사람을_뺀_팀원에게_채널_알림_하나씩() {
		long a = teammate("a");
		long b = teammate("b");

		String messageId = send(a, "안녕하세요", null);

		assertThat(notificationsOf(a)).isEmpty();
		assertThat(onlyType(notificationsOf(b))).isEqualTo(NotificationType.CHANNEL_MESSAGE);
		Notification notification = notificationsOf(leader).get(0);
		assertThat(notification.getType()).isEqualTo(NotificationType.CHANNEL_MESSAGE);
		assertThat(notification.getTeamId()).isEqualTo(team.id());
		assertThat(notification.getChannelId()).isEqualTo(channelId);
		assertThat(notification.getMessageId().toHexString()).isEqualTo(messageId);
		assertThat(notification.getParentId()).isNull();
		assertThat(notification.getActorId()).isEqualTo(a);
		assertThat(notification.getPreview()).isEqualTo("안녕하세요");
		assertThat(notification.getReadAt()).isNull();
	}

	@Test
	void 끈_채널은_알림이_없지만_나를_부른_멘션은_온다() {
		long a = teammate("a");
		long b = teammate("b");
		mute(channelId, b);
		mute(channelId, leader);

		send(a, "그냥 소식", null);
		assertThat(notificationsOf(b)).isEmpty();
		assertThat(notificationsOf(leader)).isEmpty();

		send(a, "@" + loginOf(b).toUpperCase() + " 확인해 주세요", null);
		assertThat(onlyType(notificationsOf(b))).isEqualTo(NotificationType.MENTION);
		assertThat(notificationsOf(leader)).isEmpty();
	}

	@Test
	void 멘션과_채널_알림이_겹치면_MENTION_하나만() {
		long a = teammate("a");
		long b = teammate("b");

		send(a, "@" + loginOf(b) + " @" + loginOf(b) + " 두 번 불러요", null);

		assertThat(onlyType(notificationsOf(b))).isEqualTo(NotificationType.MENTION);
		assertThat(onlyType(notificationsOf(leader))).isEqualTo(NotificationType.CHANNEL_MESSAGE);
	}

	@Test
	void 전체_멘션은_끈_사람에게도_MENTION이고_보낸_사람은_받지_않는다() {
		long a = teammate("a");
		long b = teammate("b");
		mute(channelId, b);

		send(a, "@전체 회의해요", null);

		assertThat(notificationsOf(a)).isEmpty();
		assertThat(onlyType(notificationsOf(b))).isEqualTo(NotificationType.MENTION);
		assertThat(onlyType(notificationsOf(leader))).isEqualTo(NotificationType.MENTION);
	}

	@Test
	void 스레드_답글은_원래_작성자와_답글_단_사람만_받는다() {
		long a = teammate("a");
		long b = teammate("b");
		long c = teammate("c");
		String root = send(a, "질문 있어요", null);
		send(b, "저도요", root);
		// 위 두 메시지의 알림은 지우고 다음 답글만 본다
		clearNotifications(a, b, c);

		send(c, "답 드려요", root);

		assertThat(onlyType(notificationsOf(a))).isEqualTo(NotificationType.THREAD_REPLY);
		assertThat(onlyType(notificationsOf(b))).isEqualTo(NotificationType.THREAD_REPLY);
		assertThat(notificationsOf(c)).isEmpty();
		// 스레드에 참여하지 않은 팀장은 답글 알림을 받지 않는다
		assertThat(notificationsOf(leader)).isEmpty();
		assertThat(notificationsOf(a).get(0).getParentId().toHexString()).isEqualTo(root);
	}

	@Test
	void 스레드_알림도_끈_채널이면_오지_않지만_답글의_멘션은_온다() {
		long a = teammate("a");
		long b = teammate("b");
		String root = send(a, "질문", null);
		mute(channelId, a);
		clearNotifications(a, b);

		send(b, "답", root);
		assertThat(notificationsOf(a)).isEmpty();

		send(b, "@" + loginOf(a) + " 다시 봐 주세요", root);
		assertThat(onlyType(notificationsOf(a))).isEqualTo(NotificationType.MENTION);
		assertThat(notificationsOf(leader)).isEmpty();
	}

	@Test
	void 팀을_나간_사람은_멘션돼도_알림을_받지_않는다() {
		long a = teammate("a");
		long gone = teammate("g");
		String goneLogin = loginOf(gone);
		leaveService.leave(gone, team.id());

		send(a, "@" + goneLogin + " 어디 갔어요", null);

		assertThat(notificationsOf(gone)).isEmpty();
	}

	// ----- 실시간 -----

	@Test
	void 받는_사람마다_새_알림과_안_읽은_수를_보낸다() {
		long a = teammate("a");
		long b = teammate("b");
		send(a, "첫째", null);
		clearInvocations(publisher);

		send(a, "둘째", null);

		ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
		verify(publisher).toUser(eq(b), payload.capture());
		NotificationPush push = (NotificationPush) payload.getValue();
		assertThat(push.unreadCount()).isEqualTo(2);
		assertThat(push.notification().type()).isEqualTo(NotificationType.CHANNEL_MESSAGE);
		assertThat(push.notification().accessible()).isTrue();
		assertThat(push.notification().preview()).isEqualTo("둘째");
		assertThat(push.notification().channelId()).isEqualTo(channelId);
		assertThat(push.notification().teamId()).isEqualTo(team.id());
		verify(publisher).toUser(eq(leader), any());
		verify(publisher, never()).toUser(eq(a), any());
	}

	@Test
	void 받는_사람이_없으면_보내지_않는다() {
		mute(channelId, leader);
		long a = teammate("a");
		mute(channelId, a);

		send(a, "혼잣말", null);

		verify(publisher, never()).toUser(anyLong(), any());
	}

	// ----- 별도 실행기·안 읽은 수 집계 (A-02) -----

	@Test
	void 알림은_보내는_요청_스레드가_아닌_알림_실행기에서_만들고_보낸다() {
		long a = teammate("a");
		Set<String> threads = ConcurrentHashMap.newKeySet();
		doAnswer(call -> {
			threads.add(Thread.currentThread().getName());
			return call.callRealMethod();
		}).when(publisher).toUser(anyLong(), any());

		messageService.send(a, channelId, "비동기", null);
		awaitNotifications();

		assertThat(onlyType(notificationsOf(leader))).isEqualTo(NotificationType.CHANNEL_MESSAGE);
		assertThat(threads).containsExactly("chat-notification");
		assertThat(threads).doesNotContain(Thread.currentThread().getName());
	}

	@Test
	void 받는_사람별_안_읽은_수_집계는_회원마다_센_값과_같다() {
		long a = teammate("a");
		long b = teammate("b");
		long c = teammate("c");
		send(a, "하나", null);
		send(a, "둘", null);
		send(b, "셋", null);
		send(leader, "넷", null);
		notificationService.markRead(c, List.of(notificationsOf(c).get(0).getId().toHexString()));
		notificationService.markAllRead(b);
		long nobody = member();

		Map<Long, Long> counts = notificationService.unreadCounts(List.of(leader, a, b, c, nobody));

		for (long memberId : List.of(leader, a, b, c, nobody)) {
			assertThat(counts.getOrDefault(memberId, 0L)).as("memberId=" + memberId)
					.isEqualTo(notificationService.unreadCount(memberId));
		}
		assertThat(counts.get(leader)).isEqualTo(3);
		assertThat(counts.get(c)).isEqualTo(3);
		assertThat(counts).doesNotContainKeys(b, nobody);
		assertThat(notificationService.unreadCounts(List.of())).isEmpty();
	}

	// ----- 알림 preview 정리 (A-03) -----

	@Test
	void 메시지를_고치면_그_메시지_알림의_preview가_새_본문_앞_100자로_바뀐다() {
		long a = teammate("a");
		String messageId = send(a, "처음 본문", null);
		String other = send(a, "다른 메시지", null);
		String edited = "고친 본문 " + "가".repeat(120);

		messageService.edit(a, messageId, edited);
		awaitNotifications();

		assertThat(previewsOf(leader, messageId)).containsOnly(edited.substring(0, 100));
		assertThat(previewsOf(leader, other)).containsOnly("다른 메시지");
		JsonNode items = gql(leader, PAGE, mapOf("after", null)).data().path("myNotifications").path("items");
		assertThat(items.path(1).path("messageId").asString()).isEqualTo(messageId);
		assertThat(items.path(1).path("preview").asString()).isEqualTo(edited.substring(0, 100));
	}

	@Test
	void 메시지를_지우면_그_메시지_알림만_삭제된_메시지로_바뀐다() {
		long a = teammate("a");
		long b = teammate("b");
		String root = send(a, "비밀번호는 1234", null);
		String reply = send(b, "답글 비밀", root);
		String keep = send(a, "남는 메시지", null);

		messageService.delete(b, reply);
		awaitNotifications();

		// 답글을 지우면 그 답글 알림만 바뀌고 원래 메시지 알림은 그대로다
		assertThat(previewsOf(a, reply)).containsOnly(NotificationService.DELETED_PREVIEW);
		assertThat(previewsOf(leader, root)).containsOnly("비밀번호는 1234");

		messageService.delete(a, root);
		awaitNotifications();

		assertThat(previewsOf(leader, root)).containsOnly(NotificationService.DELETED_PREVIEW);
		assertThat(previewsOf(b, root)).containsOnly(NotificationService.DELETED_PREVIEW);
		assertThat(previewsOf(leader, keep)).containsOnly("남는 메시지");
	}

	@Test
	void 삭제_뒤에_늦게_온_수정은_지운_표시를_되돌리지_않는다() {
		String messageId = send(teammate("a"), "비밀번호는 1234", null);
		notificationService.markMessageDeleted(messageId);

		notificationService.updatePreview(messageId, "비밀번호는 5678");

		assertThat(previewsOf(leader, messageId)).containsOnly(NotificationService.DELETED_PREVIEW);
	}

	@Test
	void 채널을_지우면_그_채널_알림의_preview가_모두_삭제된_메시지로_바뀐다() {
		long a = teammate("a");
		long otherChannel = channel(team.id(), "남는-" + members.tag());
		send(a, "채널 안 하나", null);
		send(a, "채널 안 둘", null);
		messageService.send(a, otherChannel, "다른 채널", null);
		awaitNotifications();

		channelService.delete(leader, channelId);
		awaitNotifications();

		List<Notification> leaderNotifications = notificationsOf(leader);
		assertThat(leaderNotifications).filteredOn(n -> n.getChannelId() == channelId).hasSize(2)
				.allSatisfy(n -> assertThat(n.getPreview()).isEqualTo(NotificationService.DELETED_PREVIEW));
		assertThat(leaderNotifications).filteredOn(n -> n.getChannelId() == otherChannel)
				.extracting(Notification::getPreview).containsExactly("다른 채널");
	}

	@Test
	void 지운_메시지의_알림이_아직_만들어지기_전이어도_순서대로_정리된다() {
		long a = teammate("a");

		// 보내자마자 지워도 같은 실행기에서 알림 만들기가 먼저 돈다
		String messageId = messageService.send(a, channelId, "바로 지울 말", null).id();
		messageService.delete(a, messageId);

		assertThat(previewsOf(leader, messageId)).containsOnly(NotificationService.DELETED_PREVIEW);
	}

	private List<String> previewsOf(long memberId, String messageId) {
		return notificationsOf(memberId).stream().filter(n -> n.getMessageId().toHexString().equals(messageId))
				.map(Notification::getPreview).toList();
	}

	// ----- GraphQL -----

	@Test
	void 내_알림_목록은_최신순_20개_커서이고_보낸_사람을_보여준다() {
		long a = teammate("a");
		for (int i = 0; i < 21; i++) {
			send(a, "메시지 " + i, null);
		}

		GraphQlResponse first = gql(leader, PAGE, mapOf("after", null));
		assertGraphQlOk(first);
		JsonNode items = first.data().path("myNotifications").path("items");
		assertThat(items).hasSize(20);
		assertThat(items.path(0).path("preview").asString()).isEqualTo("메시지 20");
		assertThat(items.path(0).path("accessible").asBoolean()).isTrue();
		assertThat(items.path(0).path("teamId").asLong()).isEqualTo(team.id());
		assertThat(items.path(0).path("teamName").asString()).isNotBlank();
		assertThat(items.path(0).path("channelName").asString()).startsWith("일반-");
		assertThat(items.path(0).path("actor").path("id").asLong()).isEqualTo(a);
		assertThat(items.path(0).path("read").asBoolean()).isFalse();
		String cursor = first.data().path("myNotifications").path("nextCursor").asString();

		GraphQlResponse second = gql(leader, PAGE, mapOf("after", cursor));
		assertGraphQlOk(second);
		assertThat(second.data().path("myNotifications").path("items")).hasSize(1);
		assertThat(second.data().path("myNotifications").path("items").path(0).path("preview").asString())
				.isEqualTo("메시지 0");
		assertThat(second.data().path("myNotifications").path("nextCursor").isNull()).isTrue();
	}

	@Test
	void 팀원이_아니게_되면_알림은_볼_수_없는_알림으로_바뀐다() {
		long a = teammate("a");
		long b = teammate("b");
		send(a, "비밀 이야기", null);
		leaveService.kick(leader, team.id(), b);

		GraphQlResponse page = gql(b, PAGE, mapOf("after", null));

		assertGraphQlOk(page);
		JsonNode item = page.data().path("myNotifications").path("items").path(0);
		assertThat(item.path("accessible").asBoolean()).isFalse();
		assertThat(item.path("type").asString()).isEqualTo("CHANNEL_MESSAGE");
		for (String field : List.of("teamId", "teamName", "channelId", "channelName", "messageId", "parentId", "actor",
				"preview")) {
			assertThat(item.path(field).isNull()).as(field).isTrue();
		}
	}

	@Test
	void 탈퇴_추방_팀_삭제로_나간_팀의_알림은_안_읽은_수에서_빠진다() {
		long kicked = teammate("k");
		long leaving = teammate("l");
		long stays = teammate("s");
		CreatedTeam other = chatTeam(stays);
		long otherChannel = channel(other.id(), "다른-" + members.tag());
		inviteAndAccept(stays, other, kicked);
		send(leader, "하나", null);
		send(leader, "둘", null);
		messageService.send(stays, otherChannel, "다른 팀 글", null);
		awaitNotifications();
		assertThat(gql(kicked, UNREAD).data().path("unreadNotificationCount").asInt()).isEqualTo(3);

		leaveService.kick(leader, team.id(), kicked);
		leaveService.leave(leaving, team.id());

		// 다른 팀 알림은 그대로 남는다
		assertThat(gql(kicked, UNREAD).data().path("unreadNotificationCount").asInt()).isEqualTo(1);
		assertThat(gql(leaving, UNREAD).data().path("unreadNotificationCount").asInt()).isZero();
		assertThat(gql(stays, UNREAD).data().path("unreadNotificationCount").asInt()).isEqualTo(2);

		leaveService.delete(leader, team.id());

		assertThat(gql(stays, UNREAD).data().path("unreadNotificationCount").asInt()).isZero();
		assertThat(gql(leader, UNREAD).data().path("unreadNotificationCount").asInt()).isZero();
	}

	@Test
	void 안_읽은_수와_고른_알림_읽음_모두_읽음() {
		long a = teammate("a");
		long b = teammate("b");
		send(a, "하나", null);
		send(a, "둘", null);
		send(a, "셋", null);
		List<String> ids = new ArrayList<>(notificationsOf(leader).stream().map(n -> n.getId().toHexString()).toList());
		String othersId = notificationsOf(b).get(0).getId().toHexString();

		assertThat(gql(leader, UNREAD).data().path("unreadNotificationCount").asInt()).isEqualTo(3);

		// 남의 알림 id는 건너뛴다
		GraphQlResponse marked = gql(leader, MARK, Map.of("ids", List.of(ids.get(0), othersId)));
		assertGraphQlOk(marked);
		assertThat(marked.data().path("markNotificationsRead").asInt()).isEqualTo(2);
		assertThat(gql(b, UNREAD).data().path("unreadNotificationCount").asInt()).isEqualTo(3);

		GraphQlResponse all = gql(leader, MARK_ALL);
		assertGraphQlOk(all);
		assertThat(all.data().path("markAllNotificationsRead").asInt()).isZero();
		assertThat(notificationsOf(leader)).allSatisfy(n -> assertThat(n.getReadAt()).isNotNull());
		JsonNode items = gql(leader, PAGE, mapOf("after", null)).data().path("myNotifications").path("items");
		items.forEach(item -> assertThat(item.path("read").asBoolean()).isTrue());
	}

	// ----- 채널을 읽을 때 (2026-12-29) -----

	@Test
	void 채널을_읽으면_그_메시지까지의_보통_알림만_읽음이_되고_남은_수를_보낸다() {
		long a = teammate("a");
		String first = send(a, "하나", null);
		send(a, "@" + loginOf(leader) + " 봐 주세요", null);
		String mine = send(leader, "내 글", null);
		send(a, "답글", mine);
		messageService.postBotMessage(channelId,
				ChatBot.of(RepoNewsKind.ISSUE, "owner/repo", "issues", 9, "제목",
						"https://github.com/owner/repo/issues/9", "alice"),
				"새 이슈");
		String third = send(a, "셋", null);
		String last = send(a, "넷", null);
		long other = channel(team.id(), "다른-" + members.tag());
		messageService.send(a, other, "다른 채널", null);
		awaitNotifications();
		clearInvocations(publisher);

		channelService.markRead(leader, channelId, third);
		awaitNotifications();

		assertThat(unreadTypes(leader)).containsExactlyInAnyOrder("MENTION", "THREAD_REPLY",
				"CHANNEL_MESSAGE:" + last, "CHANNEL_MESSAGE:other");
		assertThat(countPush(leader)).isEqualTo(4);
		// 같은 자리나 뒤로 읽으면 바뀌는 것이 없어 보내지 않는다
		channelService.markRead(leader, channelId, third);
		channelService.markRead(leader, channelId, first);
		awaitNotifications();
		verify(publisher, never()).toUser(anyLong(), any());
		// 다른 팀원의 알림은 그대로다
		assertThat(notificationsOf(a)).allSatisfy(n -> assertThat(n.getReadAt()).isNull());
	}

	@Test
	void 알림이_만들어지기_전에_읽은_메시지의_알림은_읽음으로_만들어진다() throws Exception {
		long a = teammate("a");
		CountDownLatch blocked = new CountDownLatch(1);
		doAnswer(call -> {
			blocked.await(10, TimeUnit.SECONDS);
			return call.callRealMethod();
		}).doCallRealMethod().when(publisher).toUser(eq(leader), any());
		messageService.send(a, channelId, "실행기를 붙잡는 글", null);
		String messageId = messageService.send(a, channelId, "먼저 읽은 글", null).id();
		channelService.markRead(leader, channelId, messageId);
		blocked.countDown();
		awaitNotifications();

		assertThat(notificationsOf(leader)).hasSize(2)
				.allSatisfy(n -> assertThat(n.getReadAt()).isNotNull());
		assertThat(gql(leader, UNREAD).data().path("unreadNotificationCount").asInt()).isZero();
	}

	@Test
	void 스레드를_읽으면_그_답글까지의_답글_알림만_읽음이_된다() {
		long a = teammate("a");
		String top = send(leader, "질문", null);
		String otherTop = send(leader, "다른 질문", null);
		String first = send(a, "답 1", top);
		send(a, "@" + loginOf(leader) + " 답 2", top);
		String third = send(a, "답 3", top);
		send(a, "답 4", top);
		send(a, "다른 답", otherTop);
		clearInvocations(publisher);

		GraphQlResponse read = gql(leader, THREAD_READ, Map.of("m", top, "r", third));

		assertGraphQlOk(read);
		assertThat(read.data().path("markChatThreadRead").asInt()).isEqualTo(3);
		assertThat(unreadTypes(leader)).containsExactlyInAnyOrder("MENTION", "THREAD_REPLY", "THREAD_REPLY");
		assertThat(countPush(leader)).isEqualTo(3);
		// 바뀐 것이 없으면 보내지 않는다
		assertGraphQlOk(gql(leader, THREAD_READ, Map.of("m", top, "r", first)));
		verify(publisher, never()).toUser(anyLong(), any());
		assertGraphQlError(gql(leader, THREAD_READ, Map.of("m", top, "r", "x")), ErrorCode.INVALID_INPUT);
	}

	// 안 읽은 알림의 종류. 채널 알림은 메시지 id를 붙이고, 다른 채널이면 other
	private List<String> unreadTypes(long memberId) {
		return notificationsOf(memberId).stream().filter(n -> n.getReadAt() == null)
				.map(n -> n.getType() != NotificationType.CHANNEL_MESSAGE ? n.getType().name()
						: "CHANNEL_MESSAGE:" + (n.getChannelId() == channelId ? n.getMessageId().toHexString() : "other"))
				.toList();
	}

	// 알림 없이 안 읽은 수만 담긴 소식 하나
	private long countPush(long memberId) {
		ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
		verify(publisher).toUser(eq(memberId), payload.capture());
		clearInvocations(publisher);
		NotificationPush push = (NotificationPush) payload.getValue();
		assertThat(push.notification()).isNull();
		return push.unreadCount();
	}

	@Test
	void 읽음_처리_입력_검사() {
		assertGraphQlError(gql(leader, MARK, Map.of("ids", List.of("not-an-id"))), ErrorCode.INVALID_INPUT);
		List<String> tooMany = new ArrayList<>();
		for (int i = 0; i < 101; i++) {
			tooMany.add(new ObjectId().toHexString());
		}
		assertGraphQlError(gql(leader, MARK, Map.of("ids", tooMany)), ErrorCode.INVALID_INPUT);
		assertGraphQlError(gql(leader, PAGE, mapOf("after", "%%%")), ErrorCode.INVALID_INPUT);
	}

	@Test
	void 알림은_메시지_id_인덱스가_있다() {
		assertThat(mongo.indexOps(Notification.class).getIndexInfo())
				.anySatisfy(index -> assertThat(index.getName()).isEqualTo("notifications_messageId"));
	}

	@Test
	void 알림은_30일_TTL_인덱스가_있다() {
		List<IndexInfo> indexes = mongo.indexOps(Notification.class).getIndexInfo();

		assertThat(indexes).anySatisfy(index -> {
			assertThat(index.getName()).isEqualTo("notifications_createdAt_ttl");
			assertThat(index.getExpireAfter()).hasValueSatisfying(
					ttl -> assertThat(ttl.toDays()).isEqualTo(30));
		});
	}

	// ----- 도우미 -----

	// 이 테스트 회원과 팀장의 알림만 지운다
	private void clearNotifications(long... memberIds) {
		for (long id : memberIds) {
			mongo.remove(Query.query(Criteria.where("memberId").is(id)), Notification.class);
		}
		mongo.remove(Query.query(Criteria.where("memberId").is(leader)), Notification.class);
	}

	private static Map<String, Object> mapOf(String key, Object value) {
		Map<String, Object> map = new HashMap<>();
		map.put(key, value);
		return map;
	}

}
