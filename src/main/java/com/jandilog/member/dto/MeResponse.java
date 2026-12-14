package com.jandilog.member.dto;

import java.time.format.DateTimeFormatter;

import com.jandilog.member.domain.Member;
import com.jandilog.member.domain.MemberRole;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.domain.MemberSuspension;

// GraphQL Me 타입. 정지 계정은 정지 시각·사유를 함께 싣는다 (AU-03 이용 정지 안내). suspendedAt은 KST ISO-8601
public record MeResponse(
		Long id,
		String githubLogin,
		String nickname,
		String profileImageUrl,
		MemberStatus status,
		MemberRole role,
		String suspendedAt,
		String suspendReason) {

	public static MeResponse from(Member member) {
		return of(member, null);
	}

	// suspension: 지금 풀리지 않은 정지. 활성 회원이면 null
	public static MeResponse of(Member member, MemberSuspension suspension) {
		boolean suspended = member.getStatus() == MemberStatus.SUSPENDED && suspension != null;
		return new MeResponse(member.getId(), member.getGithubLogin(), member.getNickname(),
				member.getProfileImageUrl(), member.getStatus(), member.getRole(),
				suspended ? DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(suspension.getSuspendedAt()) : null,
				suspended ? suspension.getReason() : null);
	}

}
