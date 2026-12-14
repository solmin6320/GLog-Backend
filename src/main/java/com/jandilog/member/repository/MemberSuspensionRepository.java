package com.jandilog.member.repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.jandilog.member.domain.MemberSuspension;

public interface MemberSuspensionRepository extends JpaRepository<MemberSuspension, Long> {

	// 지금 풀리지 않은 정지 (회원당 하나, uk_ms_open)
	Optional<MemberSuspension> findByMemberIdAndReleasedAtIsNull(long memberId);

	List<MemberSuspension> findByMemberIdInAndReleasedAtIsNull(Collection<Long> memberIds);

}
