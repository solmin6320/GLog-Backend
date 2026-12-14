package com.jandilog.team.service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.pagination.CursorPage;
import com.jandilog.common.pagination.PageSlice;
import com.jandilog.common.validation.InputRules;
import com.jandilog.member.domain.Member;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.team.domain.InvitationStatus;
import com.jandilog.team.domain.Team;
import com.jandilog.team.domain.TeamInvitation;
import com.jandilog.team.domain.TeamJoinedBy;
import com.jandilog.team.domain.TeamMember;
import com.jandilog.team.dto.ReceivedInvitationResponse;
import com.jandilog.team.dto.SentInvitationResponse;
import com.jandilog.team.dto.TeamPersonResponse;
import com.jandilog.team.dto.TeamTimes;
import com.jandilog.team.repository.TeamInvitationRepository;
import com.jandilog.team.repository.TeamMemberAccountRepository;
import com.jandilog.team.repository.TeamMemberRepository;
import com.jandilog.team.repository.TeamRepository;

// 아이디 초대 (기능명세서 2장, 화면설계서 TM-04·TM-06). 팀원(팀장 포함)·시스템 관리자가 GitHub 아이디나 회원 id로 초대하고,
// 상대가 받은 초대에서 수락·거절한다(팀원 누구나는 2026-12-14 사용자 결정).
// 추방한 지 1년 안의 회원은 팀장·시스템 관리자만 다시 초대한다(초대코드 차단 키와 같은 기준). 복귀하면 그 팀 경고 카테고리를 되살린다 (Q-02)
@Service
public class TeamInvitationService {

	// GitHub 아이디 형식: 영문자·숫자·하이픈, 최대 39자
	private static final Pattern GITHUB_LOGIN = Pattern.compile("^[A-Za-z0-9](?:[A-Za-z0-9-]{0,38})$");

	private final TeamRepository teamRepository;
	private final TeamMemberRepository teamMemberRepository;
	private final TeamInvitationRepository invitationRepository;
	private final TeamMemberAccountRepository accountRepository;
	private final TeamAccessService access;
	private final TeamService teamService;
	private final TeamMembershipWriter membershipWriter;
	private final TeamWarningService warningService;
	private final TeamBanService banService;
	private final Clock clock;

	public TeamInvitationService(TeamRepository teamRepository, TeamMemberRepository teamMemberRepository,
			TeamInvitationRepository invitationRepository, TeamMemberAccountRepository accountRepository,
			TeamAccessService access, TeamService teamService, TeamMembershipWriter membershipWriter,
			TeamWarningService warningService, TeamBanService banService, Clock clock) {
		this.teamRepository = teamRepository;
		this.teamMemberRepository = teamMemberRepository;
		this.invitationRepository = invitationRepository;
		this.accountRepository = accountRepository;
		this.access = access;
		this.teamService = teamService;
		this.membershipWriter = membershipWriter;
		this.warningService = warningService;
		this.banService = banService;
		this.clock = clock;
	}

	// GitHub 아이디로 초대한다. null 아이디는 빈 아이디로 본다(INVITEE_NOT_FOUND). 같은 클래스 안 호출이라 여기에도 트랜잭션을 건다
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public SentInvitationResponse invite(long actorId, long teamId, String rawLogin) {
		return invite(actorId, teamId, rawLogin == null ? "" : rawLogin, null);
	}

	// 팀원(팀장 포함)이나 시스템 관리자가 GitHub 아이디 또는 회원 id(둘 중 하나만)로 초대한다. 가입한(ACTIVE) 회원 중에서만 찾고(E-15),
	// 이미 팀원이면 만들지 않으며(E-16), 같은 사람에게 대기 중인 초대가 있으면 하나 더 만들지 않는다.
	// 추방한 지 1년 안의 회원을 팀장·관리자가 아닌 팀원이 보내면 FORBIDDEN
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public SentInvitationResponse invite(long actorId, long teamId, String rawLogin, String rawMemberId) {
		if ((rawLogin == null) == (rawMemberId == null)) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		Team team = access.requireAliveForUpdate(teamId);
		boolean leader = team.isLeader(actorId);
		boolean asAdmin = !leader && access.isAdmin(actorId);
		if (!leader && !asAdmin) {
			access.requireMembership(teamId, actorId);
		}

		Member invitee = rawLogin != null ? findInvitee(rawLogin) : findInviteeById(rawMemberId);
		if (teamMemberRepository.existsByTeamIdAndMemberIdAndLeftAtIsNull(teamId, invitee.getId())) {
			throw new ApiException(ErrorCode.INVITEE_ALREADY_MEMBER);
		}
		// 추방 사실은 알리지 않는다
		if (!leader && !asAdmin && banService.isBanned(teamId, invitee.getId())) {
			throw new ApiException(ErrorCode.FORBIDDEN);
		}
		// 팀 행 잠금 안에서 확인하므로 동시에 두 번 보내도 한 건만 만들어진다
		if (invitationRepository.existsByTeamIdAndInviteeIdAndStatus(teamId, invitee.getId(),
				InvitationStatus.PENDING)) {
			throw new ApiException(ErrorCode.INVITATION_DUPLICATE);
		}
		TeamInvitation invitation = invitationRepository.saveAndFlush(TeamInvitation.create(teamId, invitee.getId(),
				actorId, LocalDateTime.now(clock).truncatedTo(ChronoUnit.SECONDS)));
		if (asAdmin) {
			access.logAdminUse("초대", actorId, teamId, invitee.getId());
		}
		Member sender = teamService.membersById(List.of(actorId)).get(actorId);
		return new SentInvitationResponse(invitation.getId(), TeamPersonResponse.from(invitee),
				TeamPersonResponse.from(sender), TeamTimes.format(invitation.getCreatedAt()));
	}

	// TM-06 ③ 보낸 초대(대기 중), 최신순. 팀장과 시스템 관리자만. 커서 기반 20개 (Q-06)
	@Transactional(readOnly = true)
	public CursorPage<SentInvitationResponse> sent(long actorId, long teamId, String cursor) {
		Team team = access.requireAlive(teamId);
		if (access.requireLeaderOrAdmin(team, actorId)) {
			access.logAdminUse("보낸 초대 조회", actorId, teamId, null);
		}
		TeamCursor after = TeamCursor.parse(cursor);

		List<TeamInvitation> rows = after == null
				? invitationRepository.findSentPage(teamId, TeamCursor.fetchSize())
				: invitationRepository.findSentPageAfter(teamId, after.time(), after.id(), TeamCursor.fetchSize());
		PageSlice<TeamInvitation> page = TeamCursor.slice(rows, i -> new TeamCursor(i.getCreatedAt(), i.getId()));
		List<Long> personIds = new ArrayList<>();
		personIds.add(team.getLeaderId());
		for (TeamInvitation invitation : page.rows()) {
			personIds.add(invitation.getInviteeId());
			if (invitation.getInvitedBy() != null) {
				personIds.add(invitation.getInvitedBy());
			}
		}
		Map<Long, Member> people = teamService.membersById(personIds.stream().distinct().toList());

		List<SentInvitationResponse> items = new ArrayList<>();
		for (TeamInvitation invitation : page.rows()) {
			Member invitee = people.get(invitation.getInviteeId());
			Member sender = senderOf(invitation, team.getLeaderId(), people);
			if (invitee != null && sender != null) {
				items.add(new SentInvitationResponse(invitation.getId(), TeamPersonResponse.from(invitee),
						TeamPersonResponse.from(sender), TeamTimes.format(invitation.getCreatedAt())));
			}
		}
		return new CursorPage<>(items, page.nextCursor());
	}

	// 초대 철회(TM-06 ③ [취소], 프로필 [초대 취소]). 팀장·시스템 관리자, 그리고 그 초대를 보낸 본인(지금 그 팀 팀원)만.
	// 대기 중인 초대만 지운다
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public void cancel(long actorId, long invitationId) {
		long teamId = invitationRepository.findTeamIdById(invitationId)
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		Team team = access.requireAliveForUpdate(teamId);
		boolean leader = team.isLeader(actorId);
		boolean asAdmin = !leader && access.isAdmin(actorId);
		Optional<TeamInvitation> found = invitationRepository.findByIdForUpdate(invitationId);
		if (!leader && !asAdmin) {
			boolean ownInvitation = found.map(i -> i.getInvitedBy() != null && i.getInvitedBy() == actorId)
					.orElse(false);
			if (!ownInvitation || !teamMemberRepository.existsByTeamIdAndMemberIdAndLeftAtIsNull(teamId, actorId)) {
				throw new ApiException(ErrorCode.FORBIDDEN);
			}
		}
		TeamInvitation invitation = found.filter(TeamInvitation::isPending)
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		invitationRepository.delete(invitation);
		if (asAdmin) {
			access.logAdminUse("초대 철회", actorId, teamId, invitation.getInviteeId());
		}
	}

	// TM-04: 받은 초대, 최신순. 삭제된 팀의 초대는 빠진다. 비공개 팀도 당사자에게는 실제 이름. 커서 기반 20개 (Q-06)
	@Transactional(readOnly = true)
	public CursorPage<ReceivedInvitationResponse> received(long memberId, String cursor) {
		TeamCursor after = TeamCursor.parse(cursor);
		List<TeamInvitation> rows = after == null
				? invitationRepository.findReceivedPage(memberId, TeamCursor.fetchSize())
				: invitationRepository.findReceivedPageAfter(memberId, after.time(), after.id(), TeamCursor.fetchSize());
		PageSlice<TeamInvitation> page = TeamCursor.slice(rows, i -> new TeamCursor(i.getCreatedAt(), i.getId()));
		if (page.rows().isEmpty()) {
			return new CursorPage<>(List.of(), null);
		}
		Map<Long, Team> teams = new HashMap<>();
		for (Team team : teamRepository.findByIdIn(page.rows().stream().map(TeamInvitation::getTeamId).toList())) {
			teams.put(team.getId(), team);
		}
		List<Long> personIds = new ArrayList<>(teams.values().stream().map(Team::getLeaderId).toList());
		page.rows().stream().map(TeamInvitation::getInvitedBy).filter(id -> id != null).forEach(personIds::add);
		Map<Long, Member> people = teamService.membersById(personIds.stream().distinct().toList());

		List<ReceivedInvitationResponse> items = new ArrayList<>();
		for (TeamInvitation invitation : page.rows()) {
			Team team = teams.get(invitation.getTeamId());
			Member leader = team == null ? null : people.get(team.getLeaderId());
			if (team != null && leader != null) {
				Member sender = senderOf(invitation, team.getLeaderId(), people);
				items.add(new ReceivedInvitationResponse(invitation.getId(), team.getId(), team.getName(),
						TeamPersonResponse.from(leader), TeamPersonResponse.from(sender),
						TeamTimes.format(invitation.getCreatedAt())));
			}
		}
		return new CursorPage<>(items, page.nextCursor());
	}

	// 보낸 사람. 보낸 사람이 저장되지 않은 V7 전 초대는 그 팀의 현재 팀장으로 본다 (Q-20)
	private static Member senderOf(TeamInvitation invitation, long leaderId, Map<Long, Member> people) {
		Member sender = invitation.getInvitedBy() == null ? null : people.get(invitation.getInvitedBy());
		return sender != null ? sender : people.get(leaderId);
	}

	// 수락 시점에 이미 다른 경로로 참가했거나(E-17) 팀이 삭제됐으면(E-18) 초대를 정리하고 그 사유를 값으로 돌려준다.
	// 정리 결과가 커밋돼야 해서 예외를 던지지 않는다. 오류로 바꾸는 일은 커밋 뒤 컨트롤러가 한다
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public AcceptInvitationResult accept(long memberId, long invitationId) {
		long teamId = invitationRepository.findTeamIdById(invitationId)
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		// 팀 잠금 → 초대 잠금 순서. 팀을 잠근 뒤 초대를 새로 읽어 그 사이의 철회·거절을 반영한다
		Team team = teamRepository.findByIdForUpdate(teamId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		TeamInvitation invitation = invitationRepository.findByIdForUpdate(invitationId)
				.filter(i -> i.getInviteeId() == memberId && i.isPending())
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		LocalDateTime now = LocalDateTime.now(clock).truncatedTo(ChronoUnit.SECONDS);

		if (team.isDeleted()) {
			invitation.decline(now);
			return AcceptInvitationResult.failed(ErrorCode.TEAM_GONE);
		}
		if (teamMemberRepository.existsByTeamIdAndMemberIdAndLeftAtIsNull(teamId, memberId)) {
			invitation.accept(now);
			return AcceptInvitationResult.failed(ErrorCode.INVITATION_ALREADY_JOINED);
		}

		TeamMember membership = membershipWriter.add(teamId, memberId, TeamJoinedBy.INVITATION, null, now);
		invitation.accept(now);
		// 추방됐던 사람이 돌아오면 그 팀 카테고리를 되살리고 경고 삭제 표시를 푼다 (E-14, Q-02)
		warningService.restoreCategoriesOnReturn(memberId, teamId);
		return AcceptInvitationResult.joined(teamService.response(team, memberId, membership.getJoinedAt()));
	}

	// 거절: 그 초대를 닫는다. 받은 초대 목록에서 사라진다
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public void decline(long memberId, long invitationId) {
		TeamInvitation invitation = invitationRepository.findByIdForUpdate(invitationId)
				.filter(i -> i.getInviteeId() == memberId && i.isPending())
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		invitation.decline(LocalDateTime.now(clock).truncatedTo(ChronoUnit.SECONDS));
	}

	// 회원 id로 찾는다(프로필 [팀에 초대]). 숫자가 아니거나 ACTIVE가 아니면 없는 회원처럼 본다 (E-15)
	private Member findInviteeById(String rawMemberId) {
		long id;
		try {
			id = Long.parseLong(rawMemberId.strip());
		} catch (NumberFormatException e) {
			throw new ApiException(ErrorCode.INVITEE_NOT_FOUND);
		}
		return accountRepository.findByIdAndStatus(id, MemberStatus.ACTIVE)
				.orElseThrow(() -> new ApiException(ErrorCode.INVITEE_NOT_FOUND));
	}

	// 가입한 활성 회원만 초대할 수 있다. 없는 아이디는 E-15
	private Member findInvitee(String rawLogin) {
		String login = InputRules.trimBlank(rawLogin);
		if (login.startsWith("@")) {
			login = login.substring(1);
		}
		if (!GITHUB_LOGIN.matcher(login).matches()) {
			throw new ApiException(ErrorCode.INVITEE_NOT_FOUND);
		}
		return accountRepository.findByLoginAndStatus(login, MemberStatus.ACTIVE).stream().findFirst()
				.orElseThrow(() -> new ApiException(ErrorCode.INVITEE_NOT_FOUND));
	}

}
