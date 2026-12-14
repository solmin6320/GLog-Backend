package com.jandilog.member.graphql;

import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;

import com.jandilog.common.pagination.CursorPage;
import com.jandilog.common.security.AuthenticatedMember;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.dto.AdminMemberResponse;
import com.jandilog.member.service.MemberAdminService;

// 회원 관리(명단·이용 정지·해제)와 관리자 지정. 모두 관리자 전용
@Controller
public class MemberAdminController {

	private final MemberAdminService memberAdminService;

	public MemberAdminController(MemberAdminService memberAdminService) {
		this.memberAdminService = memberAdminService;
	}

	@QueryMapping
	@PreAuthorize("hasRole('ADMIN')")
	public CursorPage<AdminMemberResponse> adminMembers(@Argument String query, @Argument MemberStatus status,
			@Argument String after) {
		return memberAdminService.list(query, status, after);
	}

	@MutationMapping
	@PreAuthorize("hasRole('ADMIN')")
	public AdminMemberResponse promoteMemberToAdmin(@AuthenticationPrincipal AuthenticatedMember admin,
			@Argument String memberId) {
		return memberAdminService.promoteToAdmin(admin.id(), memberId);
	}

	@MutationMapping
	@PreAuthorize("hasRole('ADMIN')")
	public AdminMemberResponse suspendMember(@AuthenticationPrincipal AuthenticatedMember admin,
			@Argument String memberId, @Argument String reason) {
		return memberAdminService.suspend(admin.id(), memberId, reason);
	}

	@MutationMapping
	@PreAuthorize("hasRole('ADMIN')")
	public AdminMemberResponse unsuspendMember(@AuthenticationPrincipal AuthenticatedMember admin,
			@Argument String memberId) {
		return memberAdminService.unsuspend(admin.id(), memberId);
	}

}
