package com.jandilog.team.service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.jandilog.common.pagination.CursorPage;
import com.jandilog.common.pagination.PageSlice;
import com.jandilog.member.domain.Member;
import com.jandilog.team.domain.Team;
import com.jandilog.team.dto.AdminTeamResponse;
import com.jandilog.team.dto.TeamPersonResponse;
import com.jandilog.team.repository.TeamMemberCount;
import com.jandilog.team.repository.TeamMemberRepository;
import com.jandilog.team.repository.TeamRepository;

// 시스템 관리자의 전체 팀 목록 (Q-18, 2026-12-10). 살아 있는 팀만, 최근 만든 순 커서 20개 (Q-06).
// 권한 검사는 호출하는 쪽(@PreAuthorize ADMIN) 몫이다
@Service
public class AdminTeamListService {

	private final TeamRepository teamRepository;
	private final TeamMemberRepository teamMemberRepository;
	private final TeamService teamService;

	public AdminTeamListService(TeamRepository teamRepository, TeamMemberRepository teamMemberRepository,
			TeamService teamService) {
		this.teamRepository = teamRepository;
		this.teamMemberRepository = teamMemberRepository;
		this.teamService = teamService;
	}

	@Transactional(readOnly = true)
	public CursorPage<AdminTeamResponse> list(String cursor) {
		TeamCursor after = TeamCursor.parse(cursor);
		List<Team> rows = after == null
				? teamRepository.findAlivePage(TeamCursor.fetchSize())
				: teamRepository.findAlivePageAfter(after.time(), after.id(), TeamCursor.fetchSize());
		PageSlice<Team> page = TeamCursor.slice(rows, team -> new TeamCursor(team.getCreatedAt(), team.getId()));
		if (page.rows().isEmpty()) {
			return new CursorPage<>(List.of(), null);
		}
		List<Long> teamIds = page.rows().stream().map(Team::getId).toList();
		Map<Long, Long> counts = new HashMap<>();
		for (TeamMemberCount count : teamMemberRepository.countActiveByTeamIds(teamIds)) {
			counts.put(count.teamId(), count.count());
		}
		Map<Long, Member> leaders = teamService
				.membersById(page.rows().stream().map(Team::getLeaderId).distinct().toList());

		List<AdminTeamResponse> items = new ArrayList<>();
		for (Team team : page.rows()) {
			Member leader = leaders.get(team.getLeaderId());
			if (leader != null) {
				items.add(AdminTeamResponse.of(team, TeamPersonResponse.from(leader),
						counts.getOrDefault(team.getId(), 0L).intValue()));
			}
		}
		return new CursorPage<>(items, page.nextCursor());
	}

}
