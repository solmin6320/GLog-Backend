package com.jandilog.team.repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import com.jandilog.member.domain.Member;
import com.jandilog.member.domain.MemberStatus;

// 팀 기능이 member 테이블에서 쓰는 조회·갱신. MemberRepository는 건드리지 않으려고 따로 둔다
public interface TeamMemberAccountRepository extends Repository<Member, Long> {

	// GitHub 아이디는 대소문자를 구분하지 않는다. 같은 문자열이 둘이면(예전 아이디가 남은 경우) 최근 가입자부터
	@Query("select m from Member m where lower(m.githubLogin) = lower(:login) and m.status = :status order by m.id desc")
	List<Member> findByLoginAndStatus(@Param("login") String login, @Param("status") MemberStatus status);

	// 회원 id로 초대할 때. 그 상태의 회원만
	Optional<Member> findByIdAndStatus(long id, MemberStatus status);

	// 회원 행을 FOR SHARE로 잠그고 최신 상태를 읽는다. 팀장으로 올릴 사람이 동시에 정지되지 않게 한다 (팀 행 잠금 뒤에 부른다)
	@Query(nativeQuery = true, value = "select status from member where id = :id for share")
	Optional<String> findStatusForShare(@Param("id") long id);

	// 그 회원들을 id 오름차순으로 FOR SHARE 잠그고, 잠근 시점에 ACTIVE인 id만 돌려준다 (팀 행 잠금 뒤에 부른다)
	@Query(nativeQuery = true, value = """
			select id from member where id in (:ids) and status = 'ACTIVE' order by id for share
			""")
	List<Long> lockActiveForShare(@Param("ids") Collection<Long> ids);

	// 그 회원들 중 지금 ACTIVE인 수. 잠근 뒤에 불러 최신 커밋 값을 읽는다
	@Query(nativeQuery = true, value = "select count(*) from member where id in (:ids) and status = 'ACTIVE'")
	long countActive(@Param("ids") Collection<Long> ids);

	// 처음 팀에 참가한 시각은 계정 생애 최초 1회만 기록한다. 이미 있으면 바꾸지 않는다 (DB명세서 1-1)
	@Modifying(flushAutomatically = true)
	@Query("update Member m set m.firstTeamJoinedAt = :now where m.id = :id and m.firstTeamJoinedAt is null")
	int markFirstTeamJoined(@Param("id") long id, @Param("now") LocalDateTime now);

}
