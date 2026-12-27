package com.jandilog.profile.service;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.springframework.stereotype.Service;

import com.jandilog.profile.dto.ProfileTeam;
import com.jandilog.team.board.dto.TeamWeekSummaryResponse;
import com.jandilog.team.board.service.TeamBoardService;
import com.jandilog.team.repository.TeamMemberCount;
import com.jandilog.team.repository.TeamMemberRepository;

// 소속 팀 카드의 팀원 수와 이번 주 요약. 공개 팀으로 걸러진 ProfileTeam만 받고 팀 여러 개를 한 번에 읽는다
@Service
public class ProfileTeamCardService {

	private final TeamMemberRepository teamMemberRepository;
	private final TeamBoardService boardService;

	public ProfileTeamCardService(TeamMemberRepository teamMemberRepository, TeamBoardService boardService) {
		this.teamMemberRepository = teamMemberRepository;
		this.boardService = boardService;
	}

	public Map<ProfileTeam, Integer> memberCounts(List<ProfileTeam> teams) {
		Map<Long, Integer> counts = new HashMap<>();
		for (TeamMemberCount count : teamMemberRepository.countActiveByTeamIds(ids(teams))) {
			counts.put(count.teamId(), (int) count.count());
		}
		return byTeam(teams, id -> counts.getOrDefault(id, 0));
	}

	public Map<ProfileTeam, TeamWeekSummaryResponse> weekSummaries(List<ProfileTeam> teams) {
		return byTeam(teams, boardService.weekSummaries(ids(teams))::get);
	}

	private static Collection<Long> ids(List<ProfileTeam> teams) {
		return teams.stream().map(ProfileTeam::id).distinct().toList();
	}

	private static <T> Map<ProfileTeam, T> byTeam(List<ProfileTeam> teams, Function<Long, T> value) {
		Map<ProfileTeam, T> result = new HashMap<>();
		teams.forEach(team -> result.put(team, value.apply(team.id())));
		return result;
	}

}
