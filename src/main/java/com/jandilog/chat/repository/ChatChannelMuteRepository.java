package com.jandilog.chat.repository;

import java.util.Collection;
import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

import com.jandilog.chat.domain.ChatChannelMute;
import com.jandilog.chat.domain.ChatMemberKey;

public interface ChatChannelMuteRepository extends JpaRepository<ChatChannelMute, ChatMemberKey> {

	List<ChatChannelMute> findByMemberIdAndChannelIdIn(long memberId, Collection<Long> channelIds);

	// 이 채널 알림을 끈 회원
	List<ChatChannelMute> findByChannelId(long channelId);

	boolean existsByChannelIdAndMemberId(long channelId, long memberId);

}
