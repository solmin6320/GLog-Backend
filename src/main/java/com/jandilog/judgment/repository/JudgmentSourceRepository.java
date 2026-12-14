package com.jandilog.judgment.repository;

import java.sql.Date;
import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import com.jandilog.judgment.domain.JudgmentWeek;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;

// 판정 입력 조회 전용. 소속·글 색인·면제 테이블은 다른 도메인이 소유하므로 엔티티를 중복 매핑하지 않고 읽기 SQL만 둔다.
// 판정은 PostgreSQL만 읽는다(Mongo 접근 금지, DB명세서 4-2)
@Repository
@Transactional(readOnly = true)
public class JudgmentSourceRepository {

	// githubId: GitHub 숫자 id. 잔디 조회 때 아이디의 현재 주인이 같은 계정인지 확인한다
	public record MemberRef(long id, String githubLogin, Long githubId) {

		public MemberRef(long id, String githubLogin) {
			this(id, githubLogin, null);
		}

	}

	@PersistenceContext
	private EntityManager em;

	// 그 주(월 00:00~일 23:59:59)에 하루라도 소속이었던 팀. 주가 끝나기 전에 참가했고 주가 시작된 뒤에 나갔거나 아직 있는 팀 (Q-04, 2026-12-09 변경)
	public Set<Long> findTeamIdsDuringWeek(long memberId, LocalDate weekStart) {
		List<?> rows = em.createNativeQuery("""
				select distinct team_id from team_member
				where member_id = :memberId and joined_at < :weekEnd and (left_at is null or left_at > :weekStart)
				order by team_id
				""")
				.setParameter("memberId", memberId)
				.setParameter("weekStart", JudgmentWeek.start(weekStart))
				.setParameter("weekEnd", JudgmentWeek.endExclusive(weekStart))
				.getResultList();
		Set<Long> teamIds = new LinkedHashSet<>();
		for (Object row : rows) {
			teamIds.add(((Number) row).longValue());
		}
		return teamIds;
	}

	// 판정에 쓴 소속 스냅샷에 팀이 있는가
	public boolean hasJudgmentTeam(long judgmentId) {
		return count("select count(*) from judgment_team where judgment_id = :judgmentId", "judgmentId",
				judgmentId) > 0;
	}

	// 일자별 기록글 수. 필수 항목을 채우고 지워지지 않은 글만, 날짜는 최초 저장일 (Q-11)
	public Map<LocalDate, Integer> countRecordPostsByDay(long memberId, LocalDate from, LocalDate to) {
		List<?> rows = em.createNativeQuery("""
				select written_date, count(*) from post_index
				where author_id = :memberId and is_record = true and deleted_at is null
				  and written_date between :from and :to
				group by written_date
				""")
				.setParameter("memberId", memberId)
				.setParameter("from", from)
				.setParameter("to", to)
				.getResultList();
		Map<LocalDate, Integer> counts = new HashMap<>();
		for (Object row : rows) {
			Object[] columns = (Object[]) row;
			counts.put(toLocalDate(columns[0]), ((Number) columns[1]).intValue());
		}
		return counts;
	}

	// 관리자가 등록한 전체 면제 기간인 주인가
	public boolean isExemptionPeriod(LocalDate weekStart) {
		return count("select count(*) from exemption_period where week_start = :weekStart", "weekStart", weekStart) > 0;
	}

	// 승인된 개인 면제가 있는 주인가
	public boolean hasApprovedPersonalExemption(long memberId, LocalDate weekStart) {
		Number count = (Number) em.createNativeQuery("""
				select count(*) from personal_exemption
				where member_id = :memberId and week_start = :weekStart and status = 'APPROVED'
				""")
				.setParameter("memberId", memberId)
				.setParameter("weekStart", weekStart)
				.getSingleResult();
		return count.longValue() > 0;
	}

	// 그 주(월 00:00~일 23:59:59)에 하루라도 이용 정지 상태였는가. 주가 끝나기 전에 정지됐고 주가 시작된 뒤에 풀렸거나 아직 정지 중
	public boolean wasSuspendedDuringWeek(long memberId, LocalDate weekStart) {
		return !findSuspendedDuringWeek(List.of(memberId), weekStart).isEmpty();
	}

	// 회원들 중 그 주에 하루라도 이용 정지 상태였던 회원 id
	public Set<Long> findSuspendedDuringWeek(Collection<Long> memberIds, LocalDate weekStart) {
		if (memberIds.isEmpty()) {
			return Set.of();
		}
		List<?> rows = em.createNativeQuery("""
				select distinct member_id from member_suspension
				where member_id in (:memberIds) and suspended_at < :weekEnd
				  and (released_at is null or released_at > :weekStart)
				""")
				.setParameter("memberIds", memberIds)
				.setParameter("weekStart", JudgmentWeek.start(weekStart))
				.setParameter("weekEnd", JudgmentWeek.endExclusive(weekStart))
				.getResultList();
		Set<Long> suspended = new LinkedHashSet<>();
		for (Object row : rows) {
			suspended.add(((Number) row).longValue());
		}
		return suspended;
	}

	// 판정·잔디 갱신 대상인 승인된 회원
	public List<MemberRef> findActiveMembers() {
		List<?> rows = em
				.createNativeQuery("select id, github_login, github_id from member where status = 'ACTIVE' order by id")
				.getResultList();
		return rows.stream()
				.map(row -> (Object[]) row)
				.map(columns -> new MemberRef(((Number) columns[0]).longValue(), (String) columns[1],
						((Number) columns[2]).longValue()))
				.toList();
	}

	// 그 주에 하루라도 팀에 속했던 회원 중 그 주 판정 행이 없는 회원 (Q-16, 대상 기준은 Q-04).
	// 지금 정지된 회원도 넣는다: 정지 주는 제외(SUSPENDED)로 남기고, 정지 전 주는 그대로 판정한다 (기능명세서 9장 '회원 관리')
	public List<MemberRef> findTeamMembersWithoutJudgment(LocalDate weekStart) {
		List<?> rows = em.createNativeQuery("""
				select m.id, m.github_login, m.github_id from member m
				where m.status in ('ACTIVE', 'SUSPENDED')
				  and exists (select 1 from team_member tm
				              where tm.member_id = m.id and tm.joined_at < :weekEnd
				                and (tm.left_at is null or tm.left_at > :weekStart))
				  and not exists (select 1 from weekly_judgment j where j.member_id = m.id and j.week_start = :week)
				order by m.id
				""")
				.setParameter("weekStart", JudgmentWeek.start(weekStart))
				.setParameter("weekEnd", JudgmentWeek.endExclusive(weekStart))
				.setParameter("week", weekStart)
				.getResultList();
		return rows.stream()
				.map(row -> (Object[]) row)
				.map(columns -> new MemberRef(((Number) columns[0]).longValue(), (String) columns[1],
						((Number) columns[2]).longValue()))
				.toList();
	}

	private long count(String sql, String name, Object value) {
		return ((Number) em.createNativeQuery(sql).setParameter(name, value).getSingleResult()).longValue();
	}

	private static LocalDate toLocalDate(Object value) {
		if (value instanceof LocalDate date) {
			return date;
		}
		if (value instanceof Date date) {
			return date.toLocalDate();
		}
		if (value instanceof java.util.Date date) {
			return new Date(date.getTime()).toLocalDate();
		}
		throw new IllegalStateException("날짜 컬럼 형식을 알 수 없어요: " + value.getClass().getName());
	}

}
