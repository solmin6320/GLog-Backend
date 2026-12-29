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

	// 그 메시지까지 이미 읽은 회원
	@Query(value = """
			select member_id from chat_read_state
			where channel_id = :channelId and last_read_message_id collate "C" >= :messageId collate "C"
			""", nativeQuery = true)
	List<Long> findMemberIdsReadUpTo(@Param("channelId") long channelId, @Param("messageId") String messageId);

	// 읽음 위치는 앞으로만 간다 (DB명세서 1-18). 옮겼으면 1, 이미 더 뒤면 0. ObjectId 16진수(소문자 24자)는 바이트 순 비교가 생성 순서와 같다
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
