package com.jandilog.post;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.jandilog.common.exception.ErrorCode;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;
import com.jandilog.testsupport.board.BoardIntegrationTest;

// 게시판 루트 필드 접근 제어: 비로그인은 기본 거부, ACTIVE 회원만 통과 (E-03)
class PostAccessIntegrationTest extends BoardIntegrationTest {

	private static final String NO_ID = "000000000000000000000000";
	private static final String NEW_POST_INPUT = "{ type: DEVLOG, title: \"권한 확인\", sections: { did: \"한 일\", learned: \"배운 점\" } }";
	private static final String UPDATE_POST_INPUT = "{ title: \"권한 확인\", sections: { did: \"한 일\", learned: \"배운 점\" } }";

	// 이름, 쿼리, ACTIVE 회원이 불렀을 때 기대하는 결과(오류 코드, 없으면 성공)
	private record Operation(String name, String query, String memberResult) {

		@Override
		public String toString() {
			return name;
		}

	}

	private static Stream<Operation> operations() {
		return Stream.of(
				new Operation("posts", "query { posts(type: DEVLOG, tag: \"zz-none-zz\") { nextCursor totalCount items { id } } }", null),
				new Operation("post", "query { post(id: \"" + NO_ID + "\") { id } }", "NOT_FOUND"),
				new Operation("popularTags", "query { popularTags { tag count } }", null),
				new Operation("createPost", "mutation { createPost(input: " + NEW_POST_INPUT + ") { id } }", null),
				new Operation("updatePost", "mutation { updatePost(id: \"" + NO_ID + "\", input: " + UPDATE_POST_INPUT + ") { id } }",
						"NOT_FOUND"),
				new Operation("deletePost", "mutation { deletePost(id: \"" + NO_ID + "\") }", "NOT_FOUND"),
				new Operation("createComment", "mutation { createComment(postId: \"" + NO_ID + "\", content: \"댓글\") { id } }",
						"NOT_FOUND"),
				new Operation("updateComment", "mutation { updateComment(id: \"" + NO_ID + "\", content: \"댓글\") { id } }",
						"NOT_FOUND"),
				new Operation("deleteComment", "mutation { deleteComment(id: \"" + NO_ID + "\") }", "NOT_FOUND"));
	}

	private static Stream<Arguments> deniedByStatus() {
		return operations().flatMap(operation -> Stream.of(
				Arguments.of(operation, "ANONYMOUS", ErrorCode.UNAUTHENTICATED)));
	}

	private long active;
	private long admin;

	@BeforeEach
	void setUp() {
		active = activeMember();
		admin = adminMember();
	}

	@ParameterizedTest(name = "{0} - {1}")
	@MethodSource("deniedByStatus")
	void 비로그인은_모든_게시판_루트_필드가_거부된다(Operation operation, String kind, ErrorCode expected) {
		GraphQlResponse response = graphQl.post(null, operation.query());

		assertThat(response.status()).isEqualTo(200);
		assertThat(response.errorCode()).as(response.rawBody()).isEqualTo(expected.name());
		assertThat(response.errorMessage()).isEqualTo(expected.message());
		assertThat(response.dataIsNull()).isTrue();
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("operations")
	void ACTIVE_회원은_모든_게시판_루트_필드의_리졸버까지_도달한다(Operation operation) {
		GraphQlResponse response = graphQl.post(bearerFor(active), operation.query());

		if (operation.memberResult() == null) {
			assertThat(response.hasErrors()).as(response.rawBody()).isFalse();
		} else {
			// 없는 글·댓글이라 NOT_FOUND가 나온다. 접근 거부 오류가 아니다
			assertThat(response.errorCode()).as(response.rawBody()).isEqualTo(operation.memberResult());
		}
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("operations")
	void 관리자도_ACTIVE_회원이라_게시판_루트_필드에_도달한다(Operation operation) {
		GraphQlResponse response = graphQl.post(bearerFor(admin), operation.query());

		assertThat(response.errorCode()).as(response.rawBody()).isNotIn("UNAUTHENTICATED", "FORBIDDEN");
	}

	@Test
	void 응답에는_내부_정보가_없다() {
		GraphQlResponse response = graphQl.post(null, "query { post(id: \"" + NO_ID + "\") { id } }");

		assertThat(response.rawBody()).doesNotContain("Exception").doesNotContain("at com.jandilog")
				.doesNotContain("mongodb").doesNotContain("jdbc");
		assertThat(response.status()).isEqualTo(200);
	}

}
