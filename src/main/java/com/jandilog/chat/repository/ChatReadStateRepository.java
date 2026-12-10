package com.jandilog.chat.repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.jandilog.chat.domain.ChatMemberKey;
import com.jandilog.chat.domain.ChatReadState;

public interface ChatReadStateRepository extends JpaRepository<ChatReadState, ChatMemberKey> {

	List<ChatReadState> findByMemberIdAndChannelIdIn(long memberId, Collection<Long> channelIds);

	// 읽음 위치는 앞으로만 간다 (DB명세서 1-18). ObjectId 16진수(소문자 24자)는 바이트 순 비교가 생성 순서와 같다
	@Modifying(flushAutomatically = true, clearAutomatically = true)
	@Query(value = """
			insert into chat_read_state (channel_id, member_id, last_read_message_id, updated_at)
			values (:channelId, :memberId, :messageId, :now)
			on conflict (channel_id, member_id) do update
			  set last_read_message_id = excluded.last_read_message_id, updated_at = excluded.updated_at
			  where chat_read_state.last_read_message_id collate "C" < excluded.last_read_message_id collate "C"
			""", nativeQuery = true)
	int advance(@Param("channelId") long channelId, @Param("memberId") long memberId,
			@Param("messageId") String messageId, @Param("now") LocalDateTime now);

}
