package com.jandilog.chat.service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.hibernate.exception.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.jandilog.chat.attachment.service.ChatAttachmentService;
import com.jandilog.chat.domain.ChatChannel;
import com.jandilog.chat.domain.ChatChannelMute;
import com.jandilog.chat.domain.ChatReadState;
import com.jandilog.chat.dto.ChatChannelView;
import com.jandilog.chat.dto.ChatTeamChannelEvent;
import com.jandilog.chat.realtime.ChatRealtimePublisher;
import com.jandilog.chat.repository.ChatChannelMuteRepository;
import com.jandilog.chat.repository.ChatChannelRepository;
import com.jandilog.chat.repository.ChatReadStateRepository;
import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.time.KstFormats;
import com.jandilog.common.validation.InputRules;
import com.jandilog.team.repository.TeamRepository;

// 팀 채팅 채널 목록·생성·이름 변경·삭제(팀장만), 읽음 위치, 알림 끄기 (기능명세서 12장, DB명세서 1-17~1-19·4-7)
@Service
public class ChatChannelService {

	private static final Logger log = LoggerFactory.getLogger(ChatChannelService.class);

	static final int NAME_MAX_LENGTH = 20;
	// 팀당 채널 수 상한. 마이그레이션으로 생긴 '일반' 채널도 센다 (2026-12-10 사용자 결정)
	static final int CHANNEL_LIMIT = 50;
	private static final String NAME_UNIQUE_CONSTRAINT = "uk_chat_channel_name";

	private final ChatAccessService access;
	private final ChatChannelRepository channelRepository;
	private final ChatReadStateRepository readStateRepository;
	private final ChatChannelMuteRepository muteRepository;
	private final ChatMessageService messageService;
	private final ChatMessageQueryService messageQueryService;
	private final ChatAttachmentService attachmentService;
	private final ChatRealtimePublisher publisher;
	private final TeamRepository teamRepository;
	private final ApplicationEventPublisher events;
	private final TransactionTemplate tx;
	private final Clock clock;

	public ChatChannelService(ChatAccessService access, ChatChannelRepository channelRepository,
			ChatReadStateRepository readStateRepository, ChatChannelMuteRepository muteRepository,
			ChatMessageService messageService, ChatMessageQueryService messageQueryService,
			ChatAttachmentService attachmentService, ChatRealtimePublisher publisher,
			TeamRepository teamRepository, ApplicationEventPublisher events, PlatformTransactionManager txManager,
			Clock clock) {
		this.access = access;
		this.channelRepository = channelRepository;
		this.readStateRepository = readStateRepository;
		this.muteRepository = muteRepository;
		this.messageService = messageService;
		this.messageQueryService = messageQueryService;
		this.attachmentService = attachmentService;
		this.publisher = publisher;
		this.teamRepository = teamRepository;
		this.events = events;
		this.tx = new TransactionTemplate(txManager);
		this.clock = clock;
	}

	// 팀 채널 목록(만든 순서). 안 읽은 수·알림 끄기는 보는 사람 기준
	public List<ChatChannelView> teamChannels(long viewerId, long teamId) {
		List<ChatChannel> channels = tx.execute(status -> {
			access.requireCurrentMember(teamId, viewerId);
			return channelRepository.findByTeamIdOrderByIdAsc(teamId);
		});
		return views(viewerId, channels);
	}

	// 팀마다 모든 채널의 안 읽은 수를 더한다(알림을 끈 채널 포함). 지금 팀원이 아닌 팀은 결과에 없다
	public Map<Long, Integer> unreadCountsByTeam(long viewerId, Collection<Long> teamIds) {
		Set<Long> myTeams = new HashSet<>(teamIds);
		myTeams.retainAll(access.currentTeamIds(viewerId));
		if (myTeams.isEmpty()) {
			return Map.of();
		}
		Map<Long, Long> teamOfChannel = new HashMap<>();
		for (ChatChannel channel : channelRepository.findByTeamIdIn(myTeams)) {
			teamOfChannel.put(channel.getId(), channel.getTeamId());
		}
		Map<Long, Integer> sums = new HashMap<>();
		myTeams.forEach(teamId -> sums.put(teamId, 0));
		messageQueryService.unreadCounts(viewerId, teamOfChannel.keySet(), lastReadIds(viewerId, teamOfChannel.keySet()))
				.forEach((channelId, count) -> sums.merge(teamOfChannel.get(channelId), clampToInt(count),
						(a, b) -> clampToInt((long) a + b)));
		return sums;
	}

	// 팀을 만들 때 '일반' 채널을 함께 만든다 (구현 결정 '기본 채널')
	@Transactional(propagation = Propagation.MANDATORY)
	public ChatChannel createDefault(long teamId, LocalDateTime now) {
		return channelRepository.saveAndFlush(ChatChannel.create(teamId, ChatChannel.DEFAULT_NAME, now));
	}

	public ChatChannelView create(long leaderId, long teamId, String rawName) {
		String name = normalizeName(rawName);
		ChatChannel channel = saveUnique(() -> {
			// 동시에 만들어 상한을 넘지 않도록 팀 행을 잠그고 센다
			teamRepository.findByIdForUpdate(teamId);
			access.requireLeader(teamId, leaderId);
			if (channelRepository.countByTeamId(teamId) >= CHANNEL_LIMIT) {
				throw new ApiException(ErrorCode.CHAT_CHANNEL_LIMIT_EXCEEDED);
			}
			if (channelRepository.existsByTeamIdAndNameKey(teamId, ChatChannel.keyOf(name))) {
				throw new ApiException(ErrorCode.CHAT_CHANNEL_NAME_DUPLICATE);
			}
			return channelRepository.saveAndFlush(ChatChannel.create(teamId, name, now()));
		});
		publishTeamEvent(ChatTeamChannelEvent.CHANNEL_CREATED, channel);
		return views(leaderId, List.of(channel)).get(0);
	}

	// 대소문자만 바꾸는 이름 변경은 자기 이름과 겹쳐도 된다
	public ChatChannelView rename(long leaderId, long channelId, String rawName) {
		String name = normalizeName(rawName);
		ChatChannel channel = saveUnique(() -> {
			ChatChannel target = access.requireChannelLeader(channelId, leaderId);
			channelRepository.findByTeamIdAndNameKey(target.getTeamId(), ChatChannel.keyOf(name))
					.filter(other -> !other.getId().equals(target.getId()))
					.ifPresent(other -> {
						throw new ApiException(ErrorCode.CHAT_CHANNEL_NAME_DUPLICATE);
					});
			target.rename(name);
			return channelRepository.saveAndFlush(target);
		});
		publishTeamEvent(ChatTeamChannelEvent.CHANNEL_RENAMED, channel);
		return views(leaderId, List.of(channel)).get(0);
	}

	// 채널 삭제: PostgreSQL 행(읽음 위치·알림 끄기·레포 연결은 CASCADE)을 지운 뒤 Mongo 메시지와 첨부를 지운다.
	// Mongo 삭제가 실패해도 PostgreSQL은 되돌리지 않는다. 채널이 없어 아무도 못 본다 (DB명세서 4-7)
	public void delete(long leaderId, long channelId) {
		ChatChannel channel = tx.execute(status -> {
			ChatChannel target = access.requireChannelLeader(channelId, leaderId);
			channelRepository.delete(target);
			channelRepository.flush();
			return target;
		});
		try {
			messageService.deleteChannelMessages(channelId);
		} catch (RuntimeException e) {
			log.error("채널 메시지를 지우지 못했어요. 다시 지워야 해요. (channelId={})", channelId, e);
		}
		// 첨부 S3 객체는 채널 접두사째 뒤에서 지운다
		attachmentService.onChannelDeleted(channel.getTeamId(), channelId);
		publisher.toTeamChannels(channel.getTeamId(), new ChatTeamChannelEvent(ChatTeamChannelEvent.CHANNEL_DELETED,
				Long.toString(channel.getTeamId()), Long.toString(channelId), null, null));
	}

	// 읽음 위치를 그 메시지(이 채널의 최상위 메시지)까지 옮긴다. 앞으로만 간다. 옮겼으면 그 채널의 보통 알림도 읽음이 된다
	public ChatChannelView markRead(long memberId, long channelId, String messageId) {
		ChatChannel channel = access.requireChannelMember(channelId, memberId);
		String id = messageQueryService.requireTopLevelIn(channelId, messageId).getId().toHexString();
		Integer moved = tx.execute(status -> readStateRepository.advance(channelId, memberId, id, now()));
		if (moved != null && moved > 0) {
			events.publishEvent(new ChatChannelReadEvent(memberId, channelId, id));
		}
		return views(memberId, List.of(channel)).get(0);
	}

	public ChatChannelView setMuted(long memberId, long channelId, boolean muted) {
		ChatChannel channel = access.requireChannelMember(channelId, memberId);
		tx.executeWithoutResult(status -> {
			if (muted) {
				muteRepository.mute(channelId, memberId, now());
			} else {
				muteRepository.unmute(channelId, memberId);
			}
		});
		return views(memberId, List.of(channel)).get(0);
	}

	private List<ChatChannelView> views(long viewerId, List<ChatChannel> channels) {
		if (channels.isEmpty()) {
			return List.of();
		}
		List<Long> ids = channels.stream().map(ChatChannel::getId).toList();
		Set<Long> muted = new HashSet<>();
		for (ChatChannelMute mute : muteRepository.findByMemberIdAndChannelIdIn(viewerId, ids)) {
			muted.add(mute.getChannelId());
		}
		Map<Long, Long> unreadCounts = messageQueryService.unreadCounts(viewerId, ids, lastReadIds(viewerId, ids));
		List<ChatChannelView> views = new ArrayList<>(channels.size());
		for (ChatChannel channel : channels) {
			long unread = unreadCounts.getOrDefault(channel.getId(), 0L);
			views.add(new ChatChannelView(Long.toString(channel.getId()), Long.toString(channel.getTeamId()),
					channel.getName(), clampToInt(unread), muted.contains(channel.getId()),
					KstFormats.of(channel.getCreatedAt())));
		}
		return views;
	}

	private Map<Long, String> lastReadIds(long viewerId, Collection<Long> channelIds) {
		Map<Long, String> lastRead = new HashMap<>();
		if (!channelIds.isEmpty()) {
			for (ChatReadState state : readStateRepository.findByMemberIdAndChannelIdIn(viewerId, channelIds)) {
				lastRead.put(state.getChannelId(), state.getLastReadMessageId());
			}
		}
		return lastRead;
	}

	private static int clampToInt(long count) {
		return (int) Math.min(count, Integer.MAX_VALUE);
	}

	// 같은 이름이 동시에 들어오면 UNIQUE (team_id, name_key)가 막는다. 그 밖의 무결성 오류는 그대로 던진다 (C-07)
	private ChatChannel saveUnique(java.util.function.Supplier<ChatChannel> work) {
		try {
			return tx.execute(status -> work.get());
		} catch (DataIntegrityViolationException e) {
			if (isNameUniqueViolation(e)) {
				throw new ApiException(ErrorCode.CHAT_CHANNEL_NAME_DUPLICATE);
			}
			throw e;
		}
	}

	private static boolean isNameUniqueViolation(DataIntegrityViolationException e) {
		for (Throwable cause = e; cause != null; cause = cause.getCause()) {
			if (cause instanceof ConstraintViolationException violation) {
				return NAME_UNIQUE_CONSTRAINT.equalsIgnoreCase(violation.getConstraintName());
			}
		}
		return false;
	}

	private void publishTeamEvent(String type, ChatChannel channel) {
		publisher.toTeamChannels(channel.getTeamId(), new ChatTeamChannelEvent(type, Long.toString(channel.getTeamId()),
				Long.toString(channel.getId()), channel.getName(), KstFormats.of(channel.getCreatedAt())));
	}

	// 앞뒤 빈 칸 글자를 지우고(5-2-8), 비었으면 CHAT_CHANNEL_NAME_REQUIRED.
	// 20자(코드포인트) 초과, 제어 문자(C-07), 중복 검사 키가 컬럼 길이를 넘으면 INVALID_INPUT
	static String normalizeName(String raw) {
		String name = InputRules.trimBlank(raw);
		if (name.isEmpty()) {
			throw new ApiException(ErrorCode.CHAT_CHANNEL_NAME_REQUIRED);
		}
		if (name.codePointCount(0, name.length()) > NAME_MAX_LENGTH || InputRules.hasControlChar(name, false)) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		String key = ChatChannel.keyOf(name);
		if (key.isEmpty()) {
			throw new ApiException(ErrorCode.CHAT_CHANNEL_NAME_REQUIRED);
		}
		if (key.length() > ChatChannel.NAME_KEY_MAX_LENGTH) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		return name;
	}

	private LocalDateTime now() {
		return LocalDateTime.now(clock).truncatedTo(ChronoUnit.SECONDS);
	}

}
