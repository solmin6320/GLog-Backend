package com.jandilog.chat.repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.jandilog.chat.domain.ChatChannelMute;
import com.jandilog.chat.domain.ChatMemberKey;

public interface ChatChannelMuteRepository extends JpaRepository<ChatChannelMute, ChatMemberKey> {

	List<ChatChannelMute> findByMemberIdAndChannelIdIn(long memberId, Collection<Long> channelIds);

	// 이 채널 알림을 끈 회원
	List<ChatChannelMute> findByChannelId(long channelId);

	boolean existsByChannelIdAndMemberId(long channelId, long memberId);

	@Modifying(flushAutomatically = true, clearAutomatically = true)
	@Query(value = """
			insert into chat_channel_mute (channel_id, member_id, created_at)
			values (:channelId, :memberId, :now)
			on conflict (channel_id, member_id) do nothing
			""", nativeQuery = true)
	int mute(@Param("channelId") long channelId, @Param("memberId") long memberId, @Param("now") LocalDateTime now);

	@Modifying(flushAutomatically = true, clearAutomatically = true)
	@Query("delete from ChatChannelMute m where m.channelId = :channelId and m.memberId = :memberId")
	int unmute(@Param("channelId") long channelId, @Param("memberId") long memberId);

}
