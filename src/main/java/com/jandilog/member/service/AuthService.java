package com.jandilog.member.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.jandilog.common.config.AuthProperties;
import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.security.JwtTokenService;
import com.jandilog.common.security.JwtTokenService.IssuedToken;
import com.jandilog.member.domain.Member;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.dto.AuthPayload;
import com.jandilog.member.dto.MeResponse;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.member.repository.MemberSuspensionRepository;
import com.jandilog.member.service.AuthCodeService.AuthCode;

@Service
public class AuthService {

	private static final Logger log = LoggerFactory.getLogger(AuthService.class);

	private final AuthCodeService authCodeService;
	private final MemberRepository memberRepository;
	private final JwtTokenService jwtTokenService;
	private final MemberSuspensionRepository suspensionRepository;
	private final boolean requireCodeVerifier;

	public AuthService(AuthCodeService authCodeService, MemberRepository memberRepository,
			JwtTokenService jwtTokenService, MemberSuspensionRepository suspensionRepository,
			AuthProperties authProperties) {
		this.authCodeService = authCodeService;
		this.memberRepository = memberRepository;
		this.jwtTokenService = jwtTokenService;
		this.suspensionRepository = suspensionRepository;
		this.requireCodeVerifier = authProperties.requireCodeVerifier();
		if (!requireCodeVerifier) {
			log.warn("code_challenge 없이 발급한 일회용 코드도 교환을 허용해요 (AUTH_REQUIRE_CODE_VERIFIER=false)");
		}
	}

	// 일회용 코드를 JWT로 바꾼다. 코드는 읽는 즉시 지워진다 (E-05, E-06)
	public AuthPayload exchange(String code, String codeVerifier) {
		AuthCode authCode = authCodeService.consume(code)
				.orElseThrow(() -> new ApiException(ErrorCode.AUTH_CODE_INVALID));
		if (!boundToCaller(authCode, codeVerifier)) {
			throw new ApiException(ErrorCode.AUTH_CODE_INVALID);
		}
		Member member = memberRepository.findById(authCode.memberId())
				.orElseThrow(() -> new ApiException(ErrorCode.AUTH_CODE_INVALID));
		// 정지 계정도 토큰을 받는다. me 밖은 ACCOUNT_SUSPENDED로 막힌다 (기능명세서 9장 '회원 관리')
		IssuedToken token = jwtTokenService.issue(member.getId());
		return new AuthPayload(token.value(), (int) token.expiresInSeconds(), toMe(member));
	}

	private MeResponse toMe(Member member) {
		return MeResponse.of(member, member.getStatus() == MemberStatus.SUSPENDED
				? suspensionRepository.findByMemberIdAndReleasedAtIsNull(member.getId()).orElse(null)
				: null);
	}

	// 로그인을 시작한 브라우저·앱만 코드를 바꿀 수 있게 code_challenge와 code_verifier를 맞춰 본다
	private boolean boundToCaller(AuthCode authCode, String codeVerifier) {
		if (authCode.codeChallenge() != null) {
			return AuthCodeService.verifies(authCode.codeChallenge(), codeVerifier);
		}
		if (codeVerifier != null) {
			return false;
		}
		return !requireCodeVerifier;
	}

	public MeResponse me(long memberId) {
		return memberRepository.findById(memberId)
				.map(this::toMe)
				.orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
	}

}
