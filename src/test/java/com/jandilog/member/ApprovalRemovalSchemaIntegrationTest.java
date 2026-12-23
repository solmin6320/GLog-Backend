package com.jandilog.member;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.graphql.execution.GraphQlSource;

import com.jandilog.member.domain.MemberRole;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.testsupport.auth.AuthIntegrationTest;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;

import graphql.schema.GraphQLEnumType;
import graphql.schema.GraphQLEnumValueDefinition;
import graphql.schema.GraphQLObjectType;
import graphql.schema.GraphQLSchema;

// 가입 승인제 폐지 3단계(2026-12-12): 승인 API와 승인 대기·거절 상태가 스키마와 DB에서 사라졌다
class ApprovalRemovalSchemaIntegrationTest extends AuthIntegrationTest {

	@Autowired
	private GraphQlSource graphQlSource;

	private String adminToken;
	private long target;

	@BeforeEach
	void setUp() {
		adminToken = bearerFor(members.admin());
		target = members.active();
	}

	private void assertSchemaError(GraphQlResponse response) {
		assertThat(response.hasErrors()).as(response.rawBody()).isTrue();
		assertThat(response.errorClassification()).as(response.rawBody()).isEqualTo("ValidationError");
		assertThat(response.dataIsNull()).isTrue();
	}

	@ParameterizedTest
	@ValueSource(strings = {"approveMember", "rejectMember", "revertMemberToPending"})
	void 지운_승인_Mutation을_관리자가_불러도_스키마_오류다(String mutation) {
		GraphQlResponse response = graphQl.post(adminToken,
				"mutation($id: ID!) { " + mutation + "(memberId: $id) { id status } }",
				Map.of("id", Long.toString(target)));

		assertSchemaError(response);
		assertThat(members.find(target).orElseThrow().status()).isEqualTo(MemberStatus.ACTIVE);
	}

	@Test
	void 지운_가입_승인_목록_Query는_스키마_오류다() {
		assertSchemaError(graphQl.post(adminToken, "{ adminMembers { totalCount } }"));
		assertSchemaError(graphQl.post(adminToken, "{ adminMembers(status: PENDING) { totalCount } }"));
	}

	@Test
	void 지운_대시보드_승인_대기_수를_부르면_스키마_오류다() {
		assertSchemaError(graphQl.post(adminToken, "{ adminDashboardSummary { pendingMembers } }"));
	}

	@Test
	void 스키마에_승인_필드와_타입이_없고_회원_상태는_ACTIVE와_SUSPENDED다() {
		GraphQLSchema schema = graphQlSource.schema();

		// adminMembers는 회원 관리 명단으로 다시 생겼다(V10). 승인 목록의 totalCount는 없다
		assertThat(schema.getQueryType().getFieldDefinition("adminMembers").getArguments())
				.extracting(argument -> argument.getName()).containsExactly("query", "status", "after");
		assertThat(((GraphQLObjectType) schema.getType("AdminMemberPage")).getFieldDefinition("totalCount")).isNull();
		for (String name : new String[] {"approveMember", "rejectMember", "revertMemberToPending"}) {
			assertThat(schema.getMutationType().getFieldDefinition(name)).as(name).isNull();
		}
		assertThat(schema.getMutationType().getFieldDefinition("promoteMemberToAdmin")).isNotNull();
		assertThat(schema.getType("MemberApprovalFilter")).isNull();
		assertThat(schema.getType("AdminMember")).isNotNull();
		GraphQLObjectType summary = (GraphQLObjectType) schema.getType("AdminDashboardSummary");
		assertThat(summary.getFieldDefinition("pendingMembers")).isNull();
		assertThat(summary.getFieldDefinition("pendingExemptions")).isNotNull();
		GraphQLEnumType status = (GraphQLEnumType) schema.getType("MemberStatus");
		assertThat(status.getValues()).extracting(GraphQLEnumValueDefinition::getName).containsExactly("ACTIVE", "SUSPENDED");
	}

	@Test
	void 관리자_지정은_그대로_쓸_수_있다() {
		GraphQlResponse response = graphQl.post(adminToken,
				"mutation($id: ID!) { promoteMemberToAdmin(memberId: $id) { id status role } }",
				Map.of("id", Long.toString(target)));

		assertThat(response.hasErrors()).as(response.rawBody()).isFalse();
		assertThat(response.data().path("promoteMemberToAdmin").path("status").asString()).isEqualTo("ACTIVE");
		assertThat(members.find(target).orElseThrow().role()).isEqualTo(MemberRole.ADMIN);
	}

	@ParameterizedTest
	@ValueSource(strings = {"PENDING", "REJECTED"})
	void DB에_승인_대기나_거절_상태를_넣으면_CHECK에_막힌다(String status) {
		long githubId = members.nextGithubId();

		Throwable thrown = catchThrowable(() -> jdbc.update(
				"insert into member (github_id, github_login, nickname, status, role, created_at) "
						+ "values (?, 'blocked', 'blocked', ?, 'MEMBER', now())",
				githubId, status));

		assertThat(thrown).isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("ck_member_status");
		assertThat(members.countByGithubId(githubId)).isZero();
	}

	@Test
	void 기존_회원을_승인_대기로_바꿔도_CHECK에_막힌다() {
		Throwable thrown = catchThrowable(() -> jdbc.update("update member set status = 'PENDING' where id = ?", target));

		assertThat(thrown).isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("ck_member_status");
		assertThat(members.find(target).orElseThrow().status()).isEqualTo(MemberStatus.ACTIVE);
	}

	@Test
	void 상태를_빼고_넣으면_ACTIVE가_된다() {
		long githubId = members.nextGithubId();

		jdbc.update("insert into member (github_id, github_login, nickname, role, created_at) "
				+ "values (?, 'default-status', 'default-status', 'MEMBER', now())", githubId);

		assertThat(members.findByGithubId(githubId).orElseThrow().status()).isEqualTo(MemberStatus.ACTIVE);
	}

}
