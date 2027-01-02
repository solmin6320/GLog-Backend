package com.jandilog.notification.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Set;

import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import com.mongodb.client.result.UpdateResult;

import com.jandilog.chat.repository.ChatChannelMuteRepository;
import com.jandilog.chat.repository.ChatChannelRepository;
import com.jandilog.chat.repository.ChatReadStateRepository;
import com.jandilog.chat.service.ChatMessageCreatedEvent;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.notification.domain.Notification;
import com.jandilog.post.service.BoardAuthorService;
import com.jandilog.team.domain.TeamJoinedBy;
import com.jandilog.team.domain.TeamMember;
import com.jandilog.team.repository.TeamMemberRepository;
import com.jandilog.team.repository.TeamRepository;

// 받는 사람을 고른 뒤 저장 전에 팀을 나간 회원의 알림은 읽음으로 바꾸고 보내지 않는다 (S2-C08 경합).
// 알림을 저장하는 사이에 채널을 읽은 회원의 알림은 읽음으로 바꾸고 보낸다
class NotificationServiceRaceTest {

	private static final long TEAM = 10L;
	private static final long AUTHOR = 1L;
	private static final long STAYS = 2L;
	private static final long LEAVES = 3L;

	private final MongoTemplate mongo = mock(MongoTemplate.class);
	private final TeamMemberRepository teamMembers = mock(TeamMemberRepository.class);
	private final ChatChannelMuteRepository mutes = mock(ChatChannelMuteRepository.class);
	private final ChatReadStateRepository readStates = mock(ChatReadStateRepository.class);
	private final NotificationService service = new NotificationService(mongo, teamMembers, mock(TeamRepository.class),
			mock(ChatChannelRepository.class), mutes, readStates,
			mock(MemberRepository.class), mock(BoardAuthorService.class), Clock.systemUTC());

	@BeforeEach
	void setUp() {
		when(mongo.updateMulti(any(Query.class), any(Update.class), eq(Notification.class)))
				.thenReturn(UpdateResult.acknowledged(1, 1L, null));
	}

	@Test
	@SuppressWarnings("unchecked")
	void 저장_사이에_팀을_나간_받는_사람의_알림은_읽음으로_바꾸고_돌려주지_않는다() {
		when(teamMembers.findByTeamIdAndLeftAtIsNullOrderByJoinedAtAscIdAsc(TEAM))
				.thenReturn(List.of(member(AUTHOR), member(STAYS), member(LEAVES)))
				.thenReturn(List.of(member(AUTHOR), member(STAYS)));
		when(mongo.insertAll(anyCollection())).thenAnswer(call -> List.copyOf(call.<Collection<Notification>>getArgument(0)));

		List<Notification> created = service.createFor(event());

		assertThat(created).extracting(Notification::getMemberId).containsExactly(STAYS);
		ArgumentCaptor<Query> query = ArgumentCaptor.forClass(Query.class);
		verify(mongo).updateMulti(query.capture(), any(Update.class), eq(Notification.class));
		assertThat(query.getValue().getQueryObject().toJson()).contains("\"teamId\": 10").contains("[3]");
	}

	@Test
	@SuppressWarnings("unchecked")
	void 아무도_나가지_않았으면_읽음으로_바꾸지_않는다() {
		when(teamMembers.findByTeamIdAndLeftAtIsNullOrderByJoinedAtAscIdAsc(TEAM))
				.thenReturn(List.of(member(AUTHOR), member(STAYS), member(LEAVES)));
		when(mongo.insertAll(anyCollection())).thenAnswer(call -> List.copyOf(call.<Collection<Notification>>getArgument(0)));

		assertThat(service.createFor(event())).extracting(Notification::getMemberId)
				.containsExactlyInAnyOrder(STAYS, LEAVES);
		verify(mongo, never()).updateMulti(any(Query.class), any(Update.class), eq(Notification.class));
	}

	@Test
	@SuppressWarnings("unchecked")
	void 읽음_위치는_알림을_저장한_뒤에_보고_이미_읽은_회원의_알림만_읽음으로_바꾼다() {
		when(teamMembers.findByTeamIdAndLeftAtIsNullOrderByJoinedAtAscIdAsc(TEAM))
				.thenReturn(List.of(member(AUTHOR), member(STAYS), member(LEAVES)));
		when(mongo.insertAll(anyCollection())).thenAnswer(call -> List.copyOf(call.<Collection<Notification>>getArgument(0)));
		ChatMessageCreatedEvent event = event();
		when(readStates.findMemberIdsReadUpTo(20L, event.messageId())).thenReturn(List.of(AUTHOR, STAYS));

		List<Notification> created = service.createFor(event);

		assertThat(created).filteredOn(n -> n.getReadAt() != null).extracting(Notification::getMemberId)
				.containsExactly(STAYS);
		assertThat(created).hasSize(2);
		InOrder order = inOrder(mongo, readStates);
		order.verify(mongo).insertAll(anyCollection());
		order.verify(readStates).findMemberIdsReadUpTo(20L, event.messageId());
		order.verify(mongo).updateMulti(any(Query.class), any(Update.class), eq(Notification.class));
	}

	private static ChatMessageCreatedEvent event() {
		return new ChatMessageCreatedEvent(TEAM, 20L, new ObjectId().toHexString(), null, AUTHOR, false, "안녕",
				Set.of(), false, Set.of(), null);
	}

	private static TeamMember member(long memberId) {
		return TeamMember.join(TEAM, memberId, LocalDateTime.now(), TeamJoinedBy.INVITE_CODE, null);
	}

}
