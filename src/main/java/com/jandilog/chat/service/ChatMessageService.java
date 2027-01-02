package com.jandilog.chat.service;

import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import org.bson.types.ObjectId;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import com.jandilog.chat.attachment.domain.ChatAttachment;
import com.jandilog.chat.attachment.service.ChatAttachmentService;
import com.jandilog.chat.domain.ChatBot;
import com.jandilog.chat.domain.ChatChannel;
import com.jandilog.chat.domain.ChatMessage;
import com.jandilog.chat.dto.ChatChannelEvent;
import com.jandilog.chat.dto.ChatMessageView;
import com.jandilog.chat.realtime.ChatRealtimePublisher;
import com.jandilog.chat.repository.ChatChannelRepository;
import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.time.KstFormats;
import com.jandilog.member.domain.Member;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.team.domain.TeamMember;
import com.jandilog.team.repository.TeamMemberRepository;

// 팀 채팅 메시지 보내기·수정·삭제와 봇 메시지 (기능명세서 12장, DB명세서 3-3·4-7).
// 메시지는 Mongo에만 쓰고, 결과를 채널 토픽으로 내보낸 뒤 알림용 이벤트를 발행한다
@Service
public class ChatMessageService {

	// 화면이 만든 고유 값(UUID 등)
	private static final Pattern CLIENT_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

	private final ChatAccessService access;
	private final ChatMessageQueryService queryService;
	private final ChatMessageViews views;
	private final ChatChannelRepository channelRepository;
	private final MongoTemplate mongo;
	private final MemberRepository memberRepository;
	private final TeamMemberRepository teamMemberRepository;
	private final ChatRealtimePublisher publisher;
	private final ApplicationEventPublisher events;
	private final ChatAttachmentService attachmentService;
	private final Clock clock;

	public ChatMessageService(ChatAccessService access, ChatMessageQueryService queryService, ChatMessageViews views,
			ChatChannelRepository channelRepository, MongoTemplate mongo, MemberRepository memberRepository,
			TeamMemberRepository teamMemberRepository, ChatRealtimePublisher publisher,
			ApplicationEventPublisher events, ChatAttachmentService attachmentService, Clock clock) {
		this.access = access;
		this.queryService = queryService;
		this.views = views;
		this.channelRepository = channelRepository;
		this.mongo = mongo;
		this.memberRepository = memberRepository;
		this.teamMemberRepository = teamMemberRepository;
		this.publisher = publisher;
		this.events = events;
		this.attachmentService = attachmentService;
		this.clock = clock;
	}

	// ----- 보내기·수정·삭제 -----

	public ChatMessageView send(long senderId, long channelId, String rawContent, String rawParentId) {
		return send(senderId, channelId, rawContent, rawParentId, List.of());
	}

	// 답글의 답글은 INVALID_INPUT. 멘션은 지금 팀원 중 부른 사람(보낸 사람 제외).
	// 첨부는 4장까지이고 하나라도 확인에 실패하면 메시지 전체를 거부한다. 첨부가 있으면 본문은 비어도 된다
	public ChatMessageView send(long senderId, long channelId, String rawContent, String rawParentId,
			List<String> attachmentIds) {
		return send(senderId, channelId, rawContent, rawParentId, attachmentIds, null);
	}

	// clientId가 같은 내 메시지가 이미 있으면 저장·소식·알림 없이 그 메시지를 돌려준다.
	// 다른 채널이나 다른 스레드에서 쓴 clientId면 INVALID_INPUT
	public ChatMessageView send(long senderId, long channelId, String rawContent, String rawParentId,
			List<String> attachmentIds, String clientId) {
		if (clientId != null && !CLIENT_ID.matcher(clientId).matches()) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		boolean hasAttachments = attachmentIds != null && !attachmentIds.isEmpty();
		String content = ChatMessageRules.normalizeContent(rawContent, hasAttachments);
		ChatChannel channel = access.requireChannelMember(channelId, senderId);
		ChatMessage sent = findSent(senderId, clientId);
		if (sent != null) {
			return resend(sent, channelId, rawParentId);
		}
		ChatMessage parent = null;
		if (rawParentId != null) {
			parent = queryService.requireVisible(rawParentId);
			if (parent.isReply() || parent.getChannelId() != channelId) {
				throw new ApiException(ErrorCode.INVALID_INPUT);
			}
		}
		List<ChatAttachment> attachments = attachmentService.verifyForSend(senderId, channelId, attachmentIds);
		long teamId = channel.getTeamId();
		ChatMentions mentions = ChatMentions.parse(content);
		Set<Long> mentionIds = mentionIds(teamId, mentions, senderId);

		Instant now = clock.instant();
		ObjectId messageId = new ObjectId();
		attachmentService.attach(attachments, messageId);
		ChatMessage saved;
		try {
			saved = mongo.insert(ChatMessage.byMember(messageId, teamId, channelId,
					parent == null ? null : parent.getId(), senderId, content, List.copyOf(mentionIds), mentions.all(),
					attachments.stream().map(ChatAttachment::getId).toList(), clientId, now));
		} catch (RuntimeException e) {
			if (!attachments.isEmpty()) {
				attachmentService.release(messageId);
			}
			// 같은 clientId가 동시에 들어오면 유니크 인덱스가 막는다
			sent = e instanceof DuplicateKeyException ? findSent(senderId, clientId) : null;
			if (sent != null) {
				return resend(sent, channelId, rawParentId);
			}
			throw e;
		}
		ChatMessageView view = views.of(saved);
		publisher.toChannel(channelId, ChatChannelEvent.created(view));

		Set<Long> threadParticipants = Set.of();
		if (parent != null) {
			ChatMessage updated = mongo.findAndModify(Query.query(Criteria.where("_id").is(parent.getId())),
					new Update().inc("replyCount", 1).set("lastReplyAt", now),
					FindAndModifyOptions.options().returnNew(true), ChatMessage.class);
			if (updated != null) {
				publishThreadUpdated(updated);
			}
			threadParticipants = threadParticipants(teamId, parent, senderId);
		}
		events.publishEvent(new ChatMessageCreatedEvent(teamId, channelId, saved.getId().toHexString(),
				parent == null ? null : parent.getId().toHexString(), senderId, false, ChatMessageRules.preview(content), mentionIds,
				mentions.all(), threadParticipants, null));
		return view;
	}

	// 본인 메시지만. editedAt을 찍고, 새로 넣은 멘션은 알림을 보내지 않는다(mentions는 그대로).
	// 첨부는 더하거나 뺄 수 없고, 첨부가 있는 메시지는 본문을 비워도 된다
	public ChatMessageView edit(long memberId, String messageId, String rawContent) {
		String content = ChatMessageRules.normalizeContent(rawContent, true);
		ChatMessage message = requireOwnAlive(memberId, messageId);
		if (content.isEmpty() && message.getAttachmentIds().isEmpty()) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		ChatMessage updated = mongo.findAndModify(
				Query.query(Criteria.where("_id").is(message.getId()).and("deletedAt").is(null)),
				new Update().set("content", content).set("editedAt", clock.instant()),
				FindAndModifyOptions.options().returnNew(true), ChatMessage.class);
		if (updated == null) {
			throw new ApiException(ErrorCode.NOT_FOUND);
		}
		ChatMessageView view = views.of(updated);
		publisher.toChannel(updated.getChannelId(), ChatChannelEvent.updated(view));
		events.publishEvent(new ChatMessageEditedEvent(updated.getId().toHexString(), ChatMessageRules.preview(content)));
		return view;
	}

	// 본인 메시지만. 답글이 남은 최상위 메시지는 삭제 표시 자리로 남고, 그 밖은 목록에서 빠진다 (구현 결정 '메시지 삭제')
	public void delete(long memberId, String messageId) {
		ChatMessage message = requireOwnAlive(memberId, messageId);
		ChatMessage deleted = mongo.findAndModify(
				Query.query(Criteria.where("_id").is(message.getId()).and("deletedAt").is(null)),
				new Update().set("deletedAt", clock.instant()), FindAndModifyOptions.options().returnNew(true),
				ChatMessage.class);
		if (deleted == null) {
			throw new ApiException(ErrorCode.NOT_FOUND);
		}
		// 첨부 S3 객체는 뒤에서 지운다
		if (!deleted.getAttachmentIds().isEmpty()) {
			attachmentService.onMessageDeleted(deleted.getId());
		}
		events.publishEvent(new ChatMessageDeletedEvent(deleted.getId().toHexString()));
		String channelId = Long.toString(deleted.getChannelId());
		if (!deleted.isReply()) {
			if (deleted.getReplyCount() > 0) {
				publisher.toChannel(deleted.getChannelId(), ChatChannelEvent.updated(views.of(deleted)));
			} else {
				publisher.toChannel(deleted.getChannelId(),
						ChatChannelEvent.deleted(channelId, deleted.getId().toHexString(), null));
			}
			return;
		}
		publisher.toChannel(deleted.getChannelId(), ChatChannelEvent.deleted(channelId, deleted.getId().toHexString(),
				deleted.getParentId().toHexString()));
		// 답글 수를 줄이고 마지막 답글 시각을 남은 답글 기준으로 다시 정한다
		Instant lastReplyAt = lastReplyAt(deleted.getParentId());
		Update update = new Update().inc("replyCount", -1);
		if (lastReplyAt == null) {
			update.unset("lastReplyAt");
		} else {
			update.set("lastReplyAt", lastReplyAt);
		}
		ChatMessage parent = mongo.findAndModify(Query.query(Criteria.where("_id").is(deleted.getParentId())), update,
				FindAndModifyOptions.options().returnNew(true), ChatMessage.class);
		if (parent == null) {
			return;
		}
		if (parent.isDeleted() && parent.getReplyCount() <= 0) {
			publisher.toChannel(parent.getChannelId(),
					ChatChannelEvent.deleted(channelId, parent.getId().toHexString(), null));
		} else {
			publishThreadUpdated(parent);
		}
	}

	// GitHub 소식 봇 메시지를 채널에 저장하고 내보낸다 (기능명세서 12장 'GitHub 이슈 알림'). 채널이 없으면 NOT_FOUND
	public ChatMessage postBotMessage(long channelId, ChatBot bot, String content) {
		ChatChannel channel = channelRepository.findById(channelId)
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		ChatMessage saved = mongo.insert(
				ChatMessage.byBot(new ObjectId(), channel.getTeamId(), channelId, bot, content, clock.instant()));
		publisher.toChannel(channelId, ChatChannelEvent.created(views.of(saved)));
		events.publishEvent(new ChatMessageCreatedEvent(channel.getTeamId(), channelId, saved.getId().toHexString(),
				null, null, true, ChatMessageRules.preview(content), Set.of(), false, Set.of(), bot.kind()));
		return saved;
	}

	// 채널을 지울 때 그 채널의 메시지를 실제로 지운다 (DB명세서 4-7). 알림 preview 정리 이벤트를 먼저 낸다
	public long deleteChannelMessages(long channelId) {
		events.publishEvent(new ChatChannelDeletedEvent(channelId));
		return mongo.remove(Query.query(Criteria.where("channelId").is(channelId)), ChatMessage.class)
				.getDeletedCount();
	}

	// ----- 내부 -----

	private ChatMessage findSent(long senderId, String clientId) {
		if (clientId == null) {
			return null;
		}
		return mongo.findOne(Query.query(Criteria.where("authorId").is(senderId).and("clientId").is(clientId)),
				ChatMessage.class);
	}

	private ChatMessageView resend(ChatMessage sent, long channelId, String rawParentId) {
		ObjectId parentId = rawParentId == null ? null : ChatMessageRules.parseId(rawParentId);
		if (sent.getChannelId() != channelId || !Objects.equals(sent.getParentId(), parentId)) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		return views.of(sent);
	}

	private ChatMessage requireOwnAlive(long memberId, String messageId) {
		ChatMessage message = mongo.findById(ChatMessageRules.parseId(messageId), ChatMessage.class);
		if (message == null || message.isDeleted()) {
			throw new ApiException(ErrorCode.NOT_FOUND);
		}
		access.requireChannelMember(message.getChannelId(), memberId);
		if (message.getAuthorId() == null || message.getAuthorId() != memberId) {
			throw new ApiException(ErrorCode.FORBIDDEN);
		}
		return message;
	}

	private void publishThreadUpdated(ChatMessage parent) {
		publisher.toChannel(parent.getChannelId(), ChatChannelEvent.threadUpdated(Long.toString(parent.getChannelId()),
				parent.getId().toHexString(), Math.max(parent.getReplyCount(), 0),
				KstFormats.of(parent.getLastReplyAt())));
	}

	private Instant lastReplyAt(ObjectId parentId) {
		Query query = Query.query(Criteria.where("parentId").is(parentId).and("deletedAt").is(null))
				.with(Sort.by(Sort.Direction.DESC, "_id")).limit(1);
		ChatMessage last = mongo.findOne(query, ChatMessage.class);
		return last == null ? null : last.getCreatedAt();
	}

	// 부른 아이디를 지금 팀원으로 바꾼다. 보낸 사람은 뺀다
	private Set<Long> mentionIds(long teamId, ChatMentions mentions, long senderId) {
		if (mentions.logins().isEmpty()) {
			return Set.of();
		}
		Map<String, Long> byLogin = new HashMap<>();
		for (Member member : memberRepository.findAllById(currentMemberIds(teamId))) {
			byLogin.put(member.getGithubLogin().toLowerCase(Locale.ROOT), member.getId());
		}
		Set<Long> ids = new LinkedHashSet<>();
		for (String login : mentions.logins()) {
			Long id = byLogin.get(login);
			if (id != null && id != senderId) {
				ids.add(id);
			}
		}
		return ids;
	}

	// 원래 작성자 + 그 스레드 답글 작성자 중 지금 팀원. 보낸 사람은 뺀다
	private Set<Long> threadParticipants(long teamId, ChatMessage parent, long senderId) {
		Set<Long> ids = new HashSet<>();
		if (parent.getAuthorId() != null) {
			ids.add(parent.getAuthorId());
		}
		ids.addAll(mongo.findDistinct(Query.query(Criteria.where("parentId").is(parent.getId())), "authorId",
				ChatMessage.class, Long.class));
		ids.remove(senderId);
		ids.retainAll(new HashSet<>(currentMemberIds(teamId)));
		return ids;
	}

	private List<Long> currentMemberIds(long teamId) {
		return teamMemberRepository.findByTeamIdAndLeftAtIsNullOrderByJoinedAtAscIdAsc(teamId).stream()
				.map(TeamMember::getMemberId).toList();
	}

}
