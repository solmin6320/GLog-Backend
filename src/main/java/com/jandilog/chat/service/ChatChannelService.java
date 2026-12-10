package com.jandilog.chat.service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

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

// 팀 채팅 채널 목록·생성·이름 변경·삭제(팀장만), 읽음 위치, 알림 끄기 (기능명세서 12장, DB명세서 1-17~1-19·4-7)
@Service
public class ChatChannelService {

	private static final Logger log = LoggerFactory.getLogger(ChatChannelService.class);

	static final int NAME_MAX_LENGTH = 20;

	private final ChatAccessService access;
	private final ChatChannelRepository channelRepository;
	private final ChatReadStateRepository readStateRepository;
	private final ChatChannelMuteRepository muteRepository;
	private final ChatMessageService messageService;
	private final ChatRealtimePublisher publisher;
	private final TransactionTemplate tx;
	private final Clock clock;

	public ChatChannelService(ChatAccessService access, ChatChannelRepository channelRepository,
			ChatReadStateRepository readStateRepository, ChatChannelMuteRepository muteRepository,
			ChatMessageService messageService, ChatRealtimePublisher publisher, PlatformTransactionManager txManager,
			Clock clock) {
		this.access = access;
		this.channelRepository = channelRepository;
		this.readStateRepository = readStateRepository;
		this.muteRepository = muteRepository;
		this.messageService = messageService;
		this.publisher = publisher;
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

	// 팀을 만들 때 '일반' 채널을 함께 만든다 (구현 결정 '기본 채널')
	@Transactional(propagation = Propagation.MANDATORY)
	public ChatChannel createDefault(long teamId, LocalDateTime now) {
		return channelRepository.saveAndFlush(ChatChannel.create(teamId, ChatChannel.DEFAULT_NAME, now));
	}

	public ChatChannelView create(long leaderId, long teamId, String rawName) {
		String name = normalizeName(rawName);
		ChatChannel channel = saveUnique(() -> {
			access.requireLeader(teamId, leaderId);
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

	// 채널 삭제: PostgreSQL 행(읽음 위치·알림 끄기·레포 연결은 CASCADE)을 지운 뒤 Mongo 메시지를 지운다.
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
		publisher.toTeamChannels(channel.getTeamId(), new ChatTeamChannelEvent(ChatTeamChannelEvent.CHANNEL_DELETED,
				Long.toString(channel.getTeamId()), Long.toString(channelId), null, null));
	}

	// 읽음 위치를 그 메시지(이 채널의 최상위 메시지)까지 옮긴다. 앞으로만 간다
	public ChatChannelView markRead(long memberId, long channelId, String messageId) {
		ChatChannel channel = access.requireChannelMember(channelId, memberId);
		String id = messageService.requireTopLevelIn(channelId, messageId).getId().toHexString();
		tx.executeWithoutResult(status -> readStateRepository.advance(channelId, memberId, id, now()));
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
		Map<Long, String> lastRead = new HashMap<>();
		for (ChatReadState state : readStateRepository.findByMemberIdAndChannelIdIn(viewerId, ids)) {
			lastRead.put(state.getChannelId(), state.getLastReadMessageId());
		}
		Set<Long> muted = new HashSet<>();
		for (ChatChannelMute mute : muteRepository.findByMemberIdAndChannelIdIn(viewerId, ids)) {
			muted.add(mute.getChannelId());
		}
		List<ChatChannelView> views = new ArrayList<>(channels.size());
		for (ChatChannel channel : channels) {
			long unread = messageService.unreadCount(channel.getId(), viewerId, lastRead.get(channel.getId()));
			views.add(new ChatChannelView(Long.toString(channel.getId()), Long.toString(channel.getTeamId()),
					channel.getName(), (int) Math.min(unread, Integer.MAX_VALUE), muted.contains(channel.getId()),
					KstFormats.of(channel.getCreatedAt())));
		}
		return views;
	}

	// 같은 이름이 동시에 들어오면 UNIQUE (team_id, name_key)가 막는다
	private ChatChannel saveUnique(java.util.function.Supplier<ChatChannel> work) {
		try {
			return tx.execute(status -> work.get());
		} catch (DataIntegrityViolationException e) {
			throw new ApiException(ErrorCode.CHAT_CHANNEL_NAME_DUPLICATE);
		}
	}

	private void publishTeamEvent(String type, ChatChannel channel) {
		publisher.toTeamChannels(channel.getTeamId(), new ChatTeamChannelEvent(type, Long.toString(channel.getTeamId()),
				Long.toString(channel.getId()), channel.getName(), KstFormats.of(channel.getCreatedAt())));
	}

	// 앞뒤 빈 칸 글자를 지우고(5-2-8), 비었으면 CHAT_CHANNEL_NAME_REQUIRED, 20자(코드포인트)를 넘으면 INVALID_INPUT
	static String normalizeName(String raw) {
		String name = InputRules.trimBlank(raw);
		if (name.isEmpty()) {
			throw new ApiException(ErrorCode.CHAT_CHANNEL_NAME_REQUIRED);
		}
		if (name.codePointCount(0, name.length()) > NAME_MAX_LENGTH) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		return name;
	}

	private LocalDateTime now() {
		return LocalDateTime.now(clock).truncatedTo(ChronoUnit.SECONDS);
	}

}
