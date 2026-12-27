package com.jandilog.team.service;

import java.time.LocalDateTime;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.member.domain.MemberRole;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.team.domain.Team;
import com.jandilog.team.domain.TeamMember;
import com.jandilog.team.repository.TeamMemberRepository;
import com.jandilog.team.repository.TeamRepository;

// 팀 컨텍스트 권한 검사. 팀장 전용·팀원 전용은 @PreAuthorize가 아니라 팀을 읽어서 정한다 (기능명세서 2장).
// 없는/삭제된 팀은 E-53, 팀원이 아니거나 팀장이 아니면 E-09.
// 시스템 관리자(ACTIVE + ADMIN)는 ...OrAdmin 검사에서만 모든 팀에 통과하고, 나머지 검사(참가·탈퇴·글 연결 등)에는 예외가 없다.
// 팀 글·댓글 관리(requireLeader 직접 호출)와 개인 면제 요청도 관리자 예외가 없다 (2026-10-19 사용자 결정)
@Service
public class TeamAccessService {

	private static final Logger log = LoggerFactory.getLogger(TeamAccessService.class);

	private final TeamRepository teamRepository;
	private final TeamMemberRepository teamMemberRepository;
	private final MemberRepository memberRepository;

	public TeamAccessService(TeamRepository teamRepository, TeamMemberRepository teamMemberRepository,
			MemberRepository memberRepository) {
		this.teamRepository = teamRepository;
		this.teamMemberRepository = teamMemberRepository;
		this.memberRepository = memberRepository;
	}

	// GraphQL ID 문자열을 팀 id로. 숫자가 아니면 없는 팀과 같게 처리한다
	public static long parseTeamId(String raw) {
		try {
			long id = Long.parseLong(raw == null ? "" : raw.strip());
			if (id > 0) {
				return id;
			}
		} catch (NumberFormatException e) {
			// 아래에서 같은 오류로 처리
		}
		throw new ApiException(ErrorCode.NOT_FOUND);
	}

	public Team requireAlive(long teamId) {
		return teamRepository.findById(teamId).filter(team -> !team.isDeleted())
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
	}

	// 팀 행을 잠그고 읽는다. 소속을 바꾸는 흐름은 모두 여기서 시작한다
	public Team requireAliveForUpdate(long teamId) {
		return teamRepository.findByIdForUpdate(teamId).filter(team -> !team.isDeleted())
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
	}

	public TeamMember requireMembership(long teamId, long memberId) {
		return teamMemberRepository.findByTeamIdAndMemberIdAndLeftAtIsNull(teamId, memberId)
				.orElseThrow(() -> new ApiException(ErrorCode.FORBIDDEN));
	}

	public void requireLeader(Team team, long memberId) {
		if (!team.isLeader(memberId)) {
			throw new ApiException(ErrorCode.FORBIDDEN);
		}
	}

	// 지금 ACTIVE 관리자인가. 요청마다 DB로 확인하고 클라이언트가 보낸 값은 보지 않는다
	public boolean isAdmin(long memberId) {
		return memberRepository.existsByIdAndStatusAndRole(memberId, MemberStatus.ACTIVE, MemberRole.ADMIN);
	}

	// 팀장 전용 기능의 검사. 팀장이거나 시스템 관리자면 통과하고, 관리자 권한으로 통과했으면 true
	public boolean requireLeaderOrAdmin(Team team, long memberId) {
		if (team.isLeader(memberId)) {
			return false;
		}
		if (isAdmin(memberId)) {
			return true;
		}
		throw new ApiException(ErrorCode.FORBIDDEN);
	}

	// 팀원 전용 조회의 검사. 그 팀의 현재 팀원이거나 시스템 관리자면 통과하고, 팀원이 아닌 관리자로 통과했으면 true
	public boolean requireMemberOrAdmin(long teamId, long memberId) {
		if (teamMemberRepository.existsByTeamIdAndMemberIdAndLeftAtIsNull(teamId, memberId)) {
			return false;
		}
		if (isAdmin(memberId)) {
			return true;
		}
		throw new ApiException(ErrorCode.FORBIDDEN);
	}

	// 팀 현황판 조회의 검사. 공개 팀은 회원 누구나, 비공개 팀은 팀원 전용 조회와 같다 (2026-12-26 사용자 결정).
	// 관리자 권한으로 비공개 팀을 봤으면 true
	public boolean requireBoardViewer(Team team, long memberId) {
		return !team.isPublic() && requireMemberOrAdmin(team.getId(), memberId);
	}

	// 응답에 싣는 "내가 참가한 시각". 팀원이면 실제 시각, 팀원이 아닌 시스템 관리자는 null, 그 밖은 E-09
	public LocalDateTime requireJoinedAtOrAdmin(long teamId, long memberId) {
		Optional<TeamMember> membership = teamMemberRepository.findByTeamIdAndMemberIdAndLeftAtIsNull(teamId, memberId);
		if (membership.isPresent()) {
			return membership.get().getJoinedAt();
		}
		if (isAdmin(memberId)) {
			return null;
		}
		throw new ApiException(ErrorCode.FORBIDDEN);
	}

	// 관리자 권한으로 쓴 팀 기능을 서버 로그에 남긴다. 추방·팀 삭제는 admin_action_log에도 따로 남긴다. 숫자 id만 적는다
	public void logAdminUse(String action, long adminId, long teamId, Long targetId) {
		log.info("관리자 팀 기능 사용: action={}, adminId={}, teamId={}, targetId={}", action, adminId, teamId, targetId);
	}

	// 글 수정 전에 입력의 팀 행을 FOR SHARE로 먼저 잠근다. 잠금 순서를 팀 → 글 색인 → 회원으로 맞춘다
	@Transactional(propagation = Propagation.MANDATORY)
	public void lockForLink(Long teamId) {
		if (teamId != null) {
			teamRepository.findByIdForShare(teamId);
		}
	}

	// 글·댓글 수정용 팀장 권한: 연결된 팀이 삭제되지 않았고 내가 지금 그 팀의 팀장일 때만 true (기능명세서 2장, BD-03·BD-04).
	// 연결이 없거나 팀이 삭제됐으면 권한도 없고, 위임으로 팀장이 바뀌면 읽는 시점의 새 팀장에게 옮겨간다
	public boolean isLeaderOfAliveTeam(Long teamId, long memberId) {
		return teamId != null && teamRepository.findById(teamId).filter(team -> !team.isDeleted())
				.map(team -> team.isLeader(memberId)).orElse(false);
	}

	// 글에 연결하는 팀: 지금 내가 소속인 삭제되지 않은 팀만 (기능명세서 2장·3장, E-23과 같은 쪽의 입력 검증).
	// 팀 행을 FOR SHARE로 잠근 뒤 확인한다. 팀 삭제(FOR UPDATE)와 겹치면 한쪽이 커밋될 때까지 기다려
	// 삭제된 팀에 글이 연결된 채 남지 않는다 (S2-01). 글 저장과 같은 트랜잭션 안에서 부른다
	@Transactional(propagation = Propagation.MANDATORY)
	public void requireLinkable(Long teamId, long memberId) {
		if (teamId == null) {
			return;
		}
		Optional<Team> team = teamRepository.findByIdForShare(teamId).filter(t -> !t.isDeleted());
		if (team.isEmpty() || !teamMemberRepository.existsByTeamIdAndMemberIdAndLeftAtIsNull(teamId, memberId)) {
			throw new ApiException(ErrorCode.POST_TEAM_INVALID);
		}
	}

}
