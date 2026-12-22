package com.jandilog.team.service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.jandilog.member.domain.MemberStatus;
import com.jandilog.team.domain.Team;
import com.jandilog.team.repository.TeamMemberAccountRepository;
import com.jandilog.team.repository.TeamMemberRepository;
import com.jandilog.team.repository.TeamRepository;

// 팀장 자동 넘김: 팀장 나가기와 팀장 이용 정지가 같은 규칙(가장 먼저 들어온 ACTIVE 팀원)을 쓴다 (기능명세서 2장 · 9장).
// 잠금 순서는 팀 행(id 오름차순) → 회원 행이다. 판정 저장 · 추방과 같은 순서라 교착하지 않는다
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class TeamLeaderSuccession {

	private final TeamRepository teamRepository;
	private final TeamMemberRepository teamMemberRepository;
	private final TeamMemberAccountRepository accountRepository;
	private final ApplicationEventPublisher events;

	public TeamLeaderSuccession(TeamRepository teamRepository, TeamMemberRepository teamMemberRepository,
			TeamMemberAccountRepository accountRepository, ApplicationEventPublisher events) {
		this.teamRepository = teamRepository;
		this.teamMemberRepository = teamMemberRepository;
		this.accountRepository = accountRepository;
		this.events = events;
	}

	// 그 회원이 팀장인 삭제되지 않은 팀 id, 오름차순
	public List<Long> aliveTeamIdsLedBy(long memberId) {
		return teamRepository.findAliveIdsByLeaderId(memberId);
	}

	// 그 회원이 팀장인 팀 행을 id 오름차순으로 잠근다. 잠근 뒤에도 그 회원이 팀장인 팀만 돌려준다
	public List<Team> lockTeamsLedBy(long memberId) {
		List<Team> locked = new ArrayList<>();
		for (long teamId : aliveTeamIdsLedBy(memberId)) {
			teamRepository.findByIdForUpdate(teamId)
					.filter(team -> !team.isDeleted() && team.isLeader(memberId))
					.ifPresent(locked::add);
		}
		return locked;
	}

	// 잠근 팀마다 넘겨받을 사람(잠그지 않고 읽음). 넘길 사람이 없는 팀은 빠진다
	public Map<Long, Long> successorsOf(Collection<Team> teams) {
		Map<Long, Long> successors = new LinkedHashMap<>();
		if (teams.isEmpty()) {
			return successors;
		}
		for (Object[] row : teamMemberRepository.findNextLeaderRows(teams.stream().map(Team::getId).toList())) {
			successors.put(((Number) row[0]).longValue(), ((Number) row[1]).longValue());
		}
		return successors;
	}

	// 회원들이 모두 지금 ACTIVE인가. 회원 행을 잠근 뒤에 불러 최신 값을 본다
	public boolean allActive(Collection<Long> memberIds) {
		return memberIds.isEmpty() || accountRepository.countActive(memberIds) == memberIds.stream().distinct().count();
	}

	// 잠근 팀에서 넘겨받을 ACTIVE 팀원을 고른다. 후보 행을 모두 id 오름차순으로 FOR SHARE 잠근 뒤 참가 순서로 골라,
	// 동시에 정지된 사람을 팀장으로 올리지 않고 회원 전체를 잠그는 면제 기간 등록과도 교착하지 않는다
	public Optional<Long> lockActiveSuccessor(long teamId) {
		List<Long> candidates = teamMemberRepository.findLeaderCandidates(teamId);
		if (candidates.isEmpty()) {
			return Optional.empty();
		}
		Set<Long> active = new HashSet<>(accountRepository.lockActiveForShare(candidates));
		return candidates.stream().filter(active::contains).findFirst();
	}

	// 팀 행을 잠그고 아직 그 회원이 팀장이면 다음 팀원에게 넘긴다. 넘길 사람이 없으면 그대로 둔다
	public void handOver(long teamId, long leaderId) {
		teamRepository.findByIdForUpdate(teamId)
				.filter(team -> !team.isDeleted() && team.isLeader(leaderId))
				.ifPresent(team -> lockActiveSuccessor(teamId).ifPresent(successor -> assign(team, successor)));
	}

	// 회원 행을 FOR SHARE로 잠그고 ACTIVE인지 본다
	public boolean isActiveLocked(long memberId) {
		return accountRepository.findStatusForShare(memberId).map(MemberStatus.ACTIVE.name()::equals).orElse(false);
	}

	// 직접 위임과 자동 넘김이 함께 쓰는 팀장 변경. 잠근 팀 행에서만 부른다. 커밋 뒤 '팀장이 됐어요' 알림
	public void assign(Team team, long newLeaderId) {
		team.changeLeader(newLeaderId);
		teamRepository.saveAndFlush(team);
		events.publishEvent(new TeamLeaderAssignedEvent(team.getId(), newLeaderId));
	}

}
