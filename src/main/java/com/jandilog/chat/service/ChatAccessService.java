package com.jandilog.chat.service;

import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.jandilog.chat.domain.ChatChannel;
import com.jandilog.chat.repository.ChatChannelRepository;
import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.team.domain.Team;
import com.jandilog.team.domain.TeamMember;
import com.jandilog.team.repository.TeamMemberRepository;
import com.jandilog.team.repository.TeamRepository;

// 채팅 접근 검사: 지금 그 팀의 팀원(left_at IS NULL)이고 팀이 삭제되지 않았어야 한다.
// 시스템 관리자도 팀원이 아니면 거부한다 (기능명세서 12장 구현 결정 '접근').
// 없는/삭제된 팀·채널은 NOT_FOUND, 팀원이 아니거나 팀장이 아니면 FORBIDDEN
@Service
public class ChatAccessService {

	private final TeamRepository teamRepository;
	private final TeamMemberRepository teamMemberRepository;
	private final ChatChannelRepository channelRepository;

	public ChatAccessService(TeamRepository teamRepository, TeamMemberRepository teamMemberRepository,
			ChatChannelRepository channelRepository) {
		this.teamRepository = teamRepository;
		this.teamMemberRepository = teamMemberRepository;
		this.channelRepository = channelRepository;
	}

	@Transactional(readOnly = true)
	public Team requireCurrentMember(long teamId, long memberId) {
		Team team = teamRepository.findById(teamId).filter(t -> !t.isDeleted())
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		if (!teamMemberRepository.existsByTeamIdAndMemberIdAndLeftAtIsNull(teamId, memberId)) {
			throw new ApiException(ErrorCode.FORBIDDEN);
		}
		return team;
	}

	@Transactional(readOnly = true)
	public Team requireLeader(long teamId, long memberId) {
		Team team = requireCurrentMember(teamId, memberId);
		if (!team.isLeader(memberId)) {
			throw new ApiException(ErrorCode.FORBIDDEN);
		}
		return team;
	}

	// 회원이 지금 속한 팀
	@Transactional(readOnly = true)
	public Set<Long> currentTeamIds(long memberId) {
		return teamMemberRepository.findByMemberIdAndLeftAtIsNullOrderByJoinedAtAscIdAsc(memberId).stream()
				.map(TeamMember::getTeamId).collect(Collectors.toSet());
	}

	// 예외 없이 지금 팀원인지만 본다 (웹소켓 구독 검사)
	@Transactional(readOnly = true)
	public boolean isCurrentMember(long teamId, long memberId) {
		return channelRepository.isCurrentMemberOfTeam(teamId, memberId);
	}

	// 예외 없이 그 채널 팀의 지금 팀원인지만 본다 (웹소켓 구독 검사). 없는 채널은 false
	@Transactional(readOnly = true)
	public boolean isCurrentChannelMember(long channelId, long memberId) {
		return channelRepository.isCurrentMemberOfChannel(channelId, memberId);
	}

	// 채널과 그 팀의 팀원 여부를 함께 확인한다
	@Transactional(readOnly = true)
	public ChatChannel requireChannelMember(long channelId, long memberId) {
		ChatChannel channel = channelRepository.findById(channelId)
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		requireCurrentMember(channel.getTeamId(), memberId);
		return channel;
	}

	@Transactional(readOnly = true)
	public ChatChannel requireChannelLeader(long channelId, long memberId) {
		ChatChannel channel = channelRepository.findById(channelId)
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		requireLeader(channel.getTeamId(), memberId);
		return channel;
	}

}
