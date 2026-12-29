package com.jandilog.chat.service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.bson.Document;
import org.bson.types.ObjectId;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import com.jandilog.chat.domain.ChatMessage;
import com.jandilog.chat.dto.ChatMessagePage;
import com.jandilog.chat.dto.ChatMessageView;
import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.pagination.CursorCodec;

// 팀 채팅 메시지 읽기: 채널 목록·스레드·메시지 하나·안 읽은 수 (기능명세서 12장, DB명세서 3-3)
@Service
public class ChatMessageQueryService {

	private final ChatAccessService access;
	private final MongoTemplate mongo;
	private final ChatMessageViews views;

	public ChatMessageQueryService(ChatAccessService access, MongoTemplate mongo, ChatMessageViews views) {
		this.access = access;
		this.mongo = mongo;
		this.views = views;
	}

	// ----- 목록·스레드 -----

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
		return views.of(message);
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
		return new ChatMessagePage(views.of(rows), moreNext ? cursorOf(rows.getLast()) : null,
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
		ChatMessage message = mongo.findById(ChatMessageRules.parseId(messageId), ChatMessage.class);
		if (message == null || message.getChannelId() != channelId || message.isReply()) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		return message;
	}

	// ----- 내부 -----

	// 보이는 메시지: 삭제되지 않았거나, 답글이 남은 최상위 메시지
	ChatMessage requireVisible(String messageId) {
		ChatMessage message = mongo.findById(ChatMessageRules.parseId(messageId), ChatMessage.class);
		if (message == null || (message.isDeleted() && (message.isReply() || message.getReplyCount() <= 0))) {
			throw new ApiException(ErrorCode.NOT_FOUND);
		}
		return message;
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
