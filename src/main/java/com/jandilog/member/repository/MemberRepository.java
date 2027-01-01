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

	List<Member> findByStatusAndGithubIdIn(MemberStatus status, Collection<Long> githubIds);

	// 권한 확인용 존재 검사. 회원을 엔티티로 읽지 않아 영속성 컨텍스트에 남지 않는다
	boolean existsByIdAndStatusAndRole(long id, MemberStatus status, MemberRole role);

	boolean existsByIdAndStatus(long id, MemberStatus status);

	// 회원 검색 (기능명세서 8장). 닉네임·아이디 부분 일치, 정확히 같음 → 앞부분 같음 → 그 밖, 같은 순위는 아이디 오름차순.
	// 인자는 모두 소문자이고 패턴의 이스케이프 문자는 '!'
	@Query("""
			select m from Member m
			where m.status = :status
			  and (lower(m.nickname) like :contains escape '!' or lower(m.githubLogin) like :contains escape '!')
			order by case
			    when lower(m.nickname) = :exact or lower(m.githubLogin) = :exact then 0
			    when lower(m.nickname) like :prefix escape '!' or lower(m.githubLogin) like :prefix escape '!' then 1
			    else 2 end asc,
			  lower(m.githubLogin) asc, m.id asc
			""")
	List<Member> search(@Param("status") MemberStatus status, @Param("exact") String exact,
			@Param("prefix") String prefix, @Param("contains") String contains, Pageable pageable);

	// 상태가 status이고 역할이 from일 때만 역할을 바꾼다. 관리자 둘이 동시에 지정해도 한 번만 적용된다
	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query("update Member m set m.role = :to where m.id = :id and m.status = :status and m.role = :from")
	int changeRole(@Param("id") long id, @Param("status") MemberStatus status, @Param("from") MemberRole from,
			@Param("to") MemberRole to);

	// 상태가 from이고 역할이 role일 때만 상태를 바꾼다 (이용 정지·해제). 관리자 둘이 동시에 처리해도 한 번만 적용된다
	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query("update Member m set m.status = :to where m.id = :id and m.status = :from and m.role in :roles")
	int changeStatus(@Param("id") long id, @Param("from") MemberStatus from, @Param("roles") Collection<MemberRole> roles,
			@Param("to") MemberStatus to);

	// 관리자 회원 명단 첫 페이지: 상태·검색어로 거르고 가입 최신순, 같으면 id 큰 순 (기능명세서 9장 '회원 관리').
	// contains는 소문자 LIKE 패턴(이스케이프 '!'), 검색어가 없으면 '%'
	@Query("""
			select m from Member m
			where m.status in :statuses
			  and (lower(m.nickname) like :contains escape '!' or lower(m.githubLogin) like :contains escape '!')
			order by m.createdAt desc, m.id desc
			""")
	List<Member> findAdminPage(@Param("statuses") Collection<MemberStatus> statuses,
			@Param("contains") String contains, Pageable pageable);

	// 관리자 회원 명단 다음 페이지, 커서(가입 시각, id) 뒤부터
	@Query("""
			select m from Member m
			where m.status in :statuses
			  and (lower(m.nickname) like :contains escape '!' or lower(m.githubLogin) like :contains escape '!')
			  and (m.createdAt < :createdAt or (m.createdAt = :createdAt and m.id < :id))
			order by m.createdAt desc, m.id desc
			""")
	List<Member> findAdminPageAfter(@Param("statuses") Collection<MemberStatus> statuses,
			@Param("contains") String contains, @Param("createdAt") LocalDateTime createdAt, @Param("id") long id,
			Pageable pageable);

	// 잠금 읽기(현재 읽기)라 트랜잭션 시작 시점의 스냅샷이 아니라 최신 커밋 값을 읽는다
	@Lock(LockModeType.PESSIMISTIC_READ)
	@Query("select m from Member m where m.id = :id")
	Optional<Member> findByIdForShare(@Param("id") long id);

	// 관리자 목록 승격: 활성 일반 회원일 때만 바꾼다. 정지된 계정은 올리지 않는다. 동시에 로그인해도 한 번만 적용된다
	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query("""
			update Member m set m.role = :role, m.approvedAt = :approvedAt
			where m.id = :id and m.status = :status and m.role <> :role
			""")
	int promoteToAdmin(@Param("id") long id, @Param("status") MemberStatus status, @Param("role") MemberRole role,
			@Param("approvedAt") LocalDateTime approvedAt);

}
