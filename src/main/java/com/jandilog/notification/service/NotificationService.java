package com.jandilog.notification.service;

import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import org.bson.Document;
import org.bson.types.ObjectId;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import com.jandilog.chat.domain.ChatChannel;
import com.jandilog.chat.domain.ChatChannelMute;
import com.jandilog.chat.repository.ChatChannelMuteRepository;
import com.jandilog.chat.repository.ChatChannelRepository;
import com.jandilog.chat.repository.ChatReadStateRepository;
import com.jandilog.chat.service.ChatMessageCreatedEvent;
import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.pagination.CursorCodec;
import com.jandilog.common.pagination.CursorPage;
import com.jandilog.common.pagination.PageSlice;
import com.jandilog.common.time.KstFormats;
import com.jandilog.member.domain.Member;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.notification.domain.Notification;
import com.jandilog.notification.domain.NotificationType;
import com.jandilog.notification.dto.NotificationPush;
import com.jandilog.notification.dto.NotificationResponse;
import com.jandilog.post.dto.BoardAuthor;
import com.jandilog.post.service.BoardAuthorService;
import com.jandilog.team.domain.Team;
import com.jandilog.team.domain.TeamMember;
import com.jandilog.team.repository.TeamMemberRepository;
import com.jandilog.team.repository.TeamRepository;

// 사이트 안 알림 만들기·목록·읽음 (기능명세서 12장, DB명세서 3-4)
@Service
public class NotificationService {

	static final int PREVIEW_MAX_LENGTH = 100;
	// 지운 메시지·채널의 알림 preview (2026-12-12 사용자 결정, A-03)
	public static final String DELETED_PREVIEW = "삭제된 메시지예요";
	// 팀장이 됐어요 알림 문구 (기능명세서 2장, 2026-12-14)
	public static final String TEAM_LEADER_ASSIGNED_PREVIEW = "팀장이 됐어요";
	// 한 번에 읽음 처리할 수 있는 알림 수
	static final int MARK_READ_MAX_IDS = 100;
	// 채널을 읽으면 함께 읽음이 되는 알림. 나를 부른 멘션과 답글 알림은 남는다 (2026-12-29 사용자 결정)
	private static final Set<NotificationType> READ_WITH_CHANNEL = Set.of(NotificationType.CHANNEL_MESSAGE,
			NotificationType.BOT);

	private final MongoTemplate mongo;
	private final TeamMemberRepository teamMemberRepository;
	private final TeamRepository teamRepository;
	private final ChatChannelRepository channelRepository;
	private final ChatChannelMuteRepository muteRepository;
	private final ChatReadStateRepository readStateRepository;
	private final MemberRepository memberRepository;
	private final BoardAuthorService authorService;
	private final Clock clock;

	public NotificationService(MongoTemplate mongo, TeamMemberRepository teamMemberRepository,
			TeamRepository teamRepository, ChatChannelRepository channelRepository,
			ChatChannelMuteRepository muteRepository, ChatReadStateRepository readStateRepository,
			MemberRepository memberRepository, BoardAuthorService authorService, Clock clock) {
		this.mongo = mongo;
		this.teamMemberRepository = teamMemberRepository;
		this.teamRepository = teamRepository;
		this.channelRepository = channelRepository;
		this.muteRepository = muteRepository;
		this.readStateRepository = readStateRepository;
		this.memberRepository = memberRepository;
		this.authorService = authorService;
		this.clock = clock;
	}

	// 메시지 하나로 알림을 만든다. 받는 사람이 없으면 빈 목록
	public List<Notification> createFor(ChatMessageCreatedEvent notice) {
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
				notice.channelId(), messageId, parentId, notice.authorId(), preview, notice.newsKind(), now)));
		List<Notification> saved = new ArrayList<>(mongo.insertAll(created));
		// 받는 사람을 고른 뒤 팀을 나간 회원의 알림은 읽음으로 바꾸고 보내지 않는다.
		// 나가기 정리(커밋 뒤 markTeamRead)가 저장보다 먼저 끝난 경합에서 볼 수 없는 안 읽은 알림이 남던 문제 (S2-C08)
		Set<Long> stillMembers = currentMembers(notice.teamId());
		List<Long> left = targets.keySet().stream().filter(memberId -> !stillMembers.contains(memberId)).toList();
		if (!left.isEmpty()) {
			markTeamRead(notice.teamId(), left);
			saved.removeIf(n -> left.contains(n.getMemberId()));
		}
		markAlreadyRead(notice, saved);
		return saved;
	}

	// 알림보다 먼저 채널에서 읽은 메시지의 알림을 읽음으로. 저장한 뒤에 읽음 위치를 봐야 동시에 읽은 것도 놓치지 않는다
	private void markAlreadyRead(ChatMessageCreatedEvent notice, List<Notification> saved) {
		List<Notification> candidates = saved.stream().filter(n -> READ_WITH_CHANNEL.contains(n.getType())).toList();
		if (candidates.isEmpty()) {
			return;
		}
		Set<Long> readers = new HashSet<>(
				readStateRepository.findMemberIdsReadUpTo(notice.channelId(), notice.messageId()));
		List<Notification> read = candidates.stream().filter(n -> readers.contains(n.getMemberId())).toList();
		if (read.isEmpty()) {
			return;
		}
		markRead(where("_id").in(read.stream().map(Notification::getId).toList()).and("readAt").is(null));
		Instant now = clock.instant();
		read.forEach(n -> n.markRead(now));
	}

	// 팀장이 된 회원에게 알림 하나를 만든다. 그사이 그 팀을 나갔거나 팀이 지워졌으면 만들지 않는다
	public Optional<Notification> createTeamLeaderAssigned(long teamId, long memberId) {
		if (!teamMemberRepository.existsByTeamIdAndMemberIdAndLeftAtIsNull(teamId, memberId)) {
			return Optional.empty();
		}
		return Optional.of(mongo.insert(
				Notification.teamLeaderAssigned(memberId, teamId, TEAM_LEADER_ASSIGNED_PREVIEW, clock.instant())));
	}

	// 리뷰 알림을 GitHub id가 같은 지금 팀원에게 하나씩 만든다 (기능명세서 12장 '리뷰 기다리는 PR')
	public List<Notification> createReview(NotificationType type, long teamId, long pullRequestId, String label,
			String url, Collection<Long> githubIds) {
		Set<Long> current = currentMembers(teamId);
		Instant now = clock.instant();
		List<Notification> created = memberRepository.findByStatusAndGithubIdIn(MemberStatus.ACTIVE, githubIds).stream()
				.map(Member::getId).filter(current::contains)
				.map(memberId -> Notification.review(type, memberId, teamId, pullRequestId, url, preview(label), now))
				.toList();
		return created.isEmpty() ? created : List.copyOf(mongo.insertAll(created));
	}

	// 리뷰했거나 부탁이 풀렸거나 PR이 닫힌 사람의 리뷰 알림을 읽음으로. 바뀐 회원을 돌려준다
	public List<Long> markReviewDone(long pullRequestId, Collection<Long> githubIds) {
		return memberRepository.findByStatusAndGithubIdIn(MemberStatus.ACTIVE, githubIds).stream().map(Member::getId)
				.filter(memberId -> markRead(where("memberId").is(memberId).and("readAt").is(null).and("pullRequestId")
						.is(pullRequestId)) > 0)
				.toList();
	}

	// 알림 하나를 받는 사람에게 보낼 모양으로
	public NotificationPush toPush(Notification n) {
		String teamName = teamNames(Set.of(n.getTeamId())).get(n.getTeamId());
		String channelName = n.getChannelId() == null ? null
				: channelNames(Set.of(n.getChannelId())).get(n.getChannelId());
		return new NotificationPush(toResponse(n, teamName, channelName, null), unreadCount(n.getMemberId()));
	}

	private Set<Long> currentMembers(long teamId) {
		return teamMemberRepository.findByTeamIdAndLeftAtIsNullOrderByJoinedAtAscIdAsc(teamId).stream()
				.map(TeamMember::getMemberId).collect(Collectors.toSet());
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
		List<Notification> visible = slice.rows().stream().filter(n -> myTeams.contains(n.getTeamId())).toList();
		Map<Long, String> teamNames = teamNames(
				visible.stream().map(Notification::getTeamId).collect(Collectors.toSet()));
		Map<Long, String> channelNames = channelNames(visible.stream().map(Notification::getChannelId)
				.filter(Objects::nonNull).collect(Collectors.toSet()));
		List<NotificationResponse> items = slice.rows().stream()
				.map(n -> myTeams.contains(n.getTeamId())
						? toResponse(n, teamNames.get(n.getTeamId()),
								n.getChannelId() == null ? null : channelNames.get(n.getChannelId()), null)
						: hidden(n))
				.toList();
		return new CursorPage<>(items, slice.nextCursor());
	}

	public long unreadCount(long memberId) {
		return mongo.count(query(where("memberId").is(memberId).and("readAt").is(null)), Notification.class);
	}

	// 여러 회원의 안 읽은 수를 집계 한 번으로 센다 (A-02). 결과에 없는 회원은 0
	public Map<Long, Long> unreadCounts(Collection<Long> memberIds) {
		if (memberIds.isEmpty()) {
			return Map.of();
		}
		Aggregation aggregation = Aggregation.newAggregation(
				Aggregation.match(where("memberId").in(memberIds).and("readAt").is(null)),
				Aggregation.group("memberId").count().as("count"));
		Map<Long, Long> counts = new HashMap<>();
		for (Document row : mongo.aggregate(aggregation, Notification.class, Document.class)) {
			counts.put(((Number) row.get("_id")).longValue(), ((Number) row.get("count")).longValue());
		}
		return counts;
	}

	// 고친 메시지를 가리키는 알림의 preview를 새 본문 앞 100자로 (A-03)
	public void updatePreview(String messageId, String content) {
		// 삭제가 먼저 처리됐으면 지운 표시를 되돌리지 않는다 (P-05)
		setPreview(where("messageId").is(new ObjectId(messageId)).and("preview").ne(DELETED_PREVIEW), preview(content));
	}

	// 지운 메시지(답글이면 그 답글)를 가리키는 알림의 preview를 지운 표시로 (A-03)
	public void markMessageDeleted(String messageId) {
		setPreview(where("messageId").is(new ObjectId(messageId)), DELETED_PREVIEW);
	}

	// 지운 채널의 알림 preview를 모두 지운 표시로 (A-03)
	public void markChannelDeleted(long channelId) {
		setPreview(where("channelId").is(channelId), DELETED_PREVIEW);
	}

	private void setPreview(Criteria criteria, String preview) {
		mongo.updateMulti(new Query(criteria), new Update().set("preview", preview), Notification.class);
	}

	// 내 알림 중 고른 것을 읽음으로. 남의 알림 id는 건너뛴다. 바꾼 수를 돌려준다
	public long markRead(long memberId, List<String> ids) {
		if (ids == null || ids.size() > MARK_READ_MAX_IDS) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		Set<ObjectId> objectIds = new HashSet<>();
		for (String id : ids) {
			objectIds.add(objectId(id));
		}
		if (objectIds.isEmpty()) {
			return 0;
		}
		return markRead(where("memberId").is(memberId).and("_id").in(objectIds).and("readAt").is(null));
	}

	// 팀을 나간(탈퇴·추방·팀 삭제) 회원의 그 팀 알림을 읽음으로. 볼 수 없는 알림이 안 읽은 수에 남지 않게 한다 (S2-C08)
	public void markTeamRead(long teamId, Collection<Long> memberIds) {
		if (!memberIds.isEmpty()) {
			markRead(where("memberId").in(memberIds).and("teamId").is(teamId).and("readAt").is(null));
		}
	}

	// 그 채널에서 읽은 메시지까지의 보통 메시지·이슈 소식 알림을 읽음으로. 바꾼 수를 돌려준다
	public long markChannelRead(long memberId, long channelId, String messageId) {
		return markRead(where("memberId").is(memberId).and("readAt").is(null).and("channelId").is(channelId)
				.and("type").in(READ_WITH_CHANNEL).and("messageId").lte(new ObjectId(messageId)));
	}

	// 그 스레드에서 읽은 답글까지의 답글 알림을 읽음으로. 답글 속 멘션은 남는다. 바꾼 수를 돌려준다
	public long markThreadRead(long memberId, String messageId, String replyId) {
		return markRead(where("memberId").is(memberId).and("readAt").is(null).and("type")
				.is(NotificationType.THREAD_REPLY).and("parentId").is(objectId(messageId)).and("messageId")
				.lte(objectId(replyId)));
	}

	// 내 알림을 모두 읽음으로. 바꾼 수를 돌려준다
	public long markAllRead(long memberId) {
		return markRead(where("memberId").is(memberId).and("readAt").is(null));
	}

	// 한 메시지로 새로 만든 알림을 받는 사람(지금 팀원)에게 보낼 모양으로. 팀·채널은 모두 같다
	public Map<Long, NotificationPush> toPushes(List<Notification> created) {
		Map<Long, NotificationPush> pushes = new LinkedHashMap<>();
		if (created.isEmpty()) {
			return pushes;
		}
		Notification first = created.get(0);
		String teamName = teamNames(Set.of(first.getTeamId())).get(first.getTeamId());
		String channelName = channelNames(Set.of(first.getChannelId())).get(first.getChannelId());
		// 한 메시지의 알림이라 보낸 사람이 모두 같다. 봇이면 null
		BoardAuthor actor = first.getActorId() == null ? null
				: authorService.findByIds(Set.of(first.getActorId())).get(first.getActorId());
		Map<Long, Long> unread = unreadCounts(created.stream().map(Notification::getMemberId).toList());
		for (Notification n : created) {
			pushes.put(n.getMemberId(), new NotificationPush(toResponse(n, teamName, channelName, actor),
					unread.getOrDefault(n.getMemberId(), 0L)));
		}
		return pushes;
	}

	private long markRead(Criteria criteria) {
		return mongo.updateMulti(new Query(criteria), new Update().set("readAt", clock.instant()), Notification.class)
				.getModifiedCount();
	}

	// 채널 알림을 끈 회원 (DB명세서 1-19)
	private Set<Long> mutedMembers(long channelId) {
		return muteRepository.findByChannelId(channelId).stream().map(ChatChannelMute::getMemberId)
				.collect(Collectors.toSet());
	}

	private Map<Long, String> teamNames(Set<Long> teamIds) {
		if (teamIds.isEmpty()) {
			return Map.of();
		}
		return teamRepository.findByIdIn(teamIds).stream()
				.collect(Collectors.toMap(Team::getId, Team::getName, (a, b) -> a));
	}

	// 지운 채널의 알림이면 채널 이름이 null
	private Map<Long, String> channelNames(Set<Long> channelIds) {
		if (channelIds.isEmpty()) {
			return Map.of();
		}
		return channelRepository.findAllById(channelIds).stream()
				.collect(Collectors.toMap(ChatChannel::getId, ChatChannel::getName, (a, b) -> a));
	}

	private static NotificationResponse toResponse(Notification n, String teamName, String channelName,
			BoardAuthor actor) {
		return new NotificationResponse(n.getId().toHexString(), n.getType(), true, n.getTeamId(), teamName,
				n.getChannelId(), channelName, hex(n.getMessageId()), hex(n.getParentId()), n.getActorId(), actor,
				n.getPreview(), n.getUrl(), n.getNewsKind(), KstFormats.of(n.getCreatedAt()), n.getReadAt() != null);
	}

	// 지금 그 팀원이 아니면 내용 대신 볼 수 없는 알림으로
	private static NotificationResponse hidden(Notification n) {
		return new NotificationResponse(n.getId().toHexString(), n.getType(), false, null, null, null, null, null,
				null, null, null, null, null, null, KstFormats.of(n.getCreatedAt()), n.getReadAt() != null);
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
