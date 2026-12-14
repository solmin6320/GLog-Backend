package com.jandilog.member.graphql;

import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;

import com.jandilog.common.security.AuthenticatedMember;
import com.jandilog.member.dto.AdminMemberResponse;
import com.jandilog.member.service.MemberAdminService;

// 관리자 지정(관리자 전용)
@Controller
public class MemberAdminController {

	private final MemberAdminService memberAdminService;

	public MemberAdminController(MemberAdminService memberAdminService) {
		this.memberAdminService = memberAdminService;
	}

	@MutationMapping
	@PreAuthorize("hasRole('ADMIN')")
	public AdminMemberResponse promoteMemberToAdmin(@AuthenticationPrincipal AuthenticatedMember admin,
			@Argument String memberId) {
		return memberAdminService.promoteToAdmin(admin.id(), memberId);
	}

}
