package com.jandilog.chat.repository;

import java.util.Collection;
import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

import com.jandilog.chat.domain.ChatMemberKey;
import com.jandilog.chat.domain.ChatReadState;

public interface ChatReadStateRepository extends JpaRepository<ChatReadState, ChatMemberKey> {

	List<ChatReadState> findByMemberIdAndChannelIdIn(long memberId, Collection<Long> channelIds);

}
