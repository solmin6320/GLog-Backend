package com.jandilog.chat.repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.jandilog.chat.domain.ChatChannel;

public interface ChatChannelRepository extends JpaRepository<ChatChannel, Long> {

	// 팀 채널 목록: 만든 순서
	List<ChatChannel> findByTeamIdOrderByIdAsc(long teamId);

	List<ChatChannel> findByTeamIdIn(Collection<Long> teamIds);

	Optional<ChatChannel> findByTeamIdAndNameKey(long teamId, String nameKey);

	boolean existsByTeamIdAndNameKey(long teamId, String nameKey);

	long countByTeamId(long teamId);

	// 채널이 있고, 그 팀이 삭제되지 않았고, 회원이 ACTIVE이고 지금 그 팀의 팀원인가 (웹소켓 구독 검사, 쿼리 한 번)
	@Query("""
			select count(c) > 0 from ChatChannel c, Team t, TeamMember tm, Member m
			where c.id = :channelId and t.id = c.teamId and t.deletedAt is null
			and tm.teamId = t.id and tm.memberId = :memberId and tm.leftAt is null
			and m.id = tm.memberId and m.status = com.jandilog.member.domain.MemberStatus.ACTIVE""")
	boolean isCurrentMemberOfChannel(@Param("channelId") long channelId, @Param("memberId") long memberId);

	// 팀이 삭제되지 않았고 회원이 ACTIVE이고 지금 그 팀의 팀원인가 (웹소켓 구독 검사, 쿼리 한 번)
	@Query("""
			select count(t) > 0 from Team t, TeamMember tm, Member m
			where t.id = :teamId and t.deletedAt is null
			and tm.teamId = t.id and tm.memberId = :memberId and tm.leftAt is null
			and m.id = tm.memberId and m.status = com.jandilog.member.domain.MemberStatus.ACTIVE""")
	boolean isCurrentMemberOfTeam(@Param("teamId") long teamId, @Param("memberId") long memberId);

}
