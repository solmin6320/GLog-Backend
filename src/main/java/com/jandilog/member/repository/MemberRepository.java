package com.jandilog.member.repository;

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

import com.jandilog.member.domain.Member;
import com.jandilog.member.domain.MemberRole;
import com.jandilog.member.domain.MemberStatus;

import jakarta.persistence.LockModeType;

public interface MemberRepository extends JpaRepository<Member, Long> {

	Optional<Member> findByGithubId(long githubId);

	// 권한 확인용 존재 검사. 회원을 엔티티로 읽지 않아 영속성 컨텍스트에 남지 않는다
	boolean existsByIdAndStatusAndRole(long id, MemberStatus status, MemberRole role);

	// 가입 승인 목록: id 오름차순 키셋 페이징. pattern은 소문자 LIKE 패턴, 이스케이프 문자는 '!'
	@Query("""
			select m from Member m
			where m.status in :statuses
			  and m.id > :afterId
			  and (lower(m.nickname) like :pattern escape '!' or lower(m.githubLogin) like :pattern escape '!')
			order by m.id asc
			""")
	List<Member> findApprovalPage(@Param("statuses") Collection<MemberStatus> statuses,
			@Param("pattern") String pattern, @Param("afterId") long afterId, Pageable pageable);

	@Query("""
			select count(m) from Member m
			where m.status in :statuses
			  and (lower(m.nickname) like :pattern escape '!' or lower(m.githubLogin) like :pattern escape '!')
			""")
	long countApproval(@Param("statuses") Collection<MemberStatus> statuses, @Param("pattern") String pattern);

	// 현재 상태가 from일 때만 바꾼다. 관리자 둘이 동시에 처리해도 한 번만 적용된다
	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query("update Member m set m.status = :to where m.id = :id and m.status = :from")
	int changeStatus(@Param("id") long id, @Param("from") MemberStatus from, @Param("to") MemberStatus to);

	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query("update Member m set m.status = :to, m.approvedAt = :approvedAt where m.id = :id and m.status = :from")
	int approve(@Param("id") long id, @Param("from") MemberStatus from, @Param("to") MemberStatus to,
			@Param("approvedAt") LocalDateTime approvedAt);

	// 상태가 status이고 역할이 from일 때만 역할을 바꾼다. 관리자 둘이 동시에 지정해도 한 번만 적용된다
	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query("update Member m set m.role = :to where m.id = :id and m.status = :status and m.role = :from")
	int changeRole(@Param("id") long id, @Param("status") MemberStatus status, @Param("from") MemberRole from,
			@Param("to") MemberRole to);

// 잠금 읽기(현재 읽기)라 트랜잭션 시작 시점의 스냅샷이 아니라 최신 커밋 값을 읽는다
@Lock(LockModeType.PESSIMISTIC_READ)
@Query("select m from Member m where m.id = :id")
Optional<Member> findByIdForShare(@Param("id") long id);

// 관리자 지정 승격: 이미 활성 관리자가 아니고 거절 회원이 아닐 때만 바꾼다. 동시에 로그인해도 한 번만 적용된다 (Q-22)
	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query("""
			update Member m set m.status = :status, m.role = :role, m.approvedAt = :approvedAt
			where m.id = :id and not (m.status = :status and m.role = :role)
			  and m.status <> com.jandilog.member.domain.MemberStatus.REJECTED
			""")
	int promoteToAdmin(@Param("id") long id, @Param("status") MemberStatus status, @Param("role") MemberRole role,
			@Param("approvedAt") LocalDateTime approvedAt);

}
