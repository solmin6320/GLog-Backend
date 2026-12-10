package com.jandilog.notification.service;

import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.bson.types.ObjectId;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.pagination.CursorCodec;
import com.jandilog.common.pagination.CursorPage;
import com.jandilog.common.pagination.PageSlice;
import com.jandilog.common.time.KstFormats;
import com.jandilog.notification.domain.Notification;
import com.jandilog.notification.domain.NotificationType;
import com.jandilog.notification.dto.NotificationResponse;
import com.jandilog.team.domain.Team;
import com.jandilog.team.domain.TeamMember;
import com.jandilog.team.repository.TeamMemberRepository;
import com.jandilog.team.repository.TeamRepository;

// 사이트 안 알림 만들기·목록·읽음 (기능명세서 12장, DB명세서 3-4)
@Service
public class NotificationService {

	static final int PREVIEW_MAX_LENGTH = 100;
	// 한 번에 읽음 처리할 수 있는 알림 수
	static final int MARK_READ_MAX_IDS = 100;

	private final MongoTemplate mongo;
	private final TeamMemberRepository teamMemberRepository;
	private final TeamRepository teamRepository;
	private final JdbcTemplate jdbc;
	private final Clock clock;

	public NotificationService(MongoTemplate mongo, TeamMemberRepository teamMemberRepository,
			TeamRepository teamRepository, JdbcTemplate jdbc, Clock clock) {
		this.mongo = mongo;
		this.teamMemberRepository = teamMemberRepository;
		this.teamRepository = teamRepository;
		this.jdbc = jdbc;
		this.clock = clock;
	}

	// 메시지 하나로 알림을 만든다. 받는 사람이 없으면 빈 목록
	public List<Notification> createFor(ChatMessageNotice notice) {
		List<Long> members = teamMemberRepository.findByTeamIdAndLeftAtIsNullOrderByJoinedAtAscIdAsc(notice.teamId())
				.stream().map(TeamMember::getMemberId).toList();
		if (members.isEmpty()) {
			return List.of();
		}
		Map<Long, NotificationType> targets = NotificationTargets.decide(notice, members,
				mutedMembers(notice.channelId()));
		if (targets.isEmpty()) {
			return List.of();
		}
		Instant now = clock.instant();
		ObjectId messageId = new ObjectId(notice.messageId());
		ObjectId parentId = notice.parentId() == null ? null : new ObjectId(notice.parentId());
		String preview = preview(notice.preview());
		List<Notification> created = new ArrayList<>();
		targets.forEach((memberId, type) -> created.add(Notification.create(memberId, type, notice.teamId(),
				notice.channelId(), messageId, parentId, notice.authorId(), preview, now)));
		return new ArrayList<>(mongo.insertAll(created));
	}

	// 내 알림 목록. 최신순 커서 20개
	public CursorPage<NotificationResponse> findPage(long memberId, String cursor) {
		Criteria criteria = where("memberId").is(memberId);
		String before = CursorCodec.decode(cursor);
		if (before != null) {
			criteria = criteria.and("_id").lt(objectId(before));
		}
		List<Notification> fetched = mongo.find(query(criteria).with(Sort.by(Sort.Direction.DESC, "_id"))
				.limit(CursorCodec.PAGE_SIZE + 1), Notification.class);
		PageSlice<Notification> slice = PageSlice.of(fetched, n -> CursorCodec.encode(n.getId().toHexString()));
		Set<Long> myTeams = teamMemberRepository.findByMemberIdAndLeftAtIsNullOrderByJoinedAtAscIdAsc(memberId)
				.stream().map(TeamMember::getTeamId).collect(Collectors.toSet());
		Map<Long, String> teamNames = teamNames(slice.rows().stream().map(Notification::getTeamId)
				.filter(myTeams::contains).collect(Collectors.toSet()));
		List<NotificationResponse> items = slice.rows().stream()
				.map(n -> myTeams.contains(n.getTeamId()) ? toResponse(n, teamNames.get(n.getTeamId()))
						: hidden(n))
				.toList();
		return new CursorPage<>(items, slice.nextCursor());
	}

	public long unreadCount(long memberId) {
		return mongo.count(query(where("memberId").is(memberId).and("readAt").is(null)), Notification.class);
	}

	// 내 알림 중 고른 것을 읽음으로. 남의 알림 id는 건너뛴다. 남은 안 읽은 수를 돌려준다
	public long markRead(long memberId, List<String> ids) {
		if (ids == null || ids.size() > MARK_READ_MAX_IDS) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		Set<ObjectId> objectIds = new HashSet<>();
		for (String id : ids) {
			objectIds.add(objectId(id));
		}
		if (!objectIds.isEmpty()) {
			markRead(where("memberId").is(memberId).and("_id").in(objectIds).and("readAt").is(null));
		}
		return unreadCount(memberId);
	}

	public long markAllRead(long memberId) {
		markRead(where("memberId").is(memberId).and("readAt").is(null));
		return unreadCount(memberId);
	}

	// 새로 만든 알림을 받는 사람(지금 팀원)에게 보낼 모양으로
	public NotificationResponse toPushResponse(Notification notification) {
		return toResponse(notification, teamNames(Set.of(notification.getTeamId())).get(notification.getTeamId()));
	}

	private void markRead(Criteria criteria) {
		mongo.updateMulti(new Query(criteria), new Update().set("readAt", clock.instant()), Notification.class);
	}

	// 채널 알림을 끈 회원 (DB명세서 1-19)
	private Set<Long> mutedMembers(long channelId) {
		return new HashSet<>(jdbc.queryForList("select member_id from chat_channel_mute where channel_id = ?",
				Long.class, channelId));
	}

	private Map<Long, String> teamNames(Set<Long> teamIds) {
		if (teamIds.isEmpty()) {
			return Map.of();
		}
		return teamRepository.findByIdIn(teamIds).stream()
				.collect(Collectors.toMap(Team::getId, Team::getName, (a, b) -> a));
	}

	private static NotificationResponse toResponse(Notification n, String teamName) {
		return new NotificationResponse(n.getId().toHexString(), n.getType(), true, n.getTeamId(), teamName,
				n.getChannelId(), hex(n.getMessageId()), hex(n.getParentId()), n.getActorId(), n.getPreview(),
				KstFormats.of(n.getCreatedAt()), n.getReadAt() != null);
	}

	// 지금 그 팀원이 아니면 내용 대신 볼 수 없는 알림으로
	private static NotificationResponse hidden(Notification n) {
		return new NotificationResponse(n.getId().toHexString(), n.getType(), false, null, null, null, null, null,
				null, null, KstFormats.of(n.getCreatedAt()), n.getReadAt() != null);
	}

	static String preview(String raw) {
		if (raw == null) {
			return "";
		}
		if (raw.codePointCount(0, raw.length()) <= PREVIEW_MAX_LENGTH) {
			return raw;
		}
		return raw.substring(0, raw.offsetByCodePoints(0, PREVIEW_MAX_LENGTH));
	}

	private static ObjectId objectId(String raw) {
		if (raw == null || !ObjectId.isValid(raw.strip())) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		return new ObjectId(raw.strip());
	}

	private static String hex(ObjectId id) {
		return id == null ? null : id.toHexString();
	}

}
