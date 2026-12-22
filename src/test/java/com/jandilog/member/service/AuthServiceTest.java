package com.jandilog.member.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import com.jandilog.common.config.AuthProperties;
import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.security.JwtTokenService;
import com.jandilog.common.security.JwtTokenService.IssuedToken;
import com.jandilog.member.domain.Member;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.member.repository.MemberSuspensionRepository;
import com.jandilog.member.service.AuthCodeService.AuthCode;

// 일회용 코드 교환 때 code_challenge·code_verifier 바인딩 검사 (로그인을 시작한 브라우저·앱만 교환)
@ExtendWith(MockitoExtension.class)
class AuthServiceTest {

	private static final String CODE = "A".repeat(43);
	private static final String VERIFIER = "dBjftJeZ4CVP-mJ92K27uhbUJU1p1r_wW1gFWFOEjXk";
	private static final String CHALLENGE = "ngF5GsXcbwljx6u133FFr3Xht9xooA_DuaX_3QwODtc";
	private static final String OTHER_VERIFIER = "x".repeat(43);

	@Mock
	private AuthCodeService authCodeService;
	@Mock
	private MemberRepository memberRepository;
	@Mock
	private JwtTokenService jwtTokenService;
	@Mock
	private MemberSuspensionRepository suspensionRepository;

	@BeforeEach
	void setUp() {
		Member member = Member.createActive(100L, "octocat", "홍길동", LocalDateTime.of(2026, 1, 1, 0, 0));
		ReflectionTestUtils.setField(member, "id", 7L);
		lenient().when(memberRepository.findById(7L)).thenReturn(Optional.of(member));
		lenient().when(jwtTokenService.issue(7L)).thenReturn(new IssuedToken("token", 3600));
	}

	private AuthService service(boolean requireCodeVerifier) {
		AuthProperties properties = new AuthProperties("https://jandi.example.com", "jandilog://auth",
				new AuthProperties.Jwt("unit-test-secret-key-0123456789-abcdefghijklmnopqrstuvwxyz", "jandilog", 60),
				requireCodeVerifier);
		return new AuthService(authCodeService, memberRepository, jwtTokenService, suspensionRepository, properties);
	}

	private void codeBoundTo(String challenge) {
		when(authCodeService.consume(CODE)).thenReturn(Optional.of(new AuthCode(7L, challenge)));
	}

	private void assertRejected(AuthService service, String verifier) {
		assertThatThrownBy(() -> service.exchange(CODE, verifier))
				.isInstanceOf(ApiException.class)
				.extracting(e -> ((ApiException) e).getErrorCode())
				.isEqualTo(ErrorCode.AUTH_CODE_INVALID);
		verify(jwtTokenService, never()).issue(anyLong());
	}

	@Test
	void 묶인_코드는_맞는_verifier로만_토큰이_된다() {
		codeBoundTo(CHALLENGE);

		assertThat(service(true).exchange(CODE, VERIFIER).accessToken()).isEqualTo("token");
	}

	@Test
	void 남의_브라우저에서_만든_코드는_내_verifier로_바꿀_수_없다() {
		codeBoundTo(CHALLENGE);

		assertRejected(service(true), OTHER_VERIFIER);
	}

	@Test
	void 묶인_코드를_verifier_없이_바꾸면_검증을_꺼도_거부한다() {
		codeBoundTo(CHALLENGE);

		assertRejected(service(false), null);
	}

	@Test
	void 묶인_코드에_다른_verifier를_보내면_검증을_꺼도_거부한다() {
		codeBoundTo(CHALLENGE);

		assertRejected(service(false), OTHER_VERIFIER);
	}

	@Test
	void challenge_없이_시작한_코드에_verifier를_보내면_거부한다() {
		codeBoundTo(null);

		assertRejected(service(false), VERIFIER);
	}

	@Test
	void 검증을_켜면_challenge_없이_시작한_코드는_거부한다() {
		codeBoundTo(null);

		assertRejected(service(true), null);
	}

	@Test
	void 검증을_끈_전환_기간에는_challenge_없이_시작한_코드도_바꿀_수_있다() {
		codeBoundTo(null);

		assertThat(service(false).exchange(CODE, null).accessToken()).isEqualTo("token");
	}

	@Test
	void 설정이_없으면_검증을_켠다() {
		AuthProperties properties = new AuthProperties("https://jandi.example.com", "jandilog://auth",
				new AuthProperties.Jwt("unit-test-secret-key-0123456789-abcdefghijklmnopqrstuvwxyz", "jandilog", 60));

		assertThat(properties.requireCodeVerifier()).isTrue();
	}

}
