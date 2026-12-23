package com.jandilog.member;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;

import tools.jackson.databind.JsonNode;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.member.domain.MemberRole;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.service.AuthCodeService;
import com.jandilog.team.support.TeamGql;
import com.jandilog.team.support.TeamIntegrationTest;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;

// 이용 정지·해제 권한과 CONFLICT, 사유 검증, 감사 로그, 정지 계정의 접근 제한 (기능명세서 9장 '회원 관리', 2026-12-12·12-14)
class MemberSuspensionIntegrationTest extends TeamIntegrationTest {

	private static final String SUSPEND = """
			mutation($id: ID!, $reason: String!) { suspendMember(memberId: $id, reason: $reason) {
			  id githubLogin status role suspendedAt suspendReason } }""";
	private static final String UNSUSPEND = """
			mutation($id: ID!) { unsuspendMember(memberId: $id) { id status suspendedAt suspendReason } }""";
	private static final String PROMOTE = "mutation($id: ID!) { promoteMemberToAdmin(memberId: $id) { id role } }";
	private static final String ME = "{ me { id status role suspendedAt suspendReason } }";
	private static final String LIST = "{ adminMembers { items { id } nextCursor } }";
	// RFC 7636 부록 B의 code_verifier와 code_challenge
	private static final String VERIFIER = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
	private static final String CHALLENGE = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM";

	@Autowired
	private AuthCodeService authCodeService;

	private GraphQlResponse suspend(long adminId, long targetId, String reason) {
		return gql(adminId, SUSPEND, Map.of("id", Long.toString(targetId), "reason", reason));
	}

	private GraphQlResponse unsuspend(long adminId, long targetId) {
		return gql(adminId, UNSUSPEND, Map.of("id", Long.toString(targetId)));
	}

	private List<Map<String, Object>> suspensionRows(long memberId) {
		return jdbc.queryForList("select * from member_suspension where member_id = ? order by id", memberId);
	}

	private List<Map<String, Object>> actionLogs(long memberId) {
		return jdbc.queryForList("select * from admin_action_log where target_type = 'MEMBER' and target_id = ? order by id",
				Long.toString(memberId));
	}

	private MemberStatus statusOf(long memberId) {
		return members.find(memberId).orElseThrow().status();
	}

	// ----- 정지 -----

	@Test
	void 관리자가_일반_회원을_정지하면_상태_사유_시각이_남고_감사_로그가_쌓인다() {
		long admin = adminMember();
		long target = member();
		clock.fixAt(LocalDateTime.of(2026, 12, 14, 10, 20, 30, 999_000_000).atZone(java.time.ZoneId.of("Asia/Seoul"))
				.toInstant());

		GraphQlResponse response = suspend(admin, target, "  도배 신고 3건  ");

		assertGraphQlOk(response);
		JsonNode body = response.data().path("suspendMember");
		assertThat(body.path("id").asString()).isEqualTo(Long.toString(target));
		assertThat(body.path("status").asString()).isEqualTo("SUSPENDED");
		assertThat(body.path("role").asString()).isEqualTo("MEMBER");
		assertThat(body.path("suspendedAt").asString()).isEqualTo("2026-12-14T10:20:30");
		assertThat(body.path("suspendReason").asString()).isEqualTo("도배 신고 3건");
		assertThat(statusOf(target)).isEqualTo(MemberStatus.SUSPENDED);

		List<Map<String, Object>> rows = suspensionRows(target);
		assertThat(rows).hasSize(1);
		assertThat(((Number) rows.get(0).get("suspended_by")).longValue()).isEqualTo(admin);
		assertThat(rows.get(0).get("reason")).isEqualTo("도배 신고 3건");
		assertThat(time(rows.get(0).get("suspended_at"))).isEqualTo(LocalDateTime.of(2026, 12, 14, 10, 20, 30));
		assertThat(rows.get(0).get("released_at")).isNull();

		List<Map<String, Object>> logs = actionLogs(target);
		assertThat(logs).hasSize(1);
		assertThat(logs.get(0).get("action")).isEqualTo("SUSPEND_MEMBER");
		assertThat(((Number) logs.get(0).get("admin_id")).longValue()).isEqualTo(admin);
		assertThat(logs.get(0).get("reason")).isEqualTo("도배 신고 3건");
	}

	@ParameterizedTest
	@ValueSource(strings = {"", "   ", "​­", "ㅤ"})
	void 사유가_빈_칸뿐이면_REASON_REQUIRED이고_정지되지_않는다(String reason) {
		long admin = adminMember();
		long target = member();

		assertGraphQlError(suspend(admin, target, reason), ErrorCode.REASON_REQUIRED);

		assertThat(statusOf(target)).isEqualTo(MemberStatus.ACTIVE);
		assertThat(suspensionRows(target)).isEmpty();
		assertThat(actionLogs(target)).isEmpty();
	}

	@Test
	void 사유는_빈_칸을_뺀_500자까지이고_501자면_INVALID_INPUT이다() {
		long admin = adminMember();
		long tooLong = member();
		long fits = member();

		assertGraphQlError(suspend(admin, tooLong, "가".repeat(501)), ErrorCode.INVALID_INPUT);
		assertThat(statusOf(tooLong)).isEqualTo(MemberStatus.ACTIVE);

		GraphQlResponse ok = suspend(admin, fits, " " + "😀".repeat(500) + " ");
		assertGraphQlOk(ok);
		assertThat(suspensionRows(fits).get(0).get("reason")).isEqualTo("😀".repeat(500));
	}

	@Test
	void 관리자_자신과_다른_관리자와_이미_정지된_회원은_CONFLICT다() {
		long admin = adminMember();
		long otherAdmin = adminMember();
		long target = member();
		assertGraphQlOk(suspend(admin, target, "첫 정지"));

		assertGraphQlError(suspend(admin, admin, "자기 자신"), ErrorCode.CONFLICT);
		assertGraphQlError(suspend(admin, otherAdmin, "다른 관리자"), ErrorCode.CONFLICT);
		assertGraphQlError(suspend(otherAdmin, target, "두 번째 정지"), ErrorCode.CONFLICT);

		assertThat(statusOf(admin)).isEqualTo(MemberStatus.ACTIVE);
		assertThat(statusOf(otherAdmin)).isEqualTo(MemberStatus.ACTIVE);
		assertThat(suspensionRows(admin)).isEmpty();
		assertThat(suspensionRows(otherAdmin)).isEmpty();
		assertThat(suspensionRows(target)).hasSize(1);
		assertThat(actionLogs(target)).hasSize(1);
	}

	@Test
	void 없는_회원은_NOT_FOUND이고_숫자가_아닌_id는_INVALID_INPUT이다() {
		long admin = adminMember();

		assertGraphQlError(gql(admin, SUSPEND, Map.of("id", "999999999999", "reason", "없음")), ErrorCode.NOT_FOUND);
		assertGraphQlError(gql(admin, SUSPEND, Map.of("id", "abc", "reason", "형식")), ErrorCode.INVALID_INPUT);
		assertGraphQlError(gql(admin, UNSUSPEND, Map.of("id", "999999999999")), ErrorCode.NOT_FOUND);
		assertGraphQlError(gql(admin, UNSUSPEND, Map.of("id", "-1")), ErrorCode.INVALID_INPUT);
	}

	@Test
	void 일반_회원과_비로그인은_회원_관리를_쓸_수_없다() {
		long plain = member();
		long target = member();

		assertGraphQlError(suspend(plain, target, "권한 없음"), ErrorCode.FORBIDDEN);
		assertGraphQlError(gql(plain, LIST), ErrorCode.FORBIDDEN);
		assertGraphQlError(graphQl.post(null, SUSPEND, Map.of("id", Long.toString(target), "reason", "비로그인")),
				ErrorCode.UNAUTHENTICATED);
		assertGraphQlError(graphQl.post(null, LIST), ErrorCode.UNAUTHENTICATED);

		long admin = adminMember();
		assertGraphQlOk(suspend(admin, target, "정지"));
		assertGraphQlError(unsuspend(plain, target), ErrorCode.FORBIDDEN);
		assertThat(statusOf(target)).isEqualTo(MemberStatus.SUSPENDED);
	}

	// ----- 해제 -----

	@Test
	void 정지를_풀면_ACTIVE로_돌아오고_해제_기록이_남으며_정지가_아닌_회원은_CONFLICT다() {
		long admin = adminMember();
		long releaser = adminMember();
		long target = member();
		assertGraphQlOk(suspend(admin, target, "정지"));

		GraphQlResponse released = unsuspend(releaser, target);

		assertGraphQlOk(released);
		JsonNode body = released.data().path("unsuspendMember");
		assertThat(body.path("status").asString()).isEqualTo("ACTIVE");
		assertThat(body.path("suspendedAt").isNull()).isTrue();
		assertThat(body.path("suspendReason").isNull()).isTrue();
		assertThat(statusOf(target)).isEqualTo(MemberStatus.ACTIVE);
		Map<String, Object> row = suspensionRows(target).get(0);
		assertThat(((Number) row.get("released_by")).longValue()).isEqualTo(releaser);
		assertThat(row.get("released_at")).isNotNull();
		assertThat(actionLogs(target)).extracting(log -> log.get("action"))
				.containsExactly("SUSPEND_MEMBER", "UNSUSPEND_MEMBER");
		assertThat(actionLogs(target).get(1).get("reason")).isNull();

		assertGraphQlError(unsuspend(releaser, target), ErrorCode.CONFLICT);
		assertGraphQlError(unsuspend(admin, admin), ErrorCode.CONFLICT);
		assertThat(actionLogs(target)).hasSize(2);
	}

	@Test
	void 풀었다가_다시_정지하면_이력이_새_행으로_쌓이고_사유는_새_것이_보인다() {
		long admin = adminMember();
		long target = member();
		assertGraphQlOk(suspend(admin, target, "첫 사유"));
		assertGraphQlOk(unsuspend(admin, target));

		GraphQlResponse again = suspend(admin, target, "두 번째 사유");

		assertGraphQlOk(again);
		assertThat(again.data().path("suspendMember").path("suspendReason").asString()).isEqualTo("두 번째 사유");
		List<Map<String, Object>> rows = suspensionRows(target);
		assertThat(rows).hasSize(2);
		assertThat(rows.get(0).get("released_at")).isNotNull();
		assertThat(rows.get(1).get("released_at")).isNull();
		assertThat(gql(target, ME).data().path("me").path("suspendReason").asString()).isEqualTo("두 번째 사유");
	}

	@Test
	void 정지된_회원은_관리자로_지정할_수_없다() {
		long admin = adminMember();
		long target = member();
		assertGraphQlOk(suspend(admin, target, "정지"));

		assertGraphQlError(gql(admin, PROMOTE, Map.of("id", Long.toString(target))), ErrorCode.CONFLICT);

		assertThat(members.find(target).orElseThrow().role()).isEqualTo(MemberRole.MEMBER);
	}

	// ----- 정지 계정의 접근 -----

	@Test
	void 이미_받은_토큰도_정지되면_바로_me만_쓸_수_있고_풀면_바로_다시_쓴다() {
		long admin = adminMember();
		long target = member();
		String token = bearerFor(target);
		assertGraphQlOk(graphQl.post(token, TeamGql.MY_TEAMS));

		assertGraphQlOk(suspend(admin, target, "운영 정책 위반"));

		GraphQlResponse me = graphQl.post(token, ME);
		assertGraphQlOk(me);
		assertThat(me.data().path("me").path("status").asString()).isEqualTo("SUSPENDED");
		assertThat(me.data().path("me").path("suspendReason").asString()).isEqualTo("운영 정책 위반");
		assertThat(me.data().path("me").path("suspendedAt").isString()).isTrue();
		assertGraphQlError(graphQl.post(token, TeamGql.MY_TEAMS), ErrorCode.ACCOUNT_SUSPENDED);
		assertGraphQlError(graphQl.post(token, TeamGql.CREATE, Map.of("input", Map.of("name", "정지팀"))),
				ErrorCode.ACCOUNT_SUSPENDED);
		assertGraphQlError(graphQl.post(token, "{ searchMembers(query: \"abc\") { id } }"), ErrorCode.ACCOUNT_SUSPENDED);
		assertThat(jdbc.queryForObject("select count(*) from team where leader_id = ?", Integer.class, target)).isZero();

		GraphQlResponse rest = graphQl.get("/probe-rest", token);
		assertThat(rest.status()).isEqualTo(403);
		assertThat(rest.errorCode()).isEqualTo(ErrorCode.ACCOUNT_SUSPENDED.name());
		assertThat(rest.errorMessage()).isEqualTo("이용이 정지된 계정이에요.");

		assertGraphQlOk(unsuspend(admin, target));
		assertGraphQlOk(graphQl.post(token, TeamGql.MY_TEAMS));
		JsonNode active = graphQl.post(token, ME).data().path("me");
		assertThat(active.path("status").asString()).isEqualTo("ACTIVE");
		assertThat(active.path("suspendReason").isNull()).isTrue();
	}

	@Test
	void 정지된_회원이_관리자_전용_조회를_부르면_FORBIDDEN이_아니라_ACCOUNT_SUSPENDED다() {
		long admin = adminMember();
		long target = member();
		assertGraphQlOk(suspend(admin, target, "정지"));

		assertGraphQlError(gql(target, LIST), ErrorCode.ACCOUNT_SUSPENDED);
	}

	@Test
	void 정지된_회원도_일회용_코드를_토큰으로_바꾸고_me에_정지_사유가_보인다() {
		long admin = adminMember();
		long target = member();
		assertGraphQlOk(suspend(admin, target, "사유 확인"));
		String code = authCodeService.issue(target, CHALLENGE);

		GraphQlResponse response = graphQl.post(null,
				"mutation($c: String!, $v: String) { exchangeAuthCode(code: $c, codeVerifier: $v) { accessToken me { id status suspendReason } } }",
				Map.of("c", code, "v", VERIFIER));

		assertGraphQlOk(response);
		JsonNode payload = response.data().path("exchangeAuthCode");
		assertThat(payload.path("me").path("status").asString()).isEqualTo("SUSPENDED");
		assertThat(payload.path("me").path("suspendReason").asString()).isEqualTo("사유 확인");
		String token = payload.path("accessToken").asString();
		assertGraphQlOk(graphQl.post(token, ME));
		assertGraphQlError(graphQl.post(token, TeamGql.MY_TEAMS), ErrorCode.ACCOUNT_SUSPENDED);
	}

	@Test
	void 정지된_회원은_회원_검색과_프로필에서_빠지고_아이디_초대도_할_수_없다() {
		long admin = adminMember();
		String login = "s" + members.tag() + "-hidden";
		long target = memberWithLogin(login);
		long viewer = member();
		CreatedTeam team = newTeam(viewer);
		assertGraphQlOk(suspend(admin, target, "정지"));

		JsonNode found = gql(viewer, "query($q: String!) { searchMembers(query: $q) { id } }", Map.of("q", login))
				.data().path("searchMembers");
		assertThat(found).isEmpty();
		assertGraphQlError(gql(viewer, "query($id: ID!) { profile(memberId: $id) { id } }",
				Map.of("id", Long.toString(target))), ErrorCode.NOT_FOUND);
		assertGraphQlError(gql(viewer, TeamGql.INVITE, Map.of("id", Long.toString(team.id()), "login", login)),
				ErrorCode.INVITEE_NOT_FOUND);
	}

	@Test
	void 회원_응답의_시각은_KST_초_단위다() {
		long admin = adminMember();
		long target = member();
		LocalDateTime at = LocalDateTime.of(2026, 12, 14, 23, 59, 59);
		clock.fixAt(at.atZone(java.time.ZoneId.of("Asia/Seoul")).toInstant());

		JsonNode body = suspend(admin, target, "정지").data().path("suspendMember");

		assertThat(body.path("suspendedAt").asString()).isEqualTo(DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(at));
		assertThat(gql(target, ME).data().path("me").path("suspendedAt").asString()).isEqualTo("2026-12-14T23:59:59");
	}

}
