package com.jandilog.member.service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.stream.LongStream;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.jandilog.admin.domain.AdminActionLog;
import com.jandilog.admin.domain.AdminActionType;
import com.jandilog.admin.repository.AdminActionLogRepository;
import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.member.domain.Member;
import com.jandilog.member.domain.MemberRole;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.dto.AdminMemberResponse;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.warning.repository.MemberLockRepository;

// 관리자 지정 (2026-10-29 사용자 지시, 현재 관리자가 승인)
@Service
public class MemberAdminService {

	private static final String TARGET_TYPE_MEMBER = "MEMBER";

	private final MemberRepository memberRepository;
	private final MemberLockRepository memberLockRepository;
	private final AdminActionLogRepository actionLogRepository;
	private final Clock clock;

	public MemberAdminService(MemberRepository memberRepository, MemberLockRepository memberLockRepository,
			AdminActionLogRepository actionLogRepository, Clock clock) {
		this.memberRepository = memberRepository;
		this.memberLockRepository = memberLockRepository;
		this.actionLogRepository = actionLogRepository;
		this.clock = clock;
	}

	// 활성 일반 회원만 관리자로 올린다. 이미 관리자인 회원은 CONFLICT. 되돌릴 수 없는 행동이라 admin_action_log에 남긴다
	@Transactional
	public AdminMemberResponse promoteToAdmin(long adminId, String memberId) {
		long id = parseId(memberId);
		lockInOrder(adminId, id);
		int updated = memberRepository.changeRole(id, MemberStatus.ACTIVE, MemberRole.MEMBER, MemberRole.ADMIN);
		AdminMemberResponse result = afterTransition(id, updated);
		actionLogRepository.save(AdminActionLog.of(adminId, AdminActionType.PROMOTE_ADMIN, TARGET_TYPE_MEMBER,
				Long.toString(id), null, LocalDateTime.now(clock)));
		return result;
	}

	// 역할 갱신과 기록이 관리자 FK로 잡는 두 회원 행을 id 오름차순으로 먼저 잠근다. 회원 전체를 잠그는 면제 기간 등록과 교착하지 않게 한다
	private void lockInOrder(long adminId, long targetId) {
		LongStream.of(adminId, targetId).distinct().sorted().forEach(memberLockRepository::findLockedById);
	}

	// 갱신 0건이면 없는 회원(404)과 이미 다른 상태(409)를 구분한다
	private AdminMemberResponse afterTransition(long id, int updated) {
		Member member = memberRepository.findById(id)
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		if (updated == 0) {
			throw new ApiException(ErrorCode.CONFLICT);
		}
		return AdminMemberResponse.from(member);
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

}
