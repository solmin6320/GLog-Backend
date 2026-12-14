package com.jandilog.team.service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.jandilog.team.domain.Team;
import com.jandilog.team.domain.TeamInvitation;
import com.jandilog.team.domain.TeamMember;
import com.jandilog.team.dto.ProfileInviteOptionResponse;
import com.jandilog.team.repository.TeamInvitationRepository;
import com.jandilog.team.repository.TeamMemberRepository;
import com.jandilog.team.repository.TeamRepository;

// 남의 프로필에서 내 팀마다 그 회원을 초대할 수 있는지 (기능명세서 8장 '팀에 초대', 2026-12-14 사용자 결정).
// 내 팀 목록 · 그 회원 소속 · 대기 초대는 쿼리 한 번씩, 추방 차단은 Redis 한 번으로 읽는다
@Service
public class TeamInviteOptionService {

	private final TeamRepository teamRepository;
	private final TeamMemberRepository teamMemberRepository;
	private final TeamInvitationRepository invitationRepository;
	private final TeamBanService banService;

	public TeamInviteOptionService(TeamRepository teamRepository, TeamMemberRepository teamMemberRepository,
			TeamInvitationRepository invitationRepository, TeamBanService banService) {
		this.teamRepository = teamRepository;
		this.teamMemberRepository = teamMemberRepository;
		this.invitationRepository = invitationRepository;
		this.banService = banService;
	}

	// 내 프로필이면 null. 내 팀 순서(참가한 순). 그 회원이 이미 팀원인 팀은 빼고,
	// 추방한 지 1년 안이면 내가 그 팀 팀장일 때만 넣는다
	@Transactional(readOnly = true)
	public List<ProfileInviteOptionResponse> options(long viewerId, long targetId) {
		if (viewerId == targetId) {
			return null;
		}
		List<TeamMember> memberships = teamMemberRepository.findByMemberIdAndLeftAtIsNullOrderByJoinedAtAscIdAsc(viewerId);
		if (memberships.isEmpty()) {
			return List.of();
		}
		List<Long> teamIds = memberships.stream().map(TeamMember::getTeamId).toList();
		Map<Long, Team> teams = teamRepository.findByIdIn(teamIds).stream()
				.filter(team -> !team.isDeleted())
				.collect(Collectors.toMap(Team::getId, Function.identity()));
		Set<Long> joined = teamMemberRepository.findByMemberIdAndTeamIdIn(targetId, teams.keySet()).stream()
				.filter(membership -> membership.getLeftAt() == null)
				.map(TeamMember::getTeamId)
				.collect(Collectors.toSet());
		List<Long> candidates = teamIds.stream().filter(teams::containsKey).filter(id -> !joined.contains(id)).toList();
		if (candidates.isEmpty()) {
			return List.of();
		}
		Set<Long> banned = banService.bannedTeamIds(targetId, candidates);
		Map<Long, TeamInvitation> pending = new HashMap<>();
		for (TeamInvitation invitation : invitationRepository.findPendingTo(targetId, candidates)) {
			pending.put(invitation.getTeamId(), invitation);
		}

		List<ProfileInviteOptionResponse> result = new ArrayList<>();
		for (long teamId : candidates) {
			Team team = teams.get(teamId);
			if (banned.contains(teamId) && !team.isLeader(viewerId)) {
				continue;
			}
			TeamInvitation invitation = pending.get(teamId);
			result.add(new ProfileInviteOptionResponse(teamId, team.getName(), invitation != null,
					sentBy(invitation, team, viewerId) ? invitation.getId() : null));
		}
		return result;
	}

	// 내가 보낸 대기 초대인가. 보낸 사람이 저장되지 않은 V7 전 초대는 현재 팀장이 보낸 것으로 본다 (Q-20)
	private static boolean sentBy(TeamInvitation invitation, Team team, long viewerId) {
		if (invitation == null) {
			return false;
		}
		Long sender = invitation.getInvitedBy();
		return sender == null ? team.isLeader(viewerId) : sender == viewerId;
	}

}
