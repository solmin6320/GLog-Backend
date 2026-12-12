package com.jandilog.member.service;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.jandilog.common.config.AdminProperties;
import com.jandilog.member.domain.Member;
import com.jandilog.member.domain.MemberRole;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.repository.MemberRepository;

@Service
public class MemberService {

	private static final Logger log = LoggerFactory.getLogger(MemberService.class);
	private static final int NICKNAME_MAX_LENGTH = 30;
	// GitHub 프로필 사진만 받는다 (2026-12-05 사용자 결정). 컬럼 길이 512
	private static final String PROFILE_IMAGE_HOST = "avatars.githubusercontent.com";
	private static final String PROFILE_IMAGE_PREFIX = "https://" + PROFILE_IMAGE_HOST + "/";
	private static final int PROFILE_IMAGE_MAX_LENGTH = 512;

	private final MemberRepository memberRepository;
	private final Clock clock;
	private final ApplicationEventPublisher eventPublisher;
	// ADMIN_GITHUB_IDS에 적힌 GitHub 숫자 id. 비어 있으면 아무도 승격되지 않는다
	private final Set<Long> adminGithubIds;

	public MemberService(MemberRepository memberRepository, Clock clock, AdminProperties adminProperties,
			ApplicationEventPublisher eventPublisher) {
		this.memberRepository = memberRepository;
		this.clock = clock;
		this.eventPublisher = eventPublisher;
		this.adminGithubIds = adminProperties.githubIdSet();
	}

	// GitHub 숫자 id로 회원을 찾아 login·nickname·프로필 사진을 갱신하고, 없으면 바로 쓰는 일반 활성 회원으로 만든다(가입 승인 없음).
	// 이미 있는 승인 대기·거절 회원의 상태는 로그인으로 바꾸지 않는다.
	// ADMIN_GITHUB_IDS에 있는 id는 새 회원이면 처음부터 활성 관리자, 기존 승인 대기·활성 회원이면 활성 관리자로 올린다.
	// 가입 거절 회원은 목록에 있어도 올리지 않는다. 로그인은 호출하는 쪽이 거절 계정으로 막는다 (Q-22, 2026-12-10).
	// 목록에서 빠져도 기존 관리자를 강등하지 않는다. admin_action_log에는 남기지 않고 로그에만 승격 사실을 남긴다
	@Transactional
	public Member loginWithGithub(long githubId, String githubLogin, String githubName, String githubAvatarUrl) {
		String nickname = toNickname(githubName, githubLogin);
		String profileImageUrl = toProfileImageUrl(githubAvatarUrl);
		boolean listedAdmin = adminGithubIds.contains(githubId);
		Member member = memberRepository.findByGithubId(githubId).orElse(null);
		if (member == null) {
			LocalDateTime now = LocalDateTime.now(clock);
			Member newMember = listedAdmin
					? Member.createAdmin(githubId, githubLogin, nickname, now)
					: Member.createActive(githubId, githubLogin, nickname, now);
			newMember.changeProfileImage(profileImageUrl);
			Member created = memberRepository.saveAndFlush(newMember);
			if (listedAdmin) {
				log.info("관리자 목록의 GitHub 계정이라 처음부터 관리자로 만들었어요 (memberId={})", created.getId());
			}
			// 커밋 뒤 프로필 잔디 전체 이력 채우기
			eventPublisher.publishEvent(new GrassHistoryFillRequestedEvent(created.getId(), githubId, githubLogin));
			return created;
		}
		member.syncGithubProfile(githubLogin, nickname, profileImageUrl);
		// 커밋 뒤 아이디 불일치 보류 재판정 (Q-S06)
		eventPublisher.publishEvent(new MemberLoggedInEvent(member.getId()));
		if (member.getStatus() != MemberStatus.REJECTED) {
			eventPublisher.publishEvent(new GrassHistoryFillRequestedEvent(member.getId(), githubId, githubLogin));
		}
		if (listedAdmin && member.getStatus() != MemberStatus.REJECTED
				&& !(member.getStatus() == MemberStatus.ACTIVE && member.getRole() == MemberRole.ADMIN)) {
			return promoteToAdmin(member);
		}
		return member;
	}

	// 조건부 UPDATE라 동시에 로그인해도 한 번만 바뀐다. 이미 승인된 회원은 원래 승인 시각을 지킨다
	private Member promoteToAdmin(Member member) {
		long id = member.getId();
		MemberStatus beforeStatus = member.getStatus();
		MemberRole beforeRole = member.getRole();
		LocalDateTime approvedAt = beforeStatus == MemberStatus.ACTIVE && member.getApprovedAt() != null
				? member.getApprovedAt() : LocalDateTime.now(clock);
		int changed = memberRepository.promoteToAdmin(id, MemberStatus.ACTIVE, MemberRole.ADMIN, approvedAt);
		if (changed > 0) {
			log.info("관리자 목록의 GitHub 계정을 관리자로 승격했어요 (memberId={}, 이전 상태={}, 이전 역할={})", id, beforeStatus,
					beforeRole);
		}
		// 다른 로그인이 먼저 올린 경우도 최신 값을 읽도록 잠금 읽기로 다시 읽는다
		return memberRepository.findByIdForShare(id).orElseThrow();
	}

	// GitHub 표시 이름이 비었으면 아이디를 쓰고, 컬럼 길이(30자)에 맞춘다
	static String toNickname(String githubName, String githubLogin) {
		String base = (githubName == null || githubName.isBlank()) ? githubLogin : githubName.strip();
		if (base.codePointCount(0, base.length()) > NICKNAME_MAX_LENGTH) {
			base = base.substring(0, base.offsetByCodePoints(0, NICKNAME_MAX_LENGTH));
		}
		return base;
	}

	// GitHub 사진 주소(https://avatars.githubusercontent.com/)이고 512자 이하일 때만 쓴다. 아니면 null(기존 값 유지).
	// ASCII 0x21~0x7E 밖의 문자·따옴표·꺾쇠·역슬래시가 있거나 호스트·포트·사용자 정보가 다르면 거부한다. 주소 값은 로그에 남기지 않는다
	static String toProfileImageUrl(String githubAvatarUrl) {
		if (githubAvatarUrl == null || githubAvatarUrl.length() > PROFILE_IMAGE_MAX_LENGTH
				|| !githubAvatarUrl.startsWith(PROFILE_IMAGE_PREFIX) || hasUnsafeChar(githubAvatarUrl)) {
			return null;
		}
		try {
			URI uri = new URI(githubAvatarUrl);
			if (!"https".equals(uri.getScheme()) || !PROFILE_IMAGE_HOST.equals(uri.getHost())
					|| uri.getRawUserInfo() != null || uri.getPort() != -1) {
				return null;
			}
		} catch (URISyntaxException e) {
			return null;
		}
		return githubAvatarUrl;
	}

	private static boolean hasUnsafeChar(String value) {
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			if (c < 0x21 || c > 0x7E || c == '"' || c == '\'' || c == '<' || c == '>' || c == '\\') {
				return true;
			}
		}
		return false;
	}

}
