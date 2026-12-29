package com.jandilog.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;

import com.jandilog.chat.dto.ChatMessagePage;
import com.jandilog.chat.dto.ChatMessageView;
import com.jandilog.chat.service.ChatMessageCreatedEvent;
import com.jandilog.chat.support.ChatIntegrationTest;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.team.dto.TeamPersonResponse;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;

// 팀 채팅 메시지: 접근, 입력, 스레드, 수정·삭제 표시, 안 읽은 수, 멘션 이벤트, 커서 (기능명세서 12장, DB명세서 1-18·3-3)
@RecordApplicationEvents
class ChatMessageIntegrationTest extends ChatIntegrationTest {

	@Autowired
	private ApplicationEvents events;

	// ----- 접근 -----

	@Test
	void 지금_그_팀의_팀원만_메시지를_읽고_보낸다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		long outsider = member();
		long admin = adminMember();
		long kicked = joinedMember(team);
		send(kicked, general, "추방 전 메시지");
		leaveService.kick(leader, team.id(), kicked);

		for (long viewer : new long[] { outsider, admin, kicked }) {
			assertApiError(() -> messageQueryService.messages(viewer, general, null), ErrorCode.FORBIDDEN);
			assertApiError(() -> send(viewer, general, "안녕"), ErrorCode.FORBIDDEN);
		}
		assertApiError(() -> messageQueryService.messages(leader, 987_654_321L, null), ErrorCode.NOT_FOUND);
		// 나간 사람이 쓴 메시지는 남는다
		assertThat(messageQueryService.messages(leader, general, null).items()).extracting(ChatMessageView::content)
				.containsExactly("추방 전 메시지");
	}

	@Test
	void 나중에_들어온_팀원도_이전_기록을_모두_본다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		send(leader, general, "먼저 쓴 글");
		long newcomer = joinedMember(team);

		assertThat(messageQueryService.messages(newcomer, general, null).items()).hasSize(1);
	}

	// ----- 입력 -----

	@Test
	void 빈_칸_글자만_있는_메시지는_거부하고_앞뒤_빈_칸은_지운다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);

		assertApiError(() -> send(leader, general, " \n\t"), ErrorCode.INVALID_INPUT);
		assertApiError(() -> send(leader, general, " ​⁠­"), ErrorCode.INVALID_INPUT);
		assertApiError(() -> send(leader, general, null), ErrorCode.INVALID_INPUT);

		assertThat(send(leader, general, "​ 안녕  ").content()).isEqualTo("안녕");
	}

	@Test
	void 메시지는_코드포인트로_4000자까지다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);

		assertThat(send(leader, general, "😀".repeat(4000)).content()).isEqualTo("😀".repeat(4000));
		assertApiError(() -> send(leader, general, "a".repeat(4001)), ErrorCode.INVALID_INPUT);
		ChatMessageView message = send(leader, general, "짧은 글");
		assertApiError(() -> messageService.edit(leader, message.id(), "a".repeat(4001)), ErrorCode.INVALID_INPUT);
	}

	// ----- 스레드 -----

	@Test
	void 답글은_스레드에_오래된_순으로_쌓이고_답글의_답글은_거부한다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long teammate = joinedMember(team);
		long general = defaultChannel(leader, team);
		ChatMessageView top = send(leader, general, "질문");
		ChatMessageView first = reply(teammate, general, top.id(), "답 1");
		reply(leader, general, top.id(), "답 2");

		assertApiError(() -> reply(leader, general, first.id(), "답의 답"), ErrorCode.INVALID_INPUT);
		assertThat(messageQueryService.thread(leader, top.id(), null).items()).extracting(ChatMessageView::content)
				.containsExactly("답 1", "답 2");
		assertApiError(() -> messageQueryService.thread(leader, first.id(), null), ErrorCode.INVALID_INPUT);

		// 채널 목록에는 최상위만 나오고 답글 수·마지막 답글 시각이 붙는다
		List<ChatMessageView> items = messageQueryService.messages(leader, general, null).items();
		assertThat(items).extracting(ChatMessageView::content).containsExactly("질문");
		assertThat(items.get(0).replyCount()).isEqualTo(2);
		assertThat(items.get(0).lastReplyAt()).isNotNull();
	}

	@Test
	void 다른_채널의_메시지에는_답글을_달_수_없다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		long other = Long.parseLong(channelService.create(leader, team.id(), "다른").id());
		ChatMessageView top = send(leader, general, "질문");

		assertApiError(() -> reply(leader, other, top.id(), "답"), ErrorCode.INVALID_INPUT);
		assertApiError(() -> reply(leader, general, "0123456789abcdef01234567", "답"), ErrorCode.NOT_FOUND);
	}

	// ----- 수정·삭제 -----

	@Test
	void 본인_메시지만_수정하고_수정하면_editedAt이_생긴다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long teammate = joinedMember(team);
		long general = defaultChannel(leader, team);
		ChatMessageView mine = send(teammate, general, "처음");
		assertThat(mine.editedAt()).isNull();

		assertApiError(() -> messageService.edit(leader, mine.id(), "팀장이 고침"), ErrorCode.FORBIDDEN);
		assertApiError(() -> messageService.delete(leader, mine.id()), ErrorCode.FORBIDDEN);

		ChatMessageView edited = messageService.edit(teammate, mine.id(), "고친 글");
		assertThat(edited.content()).isEqualTo("고친 글");
		assertThat(edited.editedAt()).isNotNull();
		assertThat(messageQueryService.messages(leader, general, null).items().get(0).editedAt()).isNotNull();
	}

	@Test
	void 팀을_나간_뒤에는_자기_메시지도_수정_삭제할_수_없다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long teammate = joinedMember(team);
		long general = defaultChannel(leader, team);
		ChatMessageView mine = send(teammate, general, "글");
		leaveService.leave(teammate, team.id());

		assertApiError(() -> messageService.edit(teammate, mine.id(), "고침"), ErrorCode.FORBIDDEN);
		assertApiError(() -> messageService.delete(teammate, mine.id()), ErrorCode.FORBIDDEN);
	}

	@Test
	void 답글이_없는_메시지를_지우면_흔적_없이_사라진다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		ChatMessageView message = send(leader, general, "지울 글");

		messageService.delete(leader, message.id());

		assertThat(messageQueryService.messages(leader, general, null).items()).isEmpty();
		assertApiError(() -> messageService.delete(leader, message.id()), ErrorCode.NOT_FOUND);
		assertApiError(() -> messageService.edit(leader, message.id(), "고침"), ErrorCode.NOT_FOUND);
	}

	@Test
	void 답글이_있는_메시지를_지우면_삭제_표시_자리만_남고_답글은_보인다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long teammate = joinedMember(team);
		long general = defaultChannel(leader, team);
		ChatMessageView top = send(leader, general, "원래 글 @" + loginOf(teammate));
		reply(teammate, general, top.id(), "답글");

		messageService.delete(leader, top.id());

		List<ChatMessageView> items = messageQueryService.messages(teammate, general, null).items();
		assertThat(items).hasSize(1);
		ChatMessageView placeholder = items.get(0);
		assertThat(placeholder.deleted()).isTrue();
		assertThat(placeholder.content()).isEmpty();
		assertThat(placeholder.author()).isNull();
		assertThat(placeholder.mentions()).isEmpty();
		assertThat(placeholder.replyCount()).isEqualTo(1);
		assertThat(messageQueryService.thread(teammate, top.id(), null).items()).extracting(ChatMessageView::content)
				.containsExactly("답글");
		// 삭제 표시 자리는 고칠 수 없다
		assertApiError(() -> messageService.edit(leader, top.id(), "되살림"), ErrorCode.NOT_FOUND);
	}

	@Test
	void 삭제된_메시지의_답글이_모두_지워지면_삭제_표시_자리도_사라진다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long teammate = joinedMember(team);
		long general = defaultChannel(leader, team);
		ChatMessageView top = send(leader, general, "원래 글");
		ChatMessageView answer = reply(teammate, general, top.id(), "답글");
		messageService.delete(leader, top.id());

		messageService.delete(teammate, answer.id());

		assertThat(messageQueryService.messages(leader, general, null).items()).isEmpty();
		assertApiError(() -> messageQueryService.thread(leader, top.id(), null), ErrorCode.NOT_FOUND);
	}

	@Test
	void 답글을_지우면_답글_수와_마지막_답글_시각이_남은_답글_기준으로_바뀐다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		ChatMessageView top = send(leader, general, "원래 글");
		reply(leader, general, top.id(), "답 1");
		ChatMessageView second = reply(leader, general, top.id(), "답 2");

		messageService.delete(leader, second.id());

		ChatMessageView refreshed = messageQueryService.messages(leader, general, null).items().get(0);
		assertThat(refreshed.replyCount()).isEqualTo(1);
		assertThat(refreshed.lastReplyAt()).isNotNull();
		assertThat(messageQueryService.thread(leader, top.id(), null).items()).extracting(ChatMessageView::content)
				.containsExactly("답 1");
	}

	// ----- 안 읽은 수 -----

	@Test
	void 안_읽은_수는_남의_최상위_메시지만_세고_답글_내_메시지_삭제된_메시지는_뺀다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long reader = joinedMember(team);
		long general = defaultChannel(leader, team);
		ChatMessageView first = send(leader, general, "1");
		send(leader, general, "2");
		ChatMessageView deleted = send(leader, general, "3");
		messageService.delete(leader, deleted.id());
		reply(leader, general, first.id(), "답글");
		send(reader, general, "내 글");

		assertThat(unread(reader, team, general)).isEqualTo(2);
		assertThat(unread(leader, team, general)).isEqualTo(1);
	}

	@Test
	void 읽음_위치를_옮기면_그_뒤_메시지만_세고_앞으로만_간다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long reader = joinedMember(team);
		long general = defaultChannel(leader, team);
		ChatMessageView first = send(leader, general, "1");
		ChatMessageView second = send(leader, general, "2");
		send(leader, general, "3");

		assertThat(channelService.markRead(reader, general, second.id()).unreadCount()).isEqualTo(1);
		// 더 옛날 메시지로는 되돌리지 않는다
		assertThat(channelService.markRead(reader, general, first.id()).unreadCount()).isEqualTo(1);
		send(leader, general, "4");
		assertThat(unread(reader, team, general)).isEqualTo(2);
	}

	@Test
	void 읽음_위치는_이_채널의_최상위_메시지만_받는다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		long other = Long.parseLong(channelService.create(leader, team.id(), "다른").id());
		ChatMessageView top = send(leader, general, "1");
		ChatMessageView answer = reply(leader, general, top.id(), "답");
		ChatMessageView elsewhere = send(leader, other, "다른 채널");

		assertApiError(() -> channelService.markRead(leader, general, answer.id()), ErrorCode.INVALID_INPUT);
		assertApiError(() -> channelService.markRead(leader, general, elsewhere.id()), ErrorCode.INVALID_INPUT);
		assertApiError(() -> channelService.markRead(member(), general, top.id()), ErrorCode.FORBIDDEN);
	}

	// ----- 멘션·알림 이벤트 -----

	@Test
	void 멘션은_지금_팀원의_아이디를_대소문자_없이_찾고_보낸_사람과_팀원이_아닌_사람은_뺀다() {
		long leader = memberWithLogin("Lead" + members.tag());
		CreatedTeam team = chatTeam(leader);
		long alice = memberWithLogin("Alice" + members.tag());
		joinService.joinByCode(alice, team.inviteCode());
		long outsider = memberWithLogin("Out" + members.tag());
		long general = defaultChannel(leader, team);

		ChatMessageView sent = send(leader, general, "@" + loginOf(alice).toUpperCase() + " @" + loginOf(leader)
				+ " @" + loginOf(outsider) + " mail@" + loginOf(alice) + " 확인해 주세요");

		assertThat(sent.mentions()).extracting(TeamPersonResponse::id).containsExactly(alice);
		assertThat(sent.mentionAll()).isFalse();
		ChatMessageCreatedEvent event = lastEvent();
		assertThat(event.mentionIds()).containsExactly(alice);
		assertThat(event.authorId()).isEqualTo(leader);
		assertThat(event.bot()).isFalse();
		assertThat(event.teamId()).isEqualTo(team.id());
		assertThat(event.channelId()).isEqualTo(general);
		assertThat(event.messageId()).isEqualTo(sent.id());
		assertThat(event.parentId()).isNull();
		assertThat(event.threadParticipantIds()).isEmpty();
	}

	@Test
	void 전체_멘션은_전체와_all을_모두_알아본다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);

		assertThat(send(leader, general, "@전체 회의해요").mentionAll()).isTrue();
		assertThat(lastEvent().mentionAll()).isTrue();
		assertThat(send(leader, general, "@ALL 회의해요").mentionAll()).isTrue();
		assertThat(send(leader, general, "all 회의해요 @allison").mentionAll()).isFalse();
	}

	@Test
	void 수정으로_넣은_멘션은_저장된_멘션을_바꾸지_않고_이벤트도_없다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long teammate = joinedMember(team);
		long general = defaultChannel(leader, team);
		ChatMessageView sent = send(leader, general, "처음");
		long before = events.stream(ChatMessageCreatedEvent.class).count();

		ChatMessageView edited = messageService.edit(leader, sent.id(), "@" + loginOf(teammate) + " @전체 고침");

		assertThat(edited.mentions()).isEmpty();
		assertThat(edited.mentionAll()).isFalse();
		assertThat(events.stream(ChatMessageCreatedEvent.class).count()).isEqualTo(before);
	}

	@Test
	void 답글_이벤트는_원래_작성자와_스레드_참여자를_담고_보낸_사람과_나간_사람은_뺀다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long a = joinedMember(team);
		long b = joinedMember(team);
		long gone = joinedMember(team);
		long general = defaultChannel(leader, team);
		ChatMessageView top = send(leader, general, "질문");
		reply(a, general, top.id(), "답 a");
		reply(gone, general, top.id(), "답 gone");
		leaveService.leave(gone, team.id());

		ChatMessageView answer = reply(b, general, top.id(), "답 b " + "가".repeat(120));

		ChatMessageCreatedEvent event = lastEvent();
		assertThat(event.parentId()).isEqualTo(top.id());
		assertThat(event.messageId()).isEqualTo(answer.id());
		assertThat(event.threadParticipantIds()).containsExactlyInAnyOrder(leader, a);
		assertThat(event.preview().codePointCount(0, event.preview().length())).isEqualTo(100);
	}

	// ----- 같은 메시지 두 번 보내기 (clientId) -----

	@Test
	void 같은_clientId로_다시_보내면_저장하지_않고_처음_메시지를_돌려준다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long teammate = joinedMember(team);
		long general = defaultChannel(leader, team);
		ChatMessageView top = send(leader, general, "질문");
		String clientId = UUID.randomUUID().toString();

		ChatMessageView first = messageService.send(leader, general, "답", top.id(), List.of(), clientId);
		long published = events.stream(ChatMessageCreatedEvent.class).count();
		ChatMessageView again = messageService.send(leader, general, "답", top.id(), List.of(), clientId);

		assertThat(first.clientId()).isEqualTo(clientId);
		assertThat(again.id()).isEqualTo(first.id());
		assertThat(events.stream(ChatMessageCreatedEvent.class).count()).isEqualTo(published);
		assertThat(messageQueryService.messages(leader, general, null).items().get(0).replyCount()).isEqualTo(1);
		// 다른 회원의 같은 값은 따로다. 값 없이 보낸 메시지끼리도 겹치지 않는다
		assertThat(messageService.send(teammate, general, "답", top.id(), List.of(), clientId).id())
				.isNotEqualTo(first.id());
		assertThat(send(leader, general, "같은 글").id()).isNotEqualTo(send(leader, general, "같은 글").id());
	}

	@Test
	void clientId를_다른_채널이나_다른_스레드에_쓰거나_형식이_틀리면_거부한다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		long other = Long.parseLong(channelService.create(leader, team.id(), "다른").id());
		String clientId = UUID.randomUUID().toString();
		ChatMessageView sent = messageService.send(leader, general, "글", null, List.of(), clientId);

		assertApiError(() -> messageService.send(leader, other, "글", null, List.of(), clientId), ErrorCode.INVALID_INPUT);
		assertApiError(() -> messageService.send(leader, general, "글", sent.id(), List.of(), clientId),
				ErrorCode.INVALID_INPUT);
		for (String bad : List.of("", " ", "가나다", "a b", "a".repeat(65))) {
			assertApiError(() -> messageService.send(leader, general, "글", null, List.of(), bad), ErrorCode.INVALID_INPUT);
		}
		assertThat(messageQueryService.messages(leader, general, null).items()).hasSize(1);
	}

	@Test
	void 같은_clientId가_동시에_들어와도_하나만_저장된다() throws Exception {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		int requests = 8;
		ExecutorService pool = Executors.newFixedThreadPool(requests);
		try {
			for (int round = 0; round < 5; round++) {
				String clientId = UUID.randomUUID().toString();
				CyclicBarrier start = new CyclicBarrier(requests);
				List<Future<ChatMessageView>> results = new ArrayList<>();
				for (int i = 0; i < requests; i++) {
					results.add(pool.submit(() -> {
						start.await(10, TimeUnit.SECONDS);
						return messageService.send(leader, general, "한 번만", null, List.of(), clientId);
					}));
				}
				Set<String> ids = new HashSet<>();
				for (Future<ChatMessageView> result : results) {
					ids.add(result.get(20, TimeUnit.SECONDS).id());
				}
				assertThat(ids).hasSize(1);
			}
		} finally {
			pool.shutdownNow();
		}
		assertThat(messageQueryService.messages(leader, general, null).items()).hasSize(5);
	}

	// ----- 커서 -----

	@Test
	void 채널_목록은_최신순_20개씩이고_다음_커서는_더_옛날_쪽이다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		for (int i = 1; i <= 25; i++) {
			send(leader, general, "메시지 " + i);
		}

		ChatMessagePage first = messageQueryService.messages(leader, general, null);
		assertThat(first.items()).hasSize(20);
		assertThat(first.items().get(0).content()).isEqualTo("메시지 25");
		assertThat(first.nextCursor()).isNotNull();
		assertThat(first.prevCursor()).isNull();
		ChatMessagePage second = messageQueryService.messages(leader, general, first.nextCursor());
		List<String> rest = new ArrayList<>(second.items().stream().map(ChatMessageView::content).toList());
		assertThat(rest).containsExactly("메시지 5", "메시지 4", "메시지 3", "메시지 2", "메시지 1");
		assertThat(second.nextCursor()).isNull();
		assertApiError(() -> messageQueryService.messages(leader, general, "!!!"), ErrorCode.INVALID_INPUT);
	}

	// ----- 그 메시지로 가기 (around·before) -----

	@Test
	void 오래된_메시지를_가운데_두고_열어_양쪽으로_빠짐없이_이어_읽는다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		List<String> ids = new ArrayList<>();
		for (int i = 0; i < 60; i++) {
			ids.add(send(leader, general, "m" + i).id());
		}

		ChatMessagePage page = messageQueryService.messages(leader, general, null, null, ids.get(30));

		assertThat(contents(page)).isEqualTo(range("m", 40, 21));
		// 더 옛날 쪽
		ChatMessagePage older = messageQueryService.messages(leader, general, page.nextCursor(), null, null);
		assertThat(contents(older)).isEqualTo(range("m", 20, 1));
		assertThat(older.prevCursor()).isNotNull();
		ChatMessagePage oldest = messageQueryService.messages(leader, general, older.nextCursor(), null, null);
		assertThat(contents(oldest)).containsExactly("m0");
		assertThat(oldest.nextCursor()).isNull();
		// 더 새것 쪽. 마지막까지 읽으면 prevCursor가 없다
		ChatMessagePage newer = messageQueryService.messages(leader, general, null, page.prevCursor(), null);
		assertThat(contents(newer)).isEqualTo(range("m", 59, 41));
		assertThat(newer.prevCursor()).isNull();
		assertThat(newer.nextCursor()).isNotNull();
	}

	@Test
	void 새것_쪽으로_20개가_넘게_남으면_바로_다음_20개를_주고_더_남았다고_알린다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		List<String> ids = new ArrayList<>();
		for (int i = 0; i < 45; i++) {
			ids.add(send(leader, general, "m" + i).id());
		}

		ChatMessagePage first = messageQueryService.messages(leader, general, null, null, ids.get(0));
		assertThat(contents(first)).isEqualTo(range("m", 10, 0));
		assertThat(first.nextCursor()).isNull();
		ChatMessagePage second = messageQueryService.messages(leader, general, null, first.prevCursor(), null);
		assertThat(contents(second)).isEqualTo(range("m", 30, 11));
		assertThat(second.prevCursor()).isNotNull();
		ChatMessagePage last = messageQueryService.messages(leader, general, null, second.prevCursor(), null);
		assertThat(contents(last)).isEqualTo(range("m", 44, 31));
		assertThat(last.prevCursor()).isNull();
		// 가장 새 메시지를 가운데 두면 새것 쪽이 없다
		ChatMessagePage newest = messageQueryService.messages(leader, general, null, null, ids.get(44));
		assertThat(contents(newest)).isEqualTo(range("m", 44, 35));
		assertThat(newest.prevCursor()).isNull();
		assertThat(newest.nextCursor()).isNotNull();
	}

	@Test
	void 스레드도_그_답글을_가운데_두고_오래된_순으로_이어_읽는다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		String top = send(leader, general, "질문").id();
		List<String> ids = new ArrayList<>();
		for (int i = 0; i < 35; i++) {
			ids.add(reply(leader, general, top, "r" + i).id());
		}

		ChatMessagePage page = messageQueryService.thread(leader, top, null, null, ids.get(20));

		assertThat(contents(page)).isEqualTo(range("r", 29, 10).reversed());
		ChatMessagePage before = messageQueryService.thread(leader, top, null, page.prevCursor(), null);
		assertThat(contents(before)).isEqualTo(range("r", 9, 0).reversed());
		assertThat(before.prevCursor()).isNull();
		ChatMessagePage after = messageQueryService.thread(leader, top, page.nextCursor(), null, null);
		assertThat(contents(after)).isEqualTo(range("r", 34, 30).reversed());
		assertThat(after.nextCursor()).isNull();
		assertThat(messageQueryService.thread(leader, top, null).prevCursor()).isNull();
	}

	@Test
	void 가운데_둘_메시지가_지워졌거나_다른_곳의_것이면_거부한다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		long other = Long.parseLong(channelService.create(leader, team.id(), "다른").id());
		String top = send(leader, general, "질문").id();
		String answer = reply(leader, general, top, "답").id();
		String elsewhere = send(leader, other, "다른 채널").id();
		String gone = send(leader, general, "지울 글").id();
		messageService.delete(leader, gone);
		String cursor = messageQueryService.messages(leader, general, null, null, top).nextCursor();
		assertThat(cursor).isNull();

		assertApiError(() -> messageQueryService.messages(leader, general, null, null, gone), ErrorCode.NOT_FOUND);
		assertApiError(() -> messageQueryService.messages(leader, general, null, null, answer), ErrorCode.INVALID_INPUT);
		assertApiError(() -> messageQueryService.messages(leader, general, null, null, elsewhere), ErrorCode.INVALID_INPUT);
		assertApiError(() -> messageQueryService.thread(leader, top, null, null, top), ErrorCode.INVALID_INPUT);
		assertApiError(() -> messageQueryService.thread(leader, top, null, null, elsewhere), ErrorCode.INVALID_INPUT);
		assertApiError(() -> messageQueryService.messages(leader, general, "a", "b", null), ErrorCode.INVALID_INPUT);
		assertApiError(() -> messageQueryService.messages(leader, general, null, "!!!", null), ErrorCode.INVALID_INPUT);
		assertApiError(() -> messageQueryService.messages(member(), general, null, null, top), ErrorCode.FORBIDDEN);
	}

	@Test
	void 메시지_하나를_읽고_답글이_남은_삭제_메시지는_자리만_준다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		String top = send(leader, general, "질문").id();
		String answer = reply(leader, general, top, "답").id();
		String gone = send(leader, general, "지울 글").id();
		messageService.delete(leader, gone);

		assertThat(messageQueryService.message(leader, answer).parentId()).isEqualTo(top);
		messageService.delete(leader, top);
		assertThat(messageQueryService.message(leader, top).deleted()).isTrue();
		assertThat(messageQueryService.message(leader, top).content()).isEmpty();
		assertApiError(() -> messageQueryService.message(leader, gone), ErrorCode.NOT_FOUND);
		assertApiError(() -> messageQueryService.message(leader, "없는-id"), ErrorCode.NOT_FOUND);
		assertApiError(() -> messageQueryService.message(member(), answer), ErrorCode.FORBIDDEN);
	}

	private static List<String> contents(ChatMessagePage page) {
		return page.items().stream().map(ChatMessageView::content).toList();
	}

	// from부터 to까지 줄어드는 순서
	private static List<String> range(String prefix, int from, int to) {
		return IntStream.iterate(from, i -> i >= to, i -> i - 1).mapToObj(i -> prefix + i).toList();
	}

	// ----- GraphQL -----

	@Test
	void GraphQL_알림이_가리킨_답글을_스레드에서_찾아_연다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		String top = send(leader, general, "질문").id();
		String answer = reply(leader, general, top, "답").id();

		// 화면이 쓰는 모든 필드를 넣어도 쿼리 복잡도 한도 안이다
		String fields = """
				id channelId parentId author { id nickname githubLogin profileImageUrl }
				bot { repo event issueNumber issueTitle issueUrl actorLogin } content
				mentions { id nickname githubLogin profileImageUrl } mentionAll replyCount lastReplyAt createdAt editedAt
				deleted attachments { id kind name contentType size url } clientId""";
		GraphQlResponse list = gql(leader, "query($c: ID!, $m: ID!) { chatMessages(channelId: $c, around: $m) { items { "
				+ fields + " } nextCursor prevCursor } }", Map.of("c", Long.toString(general), "m", top));
		assertGraphQlOk(list);
		assertThat(list.data().path("chatMessages").path("items").path(0).path("id").asString()).isEqualTo(top);
		GraphQlResponse thread = gql(leader, "query($t: ID!, $m: ID!) { chatThread(messageId: $t, around: $m) { items { "
				+ fields + " } nextCursor prevCursor } }", Map.of("t", top, "m", answer));
		assertGraphQlOk(thread);
		assertThat(thread.data().path("chatThread").path("items").path(0).path("id").asString()).isEqualTo(answer);
		GraphQlResponse one = gql(leader, "query($m: ID!) { chatMessage(id: $m) { " + fields + " } }", Map.of("m", top));
		assertGraphQlOk(one);
		assertThat(one.data().path("chatMessage").path("replyCount").asInt()).isEqualTo(1);
	}

	@Test
	void GraphQL로_메시지를_보내고_목록에서_작성자와_멘션을_읽는다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long teammate = joinedMember(team);
		long general = defaultChannel(leader, team);

		GraphQlResponse sent = gql(teammate, """
				mutation($channelId: ID!, $content: String!) {
				  sendChatMessage(channelId: $channelId, content: $content, clientId: "web-1") {
				    id content deleted editedAt clientId }
				}""", Map.of("channelId", Long.toString(general), "content", "@" + loginOf(leader) + " 안녕하세요"));
		assertGraphQlOk(sent);
		assertThat(sent.data().path("sendChatMessage").path("clientId").asString()).isEqualTo("web-1");

		GraphQlResponse list = gql(leader, """
				query($channelId: ID!) {
				  chatMessages(channelId: $channelId) {
				    items { id content author { id nickname githubLogin } mentions { id } mentionAll replyCount deleted }
				    nextCursor
				  }
				}""", Map.of("channelId", Long.toString(general)));
		assertGraphQlOk(list);
		var item = list.data().path("chatMessages").path("items").path(0);
		assertThat(item.path("author").path("id").asString()).isEqualTo(Long.toString(teammate));
		assertThat(item.path("mentions").path(0).path("id").asString()).isEqualTo(Long.toString(leader));

		GraphQlResponse reply = gql(leader, """
				mutation($channelId: ID!, $parentId: ID!) {
				  sendChatMessage(channelId: $channelId, content: "답글", parentId: $parentId) { id parentId }
				}""", Map.of("channelId", Long.toString(general), "parentId", item.path("id").asString()));
		assertGraphQlOk(reply);
		GraphQlResponse thread = gql(teammate, """
				query($messageId: ID!) { chatThread(messageId: $messageId) { items { content parentId } nextCursor } }""",
				Map.of("messageId", item.path("id").asString()));
		assertGraphQlOk(thread);
		assertThat(thread.data().path("chatThread").path("items").path(0).path("content").asString()).isEqualTo("답글");

		GraphQlResponse denied = gql(member(), """
				query($channelId: ID!) { chatMessages(channelId: $channelId) { nextCursor } }""",
				Map.of("channelId", Long.toString(general)));
		assertGraphQlError(denied, ErrorCode.FORBIDDEN);
	}

	private ChatMessageCreatedEvent lastEvent() {
		List<ChatMessageCreatedEvent> all = events.stream(ChatMessageCreatedEvent.class).toList();
		assertThat(all).isNotEmpty();
		return all.get(all.size() - 1);
	}

}
