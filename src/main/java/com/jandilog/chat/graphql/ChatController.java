package com.jandilog.chat.graphql;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.BatchMapping;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;

import com.jandilog.chat.dto.ChatChannelView;
import com.jandilog.chat.dto.ChatMessagePage;
import com.jandilog.chat.dto.ChatMessageView;
import com.jandilog.chat.service.ChatChannelService;
import com.jandilog.chat.service.ChatMessageQueryService;
import com.jandilog.chat.service.ChatMessageService;
import com.jandilog.common.security.AuthenticatedMember;
import com.jandilog.common.validation.InputRules;
import com.jandilog.team.dto.TeamResponse;

// 팀 채팅 채널·메시지 (기능명세서 12장). 팀원·팀장 검사는 서비스가 팀을 읽어서 한다
@Controller
public class ChatController {

	private final ChatChannelService channelService;
	private final ChatMessageService messageService;
	private final ChatMessageQueryService queryService;

	public ChatController(ChatChannelService channelService, ChatMessageService messageService,
			ChatMessageQueryService queryService) {
		this.channelService = channelService;
		this.messageService = messageService;
		this.queryService = queryService;
	}

	@QueryMapping
	@PreAuthorize("hasRole('MEMBER')")
	public List<ChatChannelView> teamChannels(@AuthenticationPrincipal AuthenticatedMember member,
			@Argument String teamId) {
		return channelService.teamChannels(member.id(), InputRules.id(teamId));
	}

	@QueryMapping
	@PreAuthorize("hasRole('MEMBER')")
	public ChatMessagePage chatMessages(@AuthenticationPrincipal AuthenticatedMember member,
			@Argument String channelId, @Argument String after, @Argument String before, @Argument String around) {
		return queryService.messages(member.id(), InputRules.id(channelId), after, before, around);
	}

	@QueryMapping
	@PreAuthorize("hasRole('MEMBER')")
	public ChatMessagePage chatThread(@AuthenticationPrincipal AuthenticatedMember member, @Argument String messageId,
			@Argument String after, @Argument String before, @Argument String around) {
		return queryService.thread(member.id(), messageId, after, before, around);
	}

	@QueryMapping
	@PreAuthorize("hasRole('MEMBER')")
	public ChatMessageView chatMessage(@AuthenticationPrincipal AuthenticatedMember member, @Argument String id) {
		return queryService.message(member.id(), id);
	}

	@MutationMapping
	@PreAuthorize("hasRole('MEMBER')")
	public ChatChannelView createChatChannel(@AuthenticationPrincipal AuthenticatedMember member,
			@Argument String teamId, @Argument String name) {
		return channelService.create(member.id(), InputRules.id(teamId), name);
	}

	@MutationMapping
	@PreAuthorize("hasRole('MEMBER')")
	public ChatChannelView renameChatChannel(@AuthenticationPrincipal AuthenticatedMember member,
			@Argument String channelId, @Argument String name) {
		return channelService.rename(member.id(), InputRules.id(channelId), name);
	}

	@MutationMapping
	@PreAuthorize("hasRole('MEMBER')")
	public boolean deleteChatChannel(@AuthenticationPrincipal AuthenticatedMember member,
			@Argument String channelId) {
		channelService.delete(member.id(), InputRules.id(channelId));
		return true;
	}

	@MutationMapping
	@PreAuthorize("hasRole('MEMBER')")
	public ChatMessageView sendChatMessage(@AuthenticationPrincipal AuthenticatedMember member,
			@Argument String channelId, @Argument String content, @Argument String parentId,
			@Argument List<String> attachmentIds, @Argument String clientId) {
		return messageService.send(member.id(), InputRules.id(channelId), content, parentId, attachmentIds, clientId);
	}

	@MutationMapping
	@PreAuthorize("hasRole('MEMBER')")
	public ChatMessageView editChatMessage(@AuthenticationPrincipal AuthenticatedMember member,
			@Argument String messageId, @Argument String content) {
		return messageService.edit(member.id(), messageId, content);
	}

	@MutationMapping
	@PreAuthorize("hasRole('MEMBER')")
	public boolean deleteChatMessage(@AuthenticationPrincipal AuthenticatedMember member,
			@Argument String messageId) {
		messageService.delete(member.id(), messageId);
		return true;
	}

	@MutationMapping
	@PreAuthorize("hasRole('MEMBER')")
	public ChatChannelView markChannelRead(@AuthenticationPrincipal AuthenticatedMember member,
			@Argument String channelId, @Argument String messageId) {
		return channelService.markRead(member.id(), InputRules.id(channelId), messageId);
	}

	@MutationMapping
	@PreAuthorize("hasRole('MEMBER')")
	public ChatChannelView setChannelMuted(@AuthenticationPrincipal AuthenticatedMember member,
			@Argument String channelId, @Argument boolean muted) {
		return channelService.setMuted(member.id(), InputRules.id(channelId), muted);
	}

	// 팀마다 안 읽은 채팅 수. 목록에서도 쿼리 고정 횟수로 채우고, 지금 팀원이 아니면 null
	@BatchMapping(typeName = "Team", field = "unreadChatCount")
	public Map<TeamResponse, Integer> unreadChatCount(List<TeamResponse> teams) {
		Map<Long, Integer> counts = channelService.unreadCountsByTeam(teams.get(0).viewerId(),
				teams.stream().map(TeamResponse::id).toList());
		Map<TeamResponse, Integer> result = new HashMap<>();
		for (TeamResponse team : teams) {
			result.put(team, counts.get(team.id()));
		}
		return result;
	}

}
