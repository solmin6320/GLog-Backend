package com.jandilog.common.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.jandilog.common.exception.ErrorCode;
import com.jandilog.member.domain.MemberRole;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.testsupport.auth.AuthIntegrationTest;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;
import com.jandilog.testsupport.auth.TestTokens;

// 계정 역할별 접근 (E-03 비로그인, E-09 권한 없음)과
// RootFieldAccessGuard(허용 목록 밖의 루트 필드는 @PreAuthorize가 없어도 ACTIVE 회원만).
// 운영 스키마에는 ACTIVE 전용 필드가 아직 없어서 테스트 전용 probe 필드(AuthProbeController)를 함께 쓴다
class AccountAccessIntegrationTest extends AuthIntegrationTest {

	private enum Kind {
		ANONYMOUS, MEMBER, ADMIN
	}

	private static final String ME = "{ me { id githubLogin status role } }";
	private static final String PROBE_OPEN = "{ probeOpen }";
	private static final String PROBE_MEMBER = "{ probeMember }";
	private static final String PROBE_MEMBER_WRITE = "mutation { probeMemberWrite }";
	private static final String ADMIN_LIST = "{ adminDashboardSummary { judgedWeekStart pendingExemptions } }";
	private static final String PROMOTE = "mutation($id: ID!) { promoteMemberToAdmin(memberId: $id) { id role } }";

	private byte[] secret;
	private long memberId;
	private long adminId;

	@BeforeEach
	void setUp() {
		secret = authProperties.jwt().secret().getBytes(StandardCharsets.UTF_8);
		memberId = members.active();
		adminId = members.admin();
	}

	private String tokenOf(long id) {
		Instant now = Instant.now();
		return TestTokens.hs256(secret,
				TestTokens.claims(Long.toString(id), authProperties.jwt().issuer(), now, now.plus(Duration.ofHours(1))));
	}

	private String tokenOf(Kind kind) {
		return switch (kind) {
			case ANONYMOUS -> null;
			case MEMBER -> tokenOf(memberId);
			case ADMIN -> tokenOf(adminId);
		};
	}

	private void assertDenied(GraphQlResponse response, ErrorCode expected) {
		// 필드 단위 오류는 HTTP 200에 GraphQL errors로 내려간다
		assertThat(response.status()).isEqualTo(200);
		assertThat(response.errorCode()).isEqualTo(expected.name());
		assertThat(response.errorMessage()).isEqualTo(expected.message());
		assertThat(response.errorClassification()).isEqualTo(expected.graphQlType().name());
		assertThat(response.dataIsNull()).isTrue();
	}

	// 필드가 nullable이라 data 전체가 null이 되지 않는 경우(__type): 오류는 같고 값만 null이다
	private void assertDeniedNullable(GraphQlResponse response, ErrorCode expected) {
		assertThat(response.status()).isEqualTo(200);
		assertThat(response.errorCode()).isEqualTo(expected.name());
		assertThat(response.errorMessage()).isEqualTo(expected.message());
		assertThat(response.data().path("__type").isNull()).isTrue();
		assertThat(response.rawBody()).doesNotContain("\"name\":\"Query\"");
	}

	private void assertAllowed(GraphQlResponse response) {
		assertThat(response.status()).isEqualTo(200);
		assertThat(response.hasErrors()).as(response.rawBody()).isFalse();
	}

	// ----- me: 로그인한 계정만 볼 수 있다 -----

	@ParameterizedTest
	@MethodSource("meAccess")
	void me는_로그인한_모든_계정이_볼_수_있고_비로그인만_거부된다(Kind kind, ErrorCode deniedWith) {
		GraphQlResponse response = graphQl.post(tokenOf(kind), ME);

		if (deniedWith == null) {
			assertAllowed(response);
		} else {
			assertDenied(response, deniedWith);
		}
	}

	private static Stream<Arguments> meAccess() {
		return Stream.of(
				Arguments.of(Kind.ANONYMOUS, ErrorCode.UNAUTHENTICATED),
				Arguments.of(Kind.MEMBER, null),
				Arguments.of(Kind.ADMIN, null));
	}

	// ----- ACTIVE 회원 이상만 (hasRole MEMBER) -----

	@Test
	void ACTIVE_전용_조회와_변경은_비로그인을_막는다() {
		assertDenied(graphQl.post(null, PROBE_MEMBER), ErrorCode.UNAUTHENTICATED);
		assertDenied(graphQl.post(null, PROBE_MEMBER_WRITE), ErrorCode.UNAUTHENTICATED);
	}

	@Test
	void 활성_회원과_관리자는_ACTIVE_전용_필드를_쓸_수_있다() {
		assertAllowed(graphQl.post(tokenOf(Kind.MEMBER), PROBE_MEMBER));
		assertAllowed(graphQl.post(tokenOf(Kind.ADMIN), PROBE_MEMBER));
		assertAllowed(graphQl.post(tokenOf(Kind.MEMBER), PROBE_MEMBER_WRITE));
		assertAllowed(graphQl.post(tokenOf(Kind.ADMIN), PROBE_MEMBER_WRITE));
	}

	// ----- 관리자 전용 (hasRole ADMIN) -----

	@Test
	void 관리자_조회는_비로그인을_막는다() {
		assertDenied(graphQl.post(null, ADMIN_LIST), ErrorCode.UNAUTHENTICATED);
	}

	@Test
	void 일반_회원이_관리자_조회를_부르면_E09다() {
		assertDenied(graphQl.post(tokenOf(Kind.MEMBER), ADMIN_LIST), ErrorCode.FORBIDDEN);
	}

	@Test
	void 관리자는_관리자_조회를_부를_수_있다() {
		assertAllowed(graphQl.post(tokenOf(Kind.ADMIN), ADMIN_LIST));
	}

	@Test
	void 관리자가_아닌_계정은_관리자를_지정할_수_없고_역할도_그대로다() {
		assertAdminMutationDenied(PROMOTE, memberId);
		assertThat(members.find(memberId).orElseThrow().role()).isEqualTo(MemberRole.MEMBER);
	}

	private void assertAdminMutationDenied(String mutation, long target) {
		MemberStatus before = members.find(target).orElseThrow().status();
		Map<String, Object> variables = Map.of("id", Long.toString(target));

		assertDenied(graphQl.post(null, mutation, variables), ErrorCode.UNAUTHENTICATED);
		assertDenied(graphQl.post(tokenOf(Kind.MEMBER), mutation, variables), ErrorCode.FORBIDDEN);

		assertThat(members.find(target).orElseThrow().status()).isEqualTo(before);
		assertThat(members.countActionLogs(target)).isZero();
	}

	// ----- 기본 거부: RootFieldAccessGuard -----

	@Test
	void PreAuthorize가_없는_필드도_비로그인은_막는다() {
		assertDenied(graphQl.post(null, PROBE_OPEN), ErrorCode.UNAUTHENTICATED);
	}

	@Test
	void PreAuthorize가_없는_필드는_ACTIVE_회원과_관리자만_쓸_수_있다() {
		assertAllowed(graphQl.post(tokenOf(Kind.MEMBER), PROBE_OPEN));
		assertAllowed(graphQl.post(tokenOf(Kind.ADMIN), PROBE_OPEN));
	}

	@Test
	void 비로그인은_루트_메타_필드도_쓸_수_없다() {
		assertDenied(graphQl.post(null, "{ __typename }"), ErrorCode.UNAUTHENTICATED);
		assertDeniedNullable(graphQl.post(null, "{ __type(name: \"Query\") { name } }"), ErrorCode.UNAUTHENTICATED);
		assertDenied(graphQl.post(null, "mutation { __typename }"), ErrorCode.UNAUTHENTICATED);
	}

	@Test
	void ACTIVE_회원은_루트_메타_필드를_쓸_수_있다() {
		GraphQlResponse typename = graphQl.post(tokenOf(Kind.MEMBER), "{ __typename }");
		GraphQlResponse schema = graphQl.post(tokenOf(Kind.ADMIN), "{ __schema { queryType { name } } }");

		assertAllowed(typename);
		assertThat(typename.data().path("__typename").asString()).isEqualTo("Query");
		assertAllowed(schema);
		assertThat(schema.data().path("__schema").path("queryType").path("name").asString()).isEqualTo("Query");
	}

	@Test
	void 허용_목록은_루트_타입까지_맞춰서_Mutation의_me는_로그인만으로_열리지_않는다() {
		// 테스트 스키마의 Mutation.me는 Query.me와 이름만 같다
		assertDenied(graphQl.post(null, "mutation { me }"), ErrorCode.UNAUTHENTICATED);
		assertAllowed(graphQl.post(tokenOf(Kind.MEMBER), "mutation { me }"));
	}

	@Test
	void 별칭을_붙여도_비로그인은_막힌다() {
		GraphQlResponse response = graphQl.post(null, "{ innocent: me { id } }");

		assertDenied(response, ErrorCode.UNAUTHENTICATED);
	}

	@Test
	void 프래그먼트로_감싸도_비로그인은_막힌다() {
		GraphQlResponse response = graphQl.post(null, "query { ...F } fragment F on Query { me { id } }");

		assertDenied(response, ErrorCode.UNAUTHENTICATED);
	}

	// Mutation은 루트 필드 하나만 받으므로(2026-12-12 사용자 결정) 허용 필드와 묶은 요청은 통째로 실행하지 않는다
	@Test
	void 한_요청에_허용_필드를_같이_넣어도_막힌_필드는_실행되지_않는다() {
		GraphQlResponse response = graphQl.post(null, """
				mutation($id: ID!) {
				  promoteMemberToAdmin(memberId: $id) { id }
				  exchangeAuthCode(code: "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA") { accessToken }
				}
				""", Map.of("id", Long.toString(memberId)));

		assertThat(response.errorCode()).isEqualTo(ErrorCode.INVALID_INPUT.name());
		assertThat(response.dataIsNull()).isTrue();
		assertThat(members.find(memberId).orElseThrow().role()).isEqualTo(MemberRole.MEMBER);
	}

	@Test
	void 비로그인은_인트로스펙션으로_스키마를_볼_수_없다() {
		assertDenied(graphQl.post(null, "{ __schema { queryType { name } } }"), ErrorCode.UNAUTHENTICATED);
	}

	@Test
	void 비로그인도_일회용_코드_교환은_부를_수_있다() {
		GraphQlResponse response = graphQl.post(null,
				"mutation { exchangeAuthCode(code: \"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\") { accessToken } }");

		// 인증 오류가 아니라 코드 오류로 처리된다 (가드를 통과했다는 뜻)
		assertThat(response.errorCode()).isEqualTo("AUTH_CODE_INVALID");
	}

	// ----- 상태·역할은 토큰이 아니라 DB로 판정한다 -----

	@Test
	void 관리자_역할이_바뀌면_같은_토큰의_관리자_기능이_바로_달라진다() {
		String token = tokenOf(Kind.MEMBER);
		assertDenied(graphQl.post(token, ADMIN_LIST), ErrorCode.FORBIDDEN);

		members.setRole(memberId, MemberRole.ADMIN);
		assertAllowed(graphQl.post(token, ADMIN_LIST));

		members.setRole(memberId, MemberRole.MEMBER);
		assertDenied(graphQl.post(token, ADMIN_LIST), ErrorCode.FORBIDDEN);
	}

	@Test
	void 토큰에_status와_role을_담아도_DB_값만_따른다() {
		Instant now = Instant.now();
		Map<String, Object> claims = TestTokens.claims(Long.toString(memberId), authProperties.jwt().issuer(), now,
				now.plus(Duration.ofHours(1)));
		claims.put("status", "ACTIVE");
		claims.put("role", "ADMIN");
		claims.put("roles", List.of("ROLE_ADMIN", "ROLE_MEMBER"));
		String token = TestTokens.hs256(secret, claims);

		assertAllowed(graphQl.post(token, PROBE_MEMBER));
		assertDenied(graphQl.post(token, ADMIN_LIST), ErrorCode.FORBIDDEN);
		assertThat(graphQl.post(token, ME).data().path("me").path("role").asString()).isEqualTo("MEMBER");
	}

	// ----- 예상하지 못한 오류 (E-52) -----

	@Test
	void 예상하지_못한_예외는_내부_정보_없이_E52_문구만_내린다() {
		GraphQlResponse response = graphQl.post(tokenOf(Kind.MEMBER), "{ probeFail }");

		assertThat(response.status()).isEqualTo(200);
		assertThat(response.errorCode()).isEqualTo("INTERNAL_ERROR");
		assertThat(response.errorMessage()).isEqualTo("잠시 문제가 생겼어요. 조금 뒤에 다시 시도해 주세요.");
		assertThat(response.errorClassification()).isEqualTo("INTERNAL_ERROR");
		assertThat(response.rawBody()).doesNotContain("do-not-leak", "jdbc", "IllegalStateException", "secret-host",
				"at com.jandilog");
	}

}
