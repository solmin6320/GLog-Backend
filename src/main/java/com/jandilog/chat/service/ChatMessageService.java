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
import java.util.Set;

import org.bson.types.ObjectId;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import com.jandilog.chat.domain.ChatBot;
import com.jandilog.chat.domain.ChatChannel;
import com.jandilog.chat.domain.ChatMessage;
import com.jandilog.chat.dto.ChatChannelEvent;
import com.jandilog.chat.dto.ChatMessageView;
import com.jandilog.chat.dto.ChatThreadView;
import com.jandilog.chat.realtime.ChatRealtimePublisher;
import com.jandilog.chat.repository.ChatChannelRepository;
import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.pagination.CursorCodec;
import com.jandilog.common.pagination.CursorPage;
import com.jandilog.common.pagination.PageSlice;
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

	private final ChatAccessService access;
	private final ChatChannelRepository channelRepository;
	private final MongoTemplate mongo;
	private final MemberRepository memberRepository;
	private final TeamMemberRepository teamMemberRepository;
	private final ChatRealtimePublisher publisher;
	private final ApplicationEventPublisher events;
	private final Clock clock;

	public ChatMessageService(ChatAccessService access, ChatChannelRepository channelRepository, MongoTemplate mongo,
			MemberRepository memberRepository, TeamMemberRepository teamMemberRepository,
			ChatRealtimePublisher publisher, ApplicationEventPublisher events, Clock clock) {
		this.access = access;
		this.channelRepository = channelRepository;
		this.mongo = mongo;
		this.memberRepository = memberRepository;
		this.teamMemberRepository = teamMemberRepository;
		this.publisher = publisher;
		this.events = events;
		this.clock = clock;
	}

	// ----- 조회 -----

	// 채널의 최상위 메시지, 최신순 20개. nextCursor는 더 옛날 쪽. 답글 없는 삭제 메시지는 빠진다
	public CursorPage<ChatMessageView> messages(long viewerId, long channelId, String after) {
		access.requireChannelMember(channelId, viewerId);
		ObjectId before = decodeCursor(after);
		Criteria criteria = Criteria.where("channelId").is(channelId).and("parentId").is(null)
				.orOperator(Criteria.where("deletedAt").is(null), Criteria.where("replyCount").gt(0));
		if (before != null) {
			criteria = criteria.and("_id").lt(before);
		}
		Query query = Query.query(criteria).with(Sort.by(Sort.Direction.DESC, "_id"))
				.limit(CursorCodec.PAGE_SIZE + 1);
		PageSlice<ChatMessage> page = PageSlice.of(mongo.find(query, ChatMessage.class),
				m -> CursorCodec.encode(m.getId().toHexString()));
		return new CursorPage<>(views(page.rows()), page.nextCursor());
	}

	// 스레드: 최상위 메시지와 답글(오래된 순 20개)
	public ChatThreadView thread(long viewerId, String messageId, String after) {
		ChatMessage parent = requireVisible(messageId);
		access.requireChannelMember(parent.getChannelId(), viewerId);
		if (parent.isReply()) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		ObjectId from = decodeCursor(after);
		Criteria criteria = Criteria.where("parentId").is(parent.getId()).and("deletedAt").is(null);
		if (from != null) {
			criteria = criteria.and("_id").gt(from);
		}
		Query query = Query.query(criteria).with(Sort.by(Sort.Direction.ASC, "_id")).limit(CursorCodec.PAGE_SIZE + 1);
		PageSlice<ChatMessage> page = PageSlice.of(mongo.find(query, ChatMessage.class),
				m -> CursorCodec.encode(m.getId().toHexString()));
		List<ChatMessage> all = new ArrayList<>();
		all.add(parent);
		all.addAll(page.rows());
		List<ChatMessageView> views = views(all);
		return new ChatThreadView(views.get(0), views.subList(1, views.size()), page.nextCursor());
	}

	// ----- 보내기·수정·삭제 -----

	// 답글의 답글은 INVALID_INPUT. 멘션은 지금 팀원 중 부른 사람(보낸 사람 제외)
	public ChatMessageView send(long senderId, long channelId, String rawContent, String rawParentId) {
		String content = normalizeContent(rawContent);
		ChatChannel channel = access.requireChannelMember(channelId, senderId);
		ChatMessage parent = null;
		if (rawParentId != null) {
			parent = requireVisible(rawParentId);
			if (parent.isReply() || parent.getChannelId() != channelId) {
				throw new ApiException(ErrorCode.INVALID_INPUT);
			}
		}
		long teamId = channel.getTeamId();
		ChatMentions mentions = ChatMentions.parse(content);
		Set<Long> mentionIds = mentionIds(teamId, mentions, senderId);

		Instant now = clock.instant();
		ChatMessage saved = mongo.insert(ChatMessage.byMember(new ObjectId(), teamId, channelId,
				parent == null ? null : parent.getId(), senderId, content, List.copyOf(mentionIds), mentions.all(),
				now));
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

	// 본인 메시지만. editedAt을 찍고, 새로 넣은 멘션은 알림을 보내지 않는다(mentions는 그대로)
	public ChatMessageView edit(long memberId, String messageId, String rawContent) {
		String content = normalizeContent(rawContent);
		ChatMessage message = requireOwnAlive(memberId, messageId);
		ChatMessage updated = mongo.findAndModify(
				Query.query(Criteria.where("_id").is(message.getId()).and("deletedAt").is(null)),
				new Update().set("content", content).set("editedAt", clock.instant()),
				FindAndModifyOptions.options().returnNew(true), ChatMessage.class);
		if (updated == null) {
			throw new ApiException(ErrorCode.NOT_FOUND);
		}
		ChatMessageView view = views(List.of(updated)).get(0);
		publisher.toChannel(updated.getChannelId(), ChatChannelEvent.updated(view));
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

	// 채널을 지울 때 그 채널의 메시지를 실제로 지운다 (DB명세서 4-7)
	public long deleteChannelMessages(long channelId) {
		return mongo.remove(Query.query(Criteria.where("channelId").is(channelId)), ChatMessage.class)
				.getDeletedCount();
	}

	// ----- 안 읽은 수 -----

	// 최상위 메시지 중 lastReadId보다 뒤이고, 내가 쓰지 않았고, 삭제되지 않은 것 (DB명세서 1-18)
	public long unreadCount(long channelId, long memberId, String lastReadId) {
		Criteria criteria = Criteria.where("channelId").is(channelId).and("parentId").is(null)
				.and("deletedAt").is(null).and("authorId").ne(memberId);
		if (lastReadId != null && ObjectId.isValid(lastReadId)) {
			criteria = criteria.and("_id").gt(new ObjectId(lastReadId));
		}
		return mongo.count(Query.query(criteria), ChatMessage.class);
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
		List<ChatMessageView> views = new ArrayList<>(messages.size());
		for (ChatMessage message : messages) {
			views.add(view(message, people));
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

	private static ChatMessageView view(ChatMessage message, Map<Long, TeamPersonResponse> people) {
		String id = message.getId().toHexString();
		String channelId = Long.toString(message.getChannelId());
		String parentId = message.getParentId() == null ? null : message.getParentId().toHexString();
		String lastReplyAt = KstFormats.of(message.getLastReplyAt());
		int replyCount = Math.max(message.getReplyCount(), 0);
		if (message.isDeleted()) {
			return new ChatMessageView(id, channelId, parentId, null, null, "", List.of(), false, replyCount,
					lastReplyAt, KstFormats.of(message.getCreatedAt()), null, true);
		}
		List<TeamPersonResponse> mentions = message.getMentions().stream().map(people::get)
				.filter(p -> p != null).toList();
		return new ChatMessageView(id, channelId, parentId,
				message.getAuthorId() == null ? null : people.get(message.getAuthorId()), message.getBot(),
				message.getContent(), mentions, message.isMentionAll(), replyCount, lastReplyAt,
				KstFormats.of(message.getCreatedAt()), KstFormats.of(message.getEditedAt()), false);
	}

	// 앞뒤 빈 칸 글자를 지우고(5-2-8), 비었거나 4000자(코드포인트)를 넘으면 INVALID_INPUT
	static String normalizeContent(String raw) {
		String content = InputRules.trimBlank(raw);
		if (content.isEmpty() || content.codePointCount(0, content.length()) > CONTENT_MAX_LENGTH) {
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
