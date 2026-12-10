package com.jandilog.chat.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.jandilog.chat.domain.ChatChannel;

public interface ChatChannelRepository extends JpaRepository<ChatChannel, Long> {

	// 팀 채널 목록: 만든 순서
	List<ChatChannel> findByTeamIdOrderByIdAsc(long teamId);

	Optional<ChatChannel> findByTeamIdAndNameKey(long teamId, String nameKey);

	boolean existsByTeamIdAndNameKey(long teamId, String nameKey);

}
