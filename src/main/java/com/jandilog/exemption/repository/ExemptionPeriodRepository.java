package com.jandilog.exemption.repository;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.jandilog.exemption.domain.ExemptionPeriod;

public interface ExemptionPeriodRepository extends JpaRepository<ExemptionPeriod, Long> {

	// 판정이 그 주를 면제 기간으로 볼지 정하는 조회 (기능명세서 5·7장)
	boolean existsByWeekStart(LocalDate weekStart);

	List<ExemptionPeriod> findByWeekStartIn(Collection<LocalDate> weekStarts);

	// 주차 최신순 첫 페이지
	List<ExemptionPeriod> findAllByOrderByWeekStartDesc(Pageable pageable);

	// 지운 행 수. 같은 행을 동시에 지우면 늦은 쪽은 앞 트랜잭션이 끝날 때까지 기다린 뒤 0을 받는다 (Q-S05)
	@Modifying
	@Query("delete from ExemptionPeriod p where p.id = :id")
	int deleteRowById(@Param("id") long id);

	// 커서(마지막 주차)보다 오래된 주차
	List<ExemptionPeriod> findByWeekStartLessThanOrderByWeekStartDesc(LocalDate before, Pageable pageable);

}
