package com.jandilog.chat.service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.bson.types.ObjectId;
import org.springframework.stereotype.Component;

import com.jandilog.chat.attachment.dto.ChatAttachmentView;
import com.jandilog.chat.attachment.service.ChatAttachmentService;
import com.jandilog.chat.domain.ChatMessage;
import com.jandilog.chat.dto.ChatMessageView;
import com.jandilog.common.time.KstFormats;
import com.jandilog.member.domain.Member;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.team.dto.TeamPersonResponse;

// 메시지를 화면에 줄 모양으로 바꾼다. 작성자·멘션한 사람과 첨부를 묶어 한 번에 읽는다
@Component
class ChatMessageViews {

	private final MemberRepository memberRepository;
	private final ChatAttachmentService attachmentService;

	ChatMessageViews(MemberRepository memberRepository, ChatAttachmentService attachmentService) {
		this.memberRepository = memberRepository;
		this.attachmentService = attachmentService;
	}

	ChatMessageView of(ChatMessage message) {
		return of(List.of(message)).get(0);
	}

	List<ChatMessageView> of(List<ChatMessage> messages) {
		Set<Long> ids = new HashSet<>();
		for (ChatMessage message : messages) {
			if (message.getAuthorId() != null) {
				ids.add(message.getAuthorId());
			}
			ids.addAll(message.getMentions());
		}
		Map<Long, TeamPersonResponse> people = people(ids);
		Map<ObjectId, List<ChatAttachmentView>> attachments = attachmentService.views(messages);
		List<ChatMessageView> views = new ArrayList<>(messages.size());
		for (ChatMessage message : messages) {
			views.add(view(message, people, attachments.getOrDefault(message.getId(), List.of())));
		}
		return views;
	}

	private Map<Long, TeamPersonResponse> people(Collection<Long> ids) {
		Map<Long, TeamPersonResponse> people = new HashMap<>();
		if (!ids.isEmpty()) {
			for (Member member : memberRepository.findAllById(ids)) {
				people.put(member.getId(), TeamPersonResponse.from(member));
			}
		}
		return people;
	}

	private static ChatMessageView view(ChatMessage message, Map<Long, TeamPersonResponse> people,
			List<ChatAttachmentView> attachments) {
		String id = message.getId().toHexString();
		String channelId = Long.toString(message.getChannelId());
		String parentId = message.getParentId() == null ? null : message.getParentId().toHexString();
		String lastReplyAt = KstFormats.of(message.getLastReplyAt());
		int replyCount = Math.max(message.getReplyCount(), 0);
		if (message.isDeleted()) {
			return new ChatMessageView(id, channelId, parentId, null, null, "", List.of(), false, replyCount,
					lastReplyAt, KstFormats.of(message.getCreatedAt()), null, true, List.of(), message.getClientId());
		}
		List<TeamPersonResponse> mentions = message.getMentions().stream().map(people::get)
				.filter(p -> p != null).toList();
		return new ChatMessageView(id, channelId, parentId,
				message.getAuthorId() == null ? null : people.get(message.getAuthorId()), message.getBot(),
				message.getContent(), mentions, message.isMentionAll(), replyCount, lastReplyAt,
				KstFormats.of(message.getCreatedAt()), KstFormats.of(message.getEditedAt()), false, attachments,
				message.getClientId());
	}

}
