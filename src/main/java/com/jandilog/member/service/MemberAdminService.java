package com.jandilog.member.service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.jandilog.admin.domain.AdminActionLog;
import com.jandilog.admin.domain.AdminActionType;
import com.jandilog.admin.repository.AdminActionLogRepository;
import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.pagination.CursorCodec;
import com.jandilog.common.pagination.CursorPage;
import com.jandilog.common.pagination.PageSlice;
import com.jandilog.common.validation.InputRules;
import com.jandilog.member.domain.Member;
import com.jandilog.member.domain.MemberRole;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.domain.MemberSuspension;
import com.jandilog.member.dto.AdminMemberResponse;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.member.repository.MemberSuspensionRepository;
import com.jandilog.team.domain.Team;
import com.jandilog.team.service.TeamLeaderSuccession;
import com.jandilog.warning.repository.MemberLockRepository;

// 회원 관리(기능명세서 9장 '회원 관리', 2026-12-12·12-14 사용자 결정)와 관리자 지정(2026-10-29 사용자 지시).
// 권한 검사는 호출하는 쪽(@PreAuthorize ADMIN) 몫이다
@Service
public class MemberAdminService {

	private static final Logger log = LoggerFactory.getLogger(MemberAdminService.class);
	private static final String TARGET_TYPE_MEMBER = "MEMBER";
	static final int REASON_MAX_LENGTH = 500;
	// 정지와 팀장 넘김을 한 트랜잭션으로 시도하는 횟수. 넘으면 정지를 먼저 커밋하고 팀장을 넘긴다
	static final int SUSPEND_ATTEMPTS = 2;

	private final MemberRepository memberRepository;
	private final MemberSuspensionRepository suspensionRepository;
	private final MemberLockRepository memberLockRepository;
	private final AdminActionLogRepository actionLogRepository;
	private final TeamLeaderSuccession succession;
	private final ApplicationEventPublisher events;
	private final TransactionTemplate readCommitted;
	private final Clock clock;

	public MemberAdminService(MemberRepository memberRepository, MemberSuspensionRepository suspensionRepository,
			MemberLockRepository memberLockRepository, AdminActionLogRepository actionLogRepository,
			TeamLeaderSuccession succession, ApplicationEventPublisher events,
			PlatformTransactionManager transactionManager, Clock clock) {
		this.memberRepository = memberRepository;
		this.suspensionRepository = suspensionRepository;
		this.memberLockRepository = memberLockRepository;
		this.actionLogRepository = actionLogRepository;
		this.succession = succession;
		this.events = events;
		this.readCommitted = new TransactionTemplate(transactionManager);
		this.readCommitted.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
		this.clock = clock;
	}

	// 전체 회원 명단. 검색어는 searchMembers와 같은 규칙이고 비었으면 전체, 상태가 없으면 모든 상태 (Q-06 커서 20개)
	@Transactional(readOnly = true)
	public CursorPage<AdminMemberResponse> list(String rawQuery, MemberStatus status, String cursor) {
		String query = normalizeQuery(rawQuery);
		String contains = query == null ? "%" : "%" + InputRules.likeEscape(query) + "%";
		Set<MemberStatus> statuses = status == null ? EnumSet.allOf(MemberStatus.class) : EnumSet.of(status);
		MemberListCursor after = MemberListCursor.parse(cursor);
		PageRequest fetch = PageRequest.of(0, CursorCodec.PAGE_SIZE + 1);
		List<Member> rows = after == null
				? memberRepository.findAdminPage(statuses, contains, fetch)
				: memberRepository.findAdminPageAfter(statuses, contains, after.createdAt(), after.id(), fetch);
		PageSlice<Member> page = PageSlice.of(rows,
				member -> new MemberListCursor(member.getCreatedAt(), member.getId()).encode());
		List<Long> suspendedIds = page.rows().stream().filter(m -> m.getStatus() == MemberStatus.SUSPENDED)
				.map(Member::getId).toList();
		Map<Long, MemberSuspension> suspensions = suspendedIds.isEmpty() ? Map.of()
				: suspensionRepository.findByMemberIdInAndReleasedAtIsNull(suspendedIds).stream()
						.collect(Collectors.toMap(MemberSuspension::getMemberId, Function.identity()));
		List<AdminMemberResponse> items = new ArrayList<>(page.rows().size());
		for (Member member : page.rows()) {
			items.add(AdminMemberResponse.of(member, suspensions.get(member.getId())));
		}
		return new CursorPage<>(items, page.nextCursor());
	}

	// 활성 일반 회원만 관리자로 올린다. 이미 관리자이거나 정지된 회원은 CONFLICT. 되돌릴 수 없는 행동이라 admin_action_log에 남긴다
	@Transactional
	public AdminMemberResponse promoteToAdmin(long adminId, String memberId) {
		long id = parseId(memberId);
		lockInOrder(List.of(adminId, id));
		int updated = memberRepository.changeRole(id, MemberStatus.ACTIVE, MemberRole.MEMBER, MemberRole.ADMIN);
		AdminMemberResponse result = afterTransition(id, updated, null);
		actionLogRepository.save(AdminActionLog.of(adminId, AdminActionType.PROMOTE_ADMIN, TARGET_TYPE_MEMBER,
				Long.toString(id), null, LocalDateTime.now(clock)));
		return result;
	}

	// 활성 일반 회원을 이용 정지한다. 관리자 자신·다른 관리자·이미 정지된 회원은 CONFLICT.
	// 같은 트랜잭션에서 그 회원이 팀장인 팀마다 가장 먼저 들어온 ACTIVE 팀원에게 팀장을 넘긴다(넘길 사람이 없으면 그대로).
	// 잠금 순서: 팀 행(id 오름차순) → 회원 행(관리자·대상·넘겨받을 사람, id 오름차순). 잠그는 사이 팀장 자리나 넘겨받을 사람의
	// 상태가 바뀌었으면 롤백하고 처음부터 다시 한다. 계속 바뀌면 정지를 먼저 커밋한다. 정지된 회원은 새로 위임받을 수 없어
	// 넘길 팀이 더 늘지 않으므로, 위임을 주고받아 정지를 늦출 수 없다
	public AdminMemberResponse suspend(long adminId, String memberId, String rawReason) {
		long id = parseId(memberId);
		String reason = InputRules.reason(rawReason, REASON_MAX_LENGTH, ErrorCode.REASON_REQUIRED);
		for (int attempt = 1; attempt <= SUSPEND_ATTEMPTS; attempt++) {
			try {
				AdminMemberResponse result = readCommitted.execute(status -> suspendWithHandover(adminId, id, reason));
				log.info("회원 이용 정지: adminId={}, memberId={}", adminId, id);
				return result;
			} catch (LeadershipMoved e) {
				log.info("이용 정지 중 팀장 자리가 바뀌어 다시 시도해요 (memberId={}, 시도={})", id, attempt);
			}
		}
		SuspendedFirst suspended = readCommitted.execute(status -> suspendFirst(adminId, id, reason));
		log.info("회원 이용 정지(팀장 넘김은 이어서 처리): adminId={}, memberId={}", adminId, id);
		handOverTeams(id, suspended.ledTeamIds());
		return suspended.response();
	}

	private AdminMemberResponse suspendWithHandover(long adminId, long id, String reason) {
		requireExists(id);
		List<Team> teams = succession.lockTeamsLedBy(id);
		Map<Long, Long> successors = succession.successorsOf(teams);
		Set<Long> toLock = new TreeSet<>(successors.values());
		toLock.add(adminId);
		toLock.add(id);
		lockInOrder(toLock);
		// 잠그기 전에 읽은 팀장 자리·넘겨받을 사람이 그대로인지 최신 값으로 다시 본다
		if (!succession.aliveTeamIdsLedBy(id).equals(teams.stream().map(Team::getId).toList())
				|| !succession.allActive(successors.values())) {
			throw new LeadershipMoved();
		}
		AdminMemberResponse response = markSuspended(adminId, id, reason);
		for (Team team : teams) {
			Long successor = successors.get(team.getId());
			if (successor != null) {
				succession.assign(team, successor);
			}
		}
		return response;
	}

	// 팀 행을 잠그지 않고 정지만 한다. 대상 회원 행을 잠근 뒤라 진행 중이던 위임까지 반영된 팀장 팀 목록을 함께 돌려준다
	private SuspendedFirst suspendFirst(long adminId, long id, String reason) {
		requireExists(id);
		lockInOrder(List.of(adminId, id));
		AdminMemberResponse response = markSuspended(adminId, id, reason);
		return new SuspendedFirst(response, succession.aliveTeamIdsLedBy(id));
	}

	// 정지를 커밋한 뒤 팀마다 새 트랜잭션으로 팀장을 넘긴다. 한 팀이 실패해도 정지와 나머지 팀은 그대로 두고,
	// 실패한 팀은 시스템 관리자가 직접 위임한다
	private void handOverTeams(long id, List<Long> teamIds) {
		for (long teamId : teamIds) {
			try {
				readCommitted.executeWithoutResult(status -> succession.handOver(teamId, id));
			} catch (RuntimeException e) {
				log.error("이용 정지한 회원의 팀장 넘김 실패: memberId={}, teamId={}", id, teamId, e);
			}
		}
	}

	private void requireExists(long id) {
		if (!memberRepository.existsById(id)) {
			throw new ApiException(ErrorCode.NOT_FOUND);
		}
	}

	// 상태 변경 · 정지 이력 · 관리자 기록. 관리자와 대상 회원 행을 잠근 뒤에 부른다
	private AdminMemberResponse markSuspended(long adminId, long id, String reason) {
		int updated = memberRepository.changeStatus(id, MemberStatus.ACTIVE, Set.of(MemberRole.MEMBER),
				MemberStatus.SUSPENDED);
		if (updated == 0) {
			throw new ApiException(ErrorCode.CONFLICT);
		}
		LocalDateTime now = now();
		MemberSuspension suspension = suspensionRepository.saveAndFlush(MemberSuspension.start(id, adminId, reason, now));
		actionLogRepository.save(AdminActionLog.of(adminId, AdminActionType.SUSPEND_MEMBER, TARGET_TYPE_MEMBER,
				Long.toString(id), reason, now));
		events.publishEvent(new MemberSuspendedEvent(id));
		return afterTransition(id, updated, suspension);
	}

	// 이용 정지를 푼다. 정지된 회원이 아니면 CONFLICT. 넘어간 팀장 자리는 되돌리지 않는다
	@Transactional
	public AdminMemberResponse unsuspend(long adminId, String memberId) {
		long id = parseId(memberId);
		lockInOrder(List.of(adminId, id));
		int updated = memberRepository.changeStatus(id, MemberStatus.SUSPENDED, EnumSet.allOf(MemberRole.class),
				MemberStatus.ACTIVE);
		AdminMemberResponse result = afterTransition(id, updated, null);
		LocalDateTime now = now();
		suspensionRepository.findByMemberIdAndReleasedAtIsNull(id).ifPresent(open -> open.release(adminId, now));
		suspensionRepository.flush();
		actionLogRepository.save(AdminActionLog.of(adminId, AdminActionType.UNSUSPEND_MEMBER, TARGET_TYPE_MEMBER,
				Long.toString(id), null, now));
		log.info("회원 이용 정지 해제: adminId={}, memberId={}", adminId, id);
		return result;
	}

	// 상태·역할 갱신과 기록이 관리자 FK로 잡는 회원 행을 id 오름차순으로 먼저 잠근다. 회원 전체를 잠그는 면제 기간 등록과 교착하지 않게 한다.
	// 관리자 자신이 대상이면 같은 id가 두 번 와서 하나로 줄인다
	private void lockInOrder(Collection<Long> memberIds) {
		memberIds.stream().mapToLong(Long::longValue).distinct().sorted().forEach(memberLockRepository::findLockedById);
	}

	// 갱신 0건이면 없는 회원(404)과 이미 다른 상태(409)를 구분한다
	private AdminMemberResponse afterTransition(long id, int updated, MemberSuspension suspension) {
		Member member = memberRepository.findById(id)
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		if (updated == 0) {
			throw new ApiException(ErrorCode.CONFLICT);
		}
		return AdminMemberResponse.of(member, suspension);
	}

	// 앞뒤 빈 칸과 맨 앞 '@' 하나를 지운 뒤 비었으면 null(전체), 아니면 searchMembers와 같은 2~50자 검사
	static String normalizeQuery(String rawQuery) {
		String query = InputRules.trimBlank(rawQuery);
		if (query.startsWith("@")) {
			query = InputRules.trimBlank(query.substring(1));
		}
		if (query.isEmpty()) {
			return null;
		}
		int length = query.codePointCount(0, query.length());
		if (length < MemberSearchService.MIN_LENGTH || length > MemberSearchService.MAX_LENGTH) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		return query;
	}

	private LocalDateTime now() {
		return LocalDateTime.now(clock).truncatedTo(ChronoUnit.SECONDS);
	}

	private long parseId(String memberId) {
		try {
			long id = Long.parseLong(memberId);
			if (id > 0) {
				return id;
			}
		} catch (NumberFormatException e) {
			// 아래에서 같은 오류로 처리
		}
		throw new ApiException(ErrorCode.INVALID_INPUT);
	}

	// 먼저 커밋한 정지 결과와 이어서 넘길 팀
	private record SuspendedFirst(AdminMemberResponse response, List<Long> ledTeamIds) {
	}

	// 잠그는 사이 팀장 자리가 바뀜. 트랜잭션을 롤백하고 다시 시도한다
	private static final class LeadershipMoved extends RuntimeException {

		LeadershipMoved() {
			super(null, null, false, false);
		}

	}

}
