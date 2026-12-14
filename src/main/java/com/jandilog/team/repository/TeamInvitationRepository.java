package com.jandilog.team.repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.jandilog.team.domain.InvitationStatus;
import com.jandilog.team.domain.TeamInvitation;

import jakarta.persistence.LockModeType;

public interface TeamInvitationRepository extends JpaRepository<TeamInvitation, Long> {

	boolean existsByTeamIdAndInviteeIdAndStatus(long teamId, long inviteeId, InvitationStatus status);

	// TM-04: 받은 초대 첫 페이지, 최신순. 삭제된 팀의 초대는 뺀다
	@Query("""
			select i from TeamInvitation i, Team t
			where t.id = i.teamId and t.deletedAt is null
			  and i.inviteeId = :inviteeId and i.status = com.jandilog.team.domain.InvitationStatus.PENDING
			order by i.createdAt desc, i.id desc
			""")
	List<TeamInvitation> findReceivedPage(@Param("inviteeId") long inviteeId, Pageable pageable);

	// TM-04: 받은 초대 다음 페이지, 커서(받은 시각, id) 뒤부터
	@Query("""
			select i from TeamInvitation i, Team t
			where t.id = i.teamId and t.deletedAt is null
			  and i.inviteeId = :inviteeId and i.status = com.jandilog.team.domain.InvitationStatus.PENDING
			  and (i.createdAt < :createdAt or (i.createdAt = :createdAt and i.id < :id))
			order by i.createdAt desc, i.id desc
			""")
	List<TeamInvitation> findReceivedPageAfter(@Param("inviteeId") long inviteeId,
			@Param("createdAt") LocalDateTime createdAt, @Param("id") long id, Pageable pageable);

	// TM-06 ③: 보낸 초대(대기 중) 첫 페이지, 최신순
	@Query("""
			select i from TeamInvitation i
			where i.teamId = :teamId and i.status = com.jandilog.team.domain.InvitationStatus.PENDING
			order by i.createdAt desc, i.id desc
			""")
	List<TeamInvitation> findSentPage(@Param("teamId") long teamId, Pageable pageable);

	// TM-06 ③: 보낸 초대(대기 중) 다음 페이지, 커서(보낸 시각, id) 뒤부터
	@Query("""
			select i from TeamInvitation i
			where i.teamId = :teamId and i.status = com.jandilog.team.domain.InvitationStatus.PENDING
			  and (i.createdAt < :createdAt or (i.createdAt = :createdAt and i.id < :id))
			order by i.createdAt desc, i.id desc
			""")
	List<TeamInvitation> findSentPageAfter(@Param("teamId") long teamId, @Param("createdAt") LocalDateTime createdAt,
			@Param("id") long id, Pageable pageable);

	// 엔티티를 영속성 컨텍스트에 올리지 않고 팀 id만 읽는다. 팀 잠금을 잡은 뒤에 초대를 새로 읽기 위함
	@Query("select i.teamId from TeamInvitation i where i.id = :id")
	Optional<Long> findTeamIdById(@Param("id") long id);

	// 추방 때 그 팀이 그 회원에게 보낸 대기 중 초대를 지운다(철회와 같은 처리, S2-05). 팀 행 잠금 안에서 부른다
	@Modifying(flushAutomatically = true)
	@Query("""
			delete from TeamInvitation i
			where i.teamId = :teamId and i.inviteeId = :inviteeId
			  and i.status = com.jandilog.team.domain.InvitationStatus.PENDING
			""")
	int deletePending(@Param("teamId") long teamId, @Param("inviteeId") long inviteeId);

	// 보낸 사람이 팀을 떠날 때(탈퇴·추방) 그 사람이 그 팀으로 보낸 대기 중 초대를 지운다(철회와 같은 처리, 2026-12-14). 팀 행 잠금 안에서 부른다
	@Modifying(flushAutomatically = true)
	@Query("""
			delete from TeamInvitation i
			where i.teamId = :teamId and i.invitedBy = :senderId
			  and i.status = com.jandilog.team.domain.InvitationStatus.PENDING
			""")
	int deletePendingSentBy(@Param("teamId") long teamId, @Param("senderId") long senderId);

	// 프로필 [팀에 초대]: 여러 팀이 이 회원에게 보낸 대기 중 초대
	@Query("""
			select i from TeamInvitation i
			where i.inviteeId = :inviteeId and i.teamId in :teamIds
			  and i.status = com.jandilog.team.domain.InvitationStatus.PENDING
			""")
	List<TeamInvitation> findPendingTo(@Param("inviteeId") long inviteeId,
			@Param("teamIds") Collection<Long> teamIds);

	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select i from TeamInvitation i where i.id = :id")
	Optional<TeamInvitation> findByIdForUpdate(@Param("id") long id);

}
