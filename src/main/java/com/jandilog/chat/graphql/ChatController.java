package com.jandilog.chat.graphql;

import java.util.List;

import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;

import com.jandilog.chat.dto.ChatChannelView;
import com.jandilog.chat.dto.ChatMessageView;
import com.jandilog.chat.service.ChatChannelService;
import com.jandilog.chat.service.ChatMessageService;
import com.jandilog.common.pagination.CursorPage;
import com.jandilog.common.security.AuthenticatedMember;
import com.jandilog.common.validation.InputRules;

// 팀 채팅 채널·메시지 (기능명세서 12장). 팀원·팀장 검사는 서비스가 팀을 읽어서 한다
@Controller
public class ChatController {

	private final ChatChannelService channelService;
	private final ChatMessageService messageService;

	public ChatController(ChatChannelService channelService, ChatMessageService messageService) {
		this.channelService = channelService;
		this.messageService = messageService;
	}

	@QueryMapping
	@PreAuthorize("hasRole('MEMBER')")
	public List<ChatChannelView> teamChannels(@AuthenticationPrincipal AuthenticatedMember member,
			@Argument String teamId) {
		return channelService.teamChannels(member.id(), InputRules.id(teamId));
	}

	@QueryMapping
	@PreAuthorize("hasRole('MEMBER')")
	public CursorPage<ChatMessageView> chatMessages(@AuthenticationPrincipal AuthenticatedMember member,
			@Argument String channelId, @Argument String after) {
		return messageService.messages(member.id(), InputRules.id(channelId), after);
	}

	@QueryMapping
	@PreAuthorize("hasRole('MEMBER')")
	public CursorPage<ChatMessageView> chatThread(@AuthenticationPrincipal AuthenticatedMember member, @Argument String messageId,
			@Argument String after) {
		return messageService.thread(member.id(), messageId, after);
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
			@Argument List<String> attachmentIds) {
		return messageService.send(member.id(), InputRules.id(channelId), content, parentId, attachmentIds);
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

}
