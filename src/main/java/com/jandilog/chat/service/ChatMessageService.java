package com.jandilog.chat.service;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.bson.Document;
import org.bson.types.ObjectId;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import com.jandilog.chat.attachment.domain.ChatAttachment;
import com.jandilog.chat.attachment.dto.ChatAttachmentView;
import com.jandilog.chat.attachment.service.ChatAttachmentService;
import com.jandilog.chat.domain.ChatBot;
import com.jandilog.chat.domain.ChatChannel;
import com.jandilog.chat.domain.ChatMessage;
import com.jandilog.chat.dto.ChatChannelEvent;
import com.jandilog.chat.dto.ChatMessagePage;
import com.jandilog.chat.dto.ChatMessageView;
import com.jandilog.chat.realtime.ChatRealtimePublisher;
import com.jandilog.chat.repository.ChatChannelRepository;
import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.pagination.CursorCodec;
import com.jandilog.common.time.KstFormats;
import com.jandilog.common.validation.InputRules;
import com.jandilog.member.domain.Member;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.team.domain.TeamMember;
import com.jandilog.team.dto.TeamPersonResponse;
import com.jandilog.team.repository.TeamMemberRepository;

// 팀 채팅 메시지 목록·스레드·보내기·수정·삭제와 봇 메시지 (기능명세서 12장, DB명세서 3-3·4-7).
// 메시지는 Mongo에만 쓰고, 결과를 채널 토픽으로 내보낸 뒤 알림용 이벤트를 발행한다
@Service
public class ChatMessageService {

	static final int CONTENT_MAX_LENGTH = 4000;
	static final int PREVIEW_LENGTH = 100;
	// 화면이 만든 고유 값(UUID 등)
	private static final Pattern CLIENT_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

	private final ChatAccessService access;
	private final ChatChannelRepository channelRepository;
	private final MongoTemplate mongo;
	private final MemberRepository memberRepository;
	private final TeamMemberRepository teamMemberRepository;
	private final ChatRealtimePublisher publisher;
	private final ApplicationEventPublisher events;
	private final ChatAttachmentService attachmentService;
	private final Clock clock;

	public ChatMessageService(ChatAccessService access, ChatChannelRepository channelRepository, MongoTemplate mongo,
			MemberRepository memberRepository, TeamMemberRepository teamMemberRepository,
			ChatRealtimePublisher publisher, ApplicationEventPublisher events, ChatAttachmentService attachmentService,
			Clock clock) {
		this.access = access;
		this.channelRepository = channelRepository;
		this.mongo = mongo;
		this.memberRepository = memberRepository;
		this.teamMemberRepository = teamMemberRepository;
		this.publisher = publisher;
		this.events = events;
		this.attachmentService = attachmentService;
		this.clock = clock;
	}

	// ----- 조회 -----

	// 채널의 최상위 메시지, 최신순 20개. 답글 없는 삭제 메시지는 빠진다
	public ChatMessagePage messages(long viewerId, long channelId, String after) {
		return messages(viewerId, channelId, after, null, null);
	}

	// after는 더 옛날 쪽, before는 더 새것 쪽, around는 그 최상위 메시지를 가운데 둔 페이지. 셋 중 하나만 받는다
	public ChatMessagePage messages(long viewerId, long channelId, String after, String before, String around) {
		requireOneAtMost(after, before, around);
		access.requireChannelMember(channelId, viewerId);
		ObjectId target = null;
		if (around != null) {
			ChatMessage message = requireVisible(around);
			if (message.isReply() || message.getChannelId() != channelId) {
				throw new ApiException(ErrorCode.INVALID_INPUT);
			}
			target = message.getId();
		}
		return page(() -> Criteria.where("channelId").is(channelId).and("parentId").is(null)
				.orOperator(Criteria.where("deletedAt").is(null), Criteria.where("replyCount").gt(0)),
				Sort.Direction.DESC, decodeCursor(after), decodeCursor(before), target);
	}

	// 스레드 답글, 오래된 순 20개. 최상위 메시지는 채널 목록이나 message로 받는다
	public ChatMessagePage thread(long viewerId, String messageId, String after) {
		return thread(viewerId, messageId, after, null, null);
	}

	// after는 더 새것 쪽, before는 더 옛날 쪽, around는 그 답글을 가운데 둔 페이지. 셋 중 하나만 받는다
	public ChatMessagePage thread(long viewerId, String messageId, String after, String before, String around) {
		requireOneAtMost(after, before, around);
		ChatMessage parent = requireVisible(messageId);
		access.requireChannelMember(parent.getChannelId(), viewerId);
		if (parent.isReply()) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		ObjectId target = null;
		if (around != null) {
			ChatMessage reply = requireVisible(around);
			if (!parent.getId().equals(reply.getParentId())) {
				throw new ApiException(ErrorCode.INVALID_INPUT);
			}
			target = reply.getId();
		}
		return page(() -> Criteria.where("parentId").is(parent.getId()).and("deletedAt").is(null), Sort.Direction.ASC,
				decodeCursor(after), decodeCursor(before), target);
	}

	// 메시지 하나(최상위·답글). 첨부 보기 주소도 새로 서명한다
	public ChatMessageView message(long viewerId, String messageId) {
		ChatMessage message = requireVisible(messageId);
		access.requireChannelMember(message.getChannelId(), viewerId);
		return views(List.of(message)).get(0);
	}

	private static void requireOneAtMost(String after, String before, String around) {
		if (Stream.of(after, before, around).filter(Objects::nonNull).count() > 1) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
	}

	// order는 화면에 주는 순서. 끝에서 이어 읽기(after), 처음에서 거슬러 읽기(before), 가운데(target)를 한곳에서 자른다
	private ChatMessagePage page(Supplier<Criteria> base, Sort.Direction order, ObjectId after, ObjectId before,
			ObjectId target) {
		int size = CursorCodec.PAGE_SIZE;
		List<ChatMessage> head = List.of();
		List<ChatMessage> tail = List.of();
		boolean morePrev = false;
		boolean moreNext = false;
		if (target != null) {
			int half = size / 2;
			List<ChatMessage> prevSide = find(base.get(), reverse(order), target, false, half + 1);
			List<ChatMessage> nextSide = find(base.get(), order, target, true, half + 1);
			morePrev = prevSide.size() > half;
			moreNext = nextSide.size() > half;
			head = cut(prevSide, half).reversed();
			tail = cut(nextSide, half);
		} else if (before != null) {
			List<ChatMessage> found = find(base.get(), reverse(order), before, false, size + 1);
			morePrev = found.size() > size;
			moreNext = !found.isEmpty();
			head = cut(found, size).reversed();
		} else {
			List<ChatMessage> found = find(base.get(), order, after, false, size + 1);
			morePrev = after != null && !found.isEmpty();
			moreNext = found.size() > size;
			tail = cut(found, size);
		}
		List<ChatMessage> rows = new ArrayList<>(head);
		rows.addAll(tail);
		return new ChatMessagePage(views(rows), moreNext ? cursorOf(rows.getLast()) : null,
				morePrev ? cursorOf(rows.getFirst()) : null);
	}

	// from에서 direction 쪽으로 limit개. inclusive면 from도 넣는다
	private List<ChatMessage> find(Criteria criteria, Sort.Direction direction, ObjectId from, boolean inclusive,
			int limit) {
		if (from != null) {
			Criteria id = criteria.and("_id");
			if (direction.isDescending()) {
				criteria = inclusive ? id.lte(from) : id.lt(from);
			} else {
				criteria = inclusive ? id.gte(from) : id.gt(from);
			}
		}
		return mongo.find(Query.query(criteria).with(Sort.by(direction, "_id")).limit(limit), ChatMessage.class);
	}

	private static Sort.Direction reverse(Sort.Direction direction) {
		return direction.isAscending() ? Sort.Direction.DESC : Sort.Direction.ASC;
	}

	private static List<ChatMessage> cut(List<ChatMessage> rows, int size) {
		return rows.size() > size ? rows.subList(0, size) : rows;
	}

	private static String cursorOf(ChatMessage message) {
		return CursorCodec.encode(message.getId().toHexString());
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
		String content = normalizeContent(rawContent, hasAttachments);
		ChatChannel channel = access.requireChannelMember(channelId, senderId);
		ChatMessage sent = findSent(senderId, clientId);
		if (sent != null) {
			return resend(sent, channelId, rawParentId);
		}
		ChatMessage parent = null;
		if (rawParentId != null) {
			parent = requireVisible(rawParentId);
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
		ChatMessageView view = views(List.of(saved)).get(0);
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
				parent == null ? null : parent.getId().toHexString(), senderId, false, preview(content), mentionIds,
				mentions.all(), threadParticipants));
		return view;
	}

	// 본인 메시지만. editedAt을 찍고, 새로 넣은 멘션은 알림을 보내지 않는다(mentions는 그대로).
	// 첨부는 더하거나 뺄 수 없고, 첨부가 있는 메시지는 본문을 비워도 된다
	public ChatMessageView edit(long memberId, String messageId, String rawContent) {
		String content = normalizeContent(rawContent, true);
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
		ChatMessageView view = views(List.of(updated)).get(0);
		publisher.toChannel(updated.getChannelId(), ChatChannelEvent.updated(view));
		events.publishEvent(new ChatMessageEditedEvent(updated.getId().toHexString(), preview(content)));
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
				publisher.toChannel(deleted.getChannelId(), ChatChannelEvent.updated(views(List.of(deleted)).get(0)));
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

	// GitHub 이슈 봇 메시지를 채널에 저장하고 내보낸다 (기능명세서 12장 'GitHub 이슈 알림'). 채널이 없으면 NOT_FOUND
	public ChatMessage postBotMessage(long channelId, ChatBot bot, String content) {
		ChatChannel channel = channelRepository.findById(channelId)
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		ChatMessage saved = mongo.insert(
				ChatMessage.byBot(new ObjectId(), channel.getTeamId(), channelId, bot, content, clock.instant()));
		publisher.toChannel(channelId, ChatChannelEvent.created(views(List.of(saved)).get(0)));
		events.publishEvent(new ChatMessageCreatedEvent(channel.getTeamId(), channelId, saved.getId().toHexString(),
				null, null, true, preview(content), Set.of(), false, Set.of()));
		return saved;
	}

	// 채널을 지울 때 그 채널의 메시지를 실제로 지운다 (DB명세서 4-7). 알림 preview 정리 이벤트를 먼저 낸다
	public long deleteChannelMessages(long channelId) {
		events.publishEvent(new ChatChannelDeletedEvent(channelId));
		return mongo.remove(Query.query(Criteria.where("channelId").is(channelId)), ChatMessage.class)
				.getDeletedCount();
	}

	// ----- 안 읽은 수 -----

	// 채널별 안 읽은 수를 집계 한 번으로 센다 (C-04). 최상위 메시지 중 읽음 위치보다 뒤이고, 내가 쓰지 않았고,
	// 삭제되지 않은 것 (DB명세서 1-18). 결과에 없는 채널은 0
	public Map<Long, Long> unreadCounts(long memberId, Collection<Long> channelIds, Map<Long, String> lastReadIds) {
		if (channelIds.isEmpty()) {
			return Map.of();
		}
		List<Long> neverRead = new ArrayList<>();
		List<Criteria> branches = new ArrayList<>();
		for (Long channelId : channelIds) {
			String lastReadId = lastReadIds.get(channelId);
			if (lastReadId != null && ObjectId.isValid(lastReadId)) {
				branches.add(Criteria.where("channelId").is(channelId).and("_id").gt(new ObjectId(lastReadId)));
			} else {
				neverRead.add(channelId);
			}
		}
		if (!neverRead.isEmpty()) {
			branches.add(Criteria.where("channelId").in(neverRead));
		}
		Criteria match = new Criteria().andOperator(Criteria.where("parentId").is(null),
				Criteria.where("deletedAt").is(null), Criteria.where("authorId").ne(memberId),
				new Criteria().orOperator(branches));
		Aggregation aggregation = Aggregation.newAggregation(Aggregation.match(match),
				Aggregation.group("channelId").count().as("count"));
		Map<Long, Long> counts = new HashMap<>();
		for (Document row : mongo.aggregate(aggregation, ChatMessage.class, Document.class)) {
			counts.put(((Number) row.get("_id")).longValue(), ((Number) row.get("count")).longValue());
		}
		return counts;
	}

	// 읽음 위치로 쓸 최상위 메시지. 이 채널의 최상위 메시지가 아니면 INVALID_INPUT
	public ChatMessage requireTopLevelIn(long channelId, String messageId) {
		ChatMessage message = mongo.findById(parseId(messageId), ChatMessage.class);
		if (message == null || message.getChannelId() != channelId || message.isReply()) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		return message;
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
		ObjectId parentId = rawParentId == null ? null : parseId(rawParentId);
		if (sent.getChannelId() != channelId || !Objects.equals(sent.getParentId(), parentId)) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		return views(List.of(sent)).get(0);
	}

	private ChatMessage requireOwnAlive(long memberId, String messageId) {
		ChatMessage message = mongo.findById(parseId(messageId), ChatMessage.class);
		if (message == null || message.isDeleted()) {
			throw new ApiException(ErrorCode.NOT_FOUND);
		}
		access.requireChannelMember(message.getChannelId(), memberId);
		if (message.getAuthorId() == null || message.getAuthorId() != memberId) {
			throw new ApiException(ErrorCode.FORBIDDEN);
		}
		return message;
	}

	// 보이는 메시지: 삭제되지 않았거나, 답글이 남은 최상위 메시지
	private ChatMessage requireVisible(String messageId) {
		ChatMessage message = mongo.findById(parseId(messageId), ChatMessage.class);
		if (message == null || (message.isDeleted() && (message.isReply() || message.getReplyCount() <= 0))) {
			throw new ApiException(ErrorCode.NOT_FOUND);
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

	private List<ChatMessageView> views(List<ChatMessage> messages) {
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

	// 앞뒤 빈 칸 글자를 지우고(5-2-8), 비었거나 4000자(코드포인트)를 넘거나 줄바꿈·탭 밖의 제어 문자가 있으면 INVALID_INPUT (C-07)
	static String normalizeContent(String raw) {
		return normalizeContent(raw, false);
	}

	// allowEmpty면 빈 본문을 받는다(첨부가 있는 메시지)
	static String normalizeContent(String raw, boolean allowEmpty) {
		String content = InputRules.trimBlank(raw);
		if ((content.isEmpty() && !allowEmpty) || content.codePointCount(0, content.length()) > CONTENT_MAX_LENGTH
				|| InputRules.hasControlChar(content, true)) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		return content;
	}

	static String preview(String content) {
		if (content == null) {
			return "";
		}
		int count = content.codePointCount(0, content.length());
		return count <= PREVIEW_LENGTH ? content : content.substring(0, content.offsetByCodePoints(0, PREVIEW_LENGTH));
	}

	// 메시지 id(Mongo _id 16진수). 형식이 틀리면 없는 메시지와 같게 본다
	static ObjectId parseId(String raw) {
		if (raw == null || !ObjectId.isValid(raw.strip())) {
			throw new ApiException(ErrorCode.NOT_FOUND);
		}
		return new ObjectId(raw.strip());
	}

	private static ObjectId decodeCursor(String cursor) {
		String raw = CursorCodec.decode(cursor);
		if (raw == null) {
			return null;
		}
		if (!ObjectId.isValid(raw)) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		return new ObjectId(raw);
	}

}
