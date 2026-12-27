package com.jandilog.member.dto;

import java.time.format.DateTimeFormatter;

import com.jandilog.member.domain.Member;
import com.jandilog.member.domain.MemberRole;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.domain.MemberSuspension;

// 회원 명단·관리자 지정·이용 정지 행. 판단에 필요한 것만 담는다 (팀·활동 이력 없음). 시각은 KST ISO-8601.
// suspendedAt·suspendReason은 지금 정지 중일 때만 있다
public record AdminMemberResponse(
		Long id,
		String githubLogin,
		String nickname,
		String profileImageUrl,
		MemberStatus status,
		MemberRole role,
		String createdAt,
		String suspendedAt,
		String suspendReason) {

	public static AdminMemberResponse from(Member member) {
		return of(member, null);
	}

	public static AdminMemberResponse of(Member member, MemberSuspension suspension) {
		boolean suspended = member.getStatus() == MemberStatus.SUSPENDED && suspension != null;
		return new AdminMemberResponse(member.getId(), member.getGithubLogin(), member.getNickname(),
				member.getProfileImageUrl(), member.getStatus(), member.getRole(), DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(member.getCreatedAt()),
				suspended ? DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(suspension.getSuspendedAt()) : null,
				suspended ? suspension.getReason() : null);
	}

}
