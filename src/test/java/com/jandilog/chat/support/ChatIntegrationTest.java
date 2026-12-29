package com.jandilog.chat.support;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;

import com.jandilog.chat.attachment.domain.ChatAttachment;
import com.jandilog.chat.domain.ChatMessage;
import com.jandilog.chat.dto.ChatChannelView;
import com.jandilog.chat.dto.ChatMessageView;
import com.jandilog.chat.service.ChatChannelService;
import com.jandilog.chat.service.ChatMessageQueryService;
import com.jandilog.chat.service.ChatMessageService;
import com.jandilog.team.support.TeamIntegrationTest;

// 팀 채팅 통합 테스트 공통 바탕. 테스트가 만든 팀의 채팅 메시지만 지운다.
// 채널·읽음 위치·알림 끄기·레포 연결은 팀 정리에서 채널을 지울 때 함께 지워진다(CASCADE)
public abstract class ChatIntegrationTest extends TeamIntegrationTest {

	@Autowired
	protected ChatChannelService channelService;
	@Autowired
	protected ChatMessageService messageService;
	@Autowired
	protected ChatMessageQueryService messageQueryService;

	private final List<Long> chatTeamIds = new ArrayList<>();

	@AfterEach
	protected void cleanChatData() {
		List<Long> teams;
		synchronized (this) {
			teams = List.copyOf(chatTeamIds);
			chatTeamIds.clear();
		}
		if (!teams.isEmpty()) {
			mongo.remove(Query.query(Criteria.where("teamId").in(teams)), ChatMessage.class);
			mongo.remove(Query.query(Criteria.where("teamId").in(teams)), ChatAttachment.class);
		}
	}

	// 팀을 만들고 채팅 정리 대상으로 기록한다
	protected CreatedTeam chatTeam(long leaderId) {
		CreatedTeam team = newTeam(leaderId);
		synchronized (this) {
			chatTeamIds.add(team.id());
		}
		return team;
	}

	// 팀을 만들 때 생긴 '일반' 채널 id
	protected long defaultChannel(long viewerId, CreatedTeam team) {
		List<ChatChannelView> channels = channelService.teamChannels(viewerId, team.id());
		return Long.parseLong(channels.get(0).id());
	}

	protected ChatMessageView send(long senderId, long channelId, String content) {
		return messageService.send(senderId, channelId, content, null);
	}

	protected ChatMessageView reply(long senderId, long channelId, String parentId, String content) {
		return messageService.send(senderId, channelId, content, parentId);
	}

	protected int unread(long viewerId, CreatedTeam team, long channelId) {
		return channelService.teamChannels(viewerId, team.id()).stream()
				.filter(c -> c.id().equals(Long.toString(channelId))).findFirst().orElseThrow().unreadCount();
	}

	protected long count(String sql, Object... args) {
		Long value = jdbc.queryForObject(sql, Long.class, args);
		return value == null ? 0 : value;
	}

}
