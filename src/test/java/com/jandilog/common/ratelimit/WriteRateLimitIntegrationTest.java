package com.jandilog.common.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.test.context.TestPropertySource;

import com.fasterxml.jackson.databind.JsonNode;
import com.jandilog.chat.domain.ChatMessage;
import com.jandilog.chat.support.ChatIntegrationTest;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.post.domain.Comment;
import com.jandilog.post.service.CommentService;
import com.jandilog.team.support.TeamGql;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;

// 회원별 1분 쓰기 상한을 운영 기본값으로 둔다 (2026-12-12 사용자 결정).
// N번째까지 통과, N+1번째는 RATE_LIMITED + retryAfterSeconds이고 저장되지 않는다.
// 수정·삭제는 종류마다 1분 30번 (2026-12-13 사용자 결정, P-03)
@TestPropertySource(properties = {
		"jandilog.write-limit.chat-message=30",
		"jandilog.write-limit.post-create=5",
		"jandilog.write-limit.comment-create=20",
		"jandilog.write-limit.team-create=3",
		"jandilog.write-limit.chat-attachment-upload=20",
		"jandilog.write-limit.chat-message-edit=30",
		"jandilog.write-limit.chat-message-delete=30",
		"jandilog.write-limit.post-update=30",
		"jandilog.write-limit.post-delete=30",
		"jandilog.write-limit.comment-update=30",
		"jandilog.write-limit.comment-delete=30" })
class WriteRateLimitIntegrationTest extends ChatIntegrationTest {

	private static final String SEND = """
			mutation($channelId: ID!, $content: String!, $parentId: ID) {
			  sendChatMessage(channelId: $channelId, content: $content, parentId: $parentId) { id }
			}""";
	private static final String CREATE_POST = "mutation($input: CreatePostInput!) { createPost(input: $input) { id } }";
	private static final String CREATE_COMMENT = """
			mutation($postId: ID!, $content: String!) { createComment(postId: $postId, content: $content) { id } }""";
	private static final String UNREAD = "{ unreadNotificationCount }";
	private static final String EDIT = """
			mutation($messageId: ID!, $content: String!) { editChatMessage(messageId: $messageId, content: $content) { id } }""";
	private static final String DELETE_MESSAGE = "mutation($messageId: ID!) { deleteChatMessage(messageId: $messageId) }";
	private static final String UPDATE_POST = "mutation($id: ID!, $input: UpdatePostInput!) { updatePost(id: $id, input: $input) { id } }";
	private static final String DELETE_POST = "mutation($id: ID!) { deletePost(id: $id) }";
	private static final String UPDATE_COMMENT = """
			mutation($id: ID!, $content: String!) { updateComment(id: $id, content: $content) { id } }""";
	private static final String DELETE_COMMENT = "mutation($id: ID!) { deleteComment(id: $id) }";

	@Autowired
	private CommentService commentService;

	private final List<Long> commenters = new ArrayList<>();

	private long leader;
	private CreatedTeam team;
	private long channelId;

	@BeforeEach
	void setUpTeam() {
		leader = member();
		team = chatTeam(leader);
		channelId = defaultChannel(leader, team);
	}

	@AfterEach
	void cleanComments() {
		if (!commenters.isEmpty()) {
			mongo.remove(Query.query(Criteria.where("authorId").in(commenters)), Comment.class);
			commenters.clear();
		}
	}

	private GraphQlResponse sendGql(long sender, String content, String parentId) {
		Map<String, Object> variables = new HashMap<>();
		variables.put("channelId", Long.toString(channelId));
		variables.put("content", content);
		variables.put("parentId", parentId);
		return gql(sender, SEND, variables);
	}

	private GraphQlResponse createPost(long author, int n) {
		return gql(author, CREATE_POST, Map.of("input", Map.of("type", "DEVLOG", "title", "글 " + n, "sections",
				Map.of("did", "한 일", "learned", "배운 점"))));
	}

	private void assertRateLimited(GraphQlResponse response) {
		assertGraphQlError(response, ErrorCode.RATE_LIMITED);
		assertThat(response.dataIsNull()).isTrue();
		JsonNode retryAfter = response.body().path("errors").path(0).path("extensions").path("retryAfterSeconds");
		assertThat(retryAfter.isNumber()).as(response.rawBody()).isTrue();
		assertThat(retryAfter.asLong()).isBetween(1L, 60L);
	}

	private long messagesInChannel() {
		return mongo.count(Query.query(Criteria.where("channelId").is(channelId)), ChatMessage.class);
	}

	@Test
	void 채팅은_답글을_포함해_30번째까지_보내고_31번째는_막는다() {
		String root = sendGql(leader, "첫 메시지", null).data().path("sendChatMessage").path("id").asText();
		for (int i = 2; i <= 20; i++) {
			assertGraphQlOk(sendGql(leader, "메시지 " + i, null));
		}
		for (int i = 21; i <= 30; i++) {
			assertGraphQlOk(sendGql(leader, "답글 " + i, root));
		}

		assertRateLimited(sendGql(leader, "31번째 답글", root));
		assertRateLimited(sendGql(leader, "31번째 메시지", null));
		assertThat(messagesInChannel()).isEqualTo(30);
	}

	@Test
	void 글은_5번째까지_쓰고_6번째는_막는다() {
		for (int i = 1; i <= 5; i++) {
			assertGraphQlOk(createPost(leader, i));
		}

		assertRateLimited(createPost(leader, 6));
		assertThat(count("select count(*) from post_index where author_id = ?", leader)).isEqualTo(5);
	}

	@Test
	void 댓글은_20번째까지_달고_21번째는_막는다() {
		String postId = newPost(leader, null);
		long commenter = member();
		commenters.add(commenter);
		for (int i = 1; i <= 20; i++) {
			assertGraphQlOk(gql(commenter, CREATE_COMMENT, Map.of("postId", postId, "content", "댓글 " + i)));
		}

		assertRateLimited(gql(commenter, CREATE_COMMENT, Map.of("postId", postId, "content", "21번째")));
		assertThat(mongo.count(Query.query(Criteria.where("postId").is(new ObjectId(postId))), Comment.class))
				.isEqualTo(20);
	}

	@Test
	void 팀은_3번째까지_만들고_4번째는_막는다() {
		long founder = member();
		for (int i = 1; i <= 3; i++) {
			assertGraphQlOk(gql(founder, TeamGql.CREATE, Map.of("input", Map.of("name", "제한팀" + i))));
		}

		assertRateLimited(gql(founder, TeamGql.CREATE, Map.of("input", Map.of("name", "제한팀4"))));
		assertThat(count("select count(*) from team where leader_id = ?", founder)).isEqualTo(3);
	}

	@Test
	void 회원과_쓰기_종류마다_따로_센다() {
		for (int i = 1; i <= 5; i++) {
			assertGraphQlOk(createPost(leader, i));
		}
		assertRateLimited(createPost(leader, 6));

		// 같은 회원의 다른 쓰기와 다른 회원의 같은 쓰기는 막히지 않는다
		assertGraphQlOk(sendGql(leader, "글은 막혀도 채팅은 돼요", null));
		long other = member();
		assertGraphQlOk(createPost(other, 1));
	}

	@Test
	void 창이_끝나면_다시_쓸_수_있다() {
		long founder = member();
		for (int i = 1; i <= 3; i++) {
			assertGraphQlOk(gql(founder, TeamGql.CREATE, Map.of("input", Map.of("name", "창팀" + i))));
		}
		assertRateLimited(gql(founder, TeamGql.CREATE, Map.of("input", Map.of("name", "창팀4"))));

		// 1분 창의 키가 만료된 것과 같다
		redis.delete(WriteRateLimiter.key(founder, WriteKind.TEAM_CREATE));

		assertGraphQlOk(gql(founder, TeamGql.CREATE, Map.of("input", Map.of("name", "창팀5"))));
	}

	@Test
	void 창은_1분이고_제한_밖_요청은_세지_않는다() {
		assertGraphQlOk(sendGql(leader, "하나", null));
		Long ttl = redis.getExpire(WriteRateLimiter.key(leader, WriteKind.CHAT_MESSAGE));
		assertThat(ttl).isBetween(1L, 60L);

		// 조회와 제한 대상이 아닌 쓰기는 키를 만들지 않는다
		assertGraphQlOk(gql(leader, UNREAD));
		assertThat(redis.hasKey(WriteRateLimiter.key(leader, WriteKind.POST_CREATE))).isFalse();
	}

	@Test
	void 서비스로_직접_보낸_메시지는_세지_않고_GraphQL_보내기만_센다() {
		// 채팅 보내기는 GraphQL로만 받는다. STOMP SEND는 거부한다(ChatStompIntegrationTest 클라이언트가_보낸_SEND는_받지_않는다)
		for (int i = 0; i < 40; i++) {
			send(leader, channelId, "서비스 " + i);
		}
		assertGraphQlOk(sendGql(leader, "GraphQL 첫 번째", null));
	}

	// ----- 수정·삭제 (P-03) -----

	@Test
	void 채팅_수정은_30번째까지_하고_31번째는_막는다() {
		String messageId = send(leader, channelId, "처음").id();
		for (int i = 1; i <= 30; i++) {
			assertGraphQlOk(gql(leader, EDIT, Map.of("messageId", messageId, "content", "수정 " + i)));
		}

		assertRateLimited(gql(leader, EDIT, Map.of("messageId", messageId, "content", "수정 31")));
		assertThat(mongo.findById(new ObjectId(messageId), ChatMessage.class).getContent()).isEqualTo("수정 30");
	}

	@Test
	void 채팅_삭제는_30번째까지_하고_31번째는_막는다() {
		List<String> ids = new ArrayList<>();
		for (int i = 1; i <= 31; i++) {
			ids.add(send(leader, channelId, "지울 메시지 " + i).id());
		}
		for (int i = 0; i < 30; i++) {
			assertGraphQlOk(gql(leader, DELETE_MESSAGE, Map.of("messageId", ids.get(i))));
		}

		assertRateLimited(gql(leader, DELETE_MESSAGE, Map.of("messageId", ids.get(30))));
		assertThat(mongo.findById(new ObjectId(ids.get(30)), ChatMessage.class).getDeletedAt()).isNull();
	}

	@Test
	void 글_수정은_30번째까지_하고_31번째는_막는다() {
		String postId = newPost(leader, null);
		for (int i = 1; i <= 30; i++) {
			assertGraphQlOk(updatePost(leader, postId, "수정 " + i));
		}

		assertRateLimited(updatePost(leader, postId, "수정 31"));
		// 글 수정이 막혀도 같은 회원의 글 삭제는 따로 센다
		assertGraphQlOk(gql(leader, DELETE_POST, Map.of("id", postId)));
	}

	@Test
	void 댓글_수정은_30번째까지_하고_31번째는_막는다() {
		String postId = newPost(leader, null);
		long commenter = member();
		commenters.add(commenter);
		String commentId = commentService.create(commenter, postId, "처음").id();
		for (int i = 1; i <= 30; i++) {
			assertGraphQlOk(gql(commenter, UPDATE_COMMENT, Map.of("id", commentId, "content", "수정 " + i)));
		}

		assertRateLimited(gql(commenter, UPDATE_COMMENT, Map.of("id", commentId, "content", "수정 31")));
		assertThat(mongo.findById(new ObjectId(commentId), Comment.class).getContent()).isEqualTo("수정 30");
		// 댓글 삭제는 따로 센다
		assertGraphQlOk(gql(commenter, DELETE_COMMENT, Map.of("id", commentId)));
	}

	@Test
	void 수정과_삭제의_키는_종류마다_1분_창이다() {
		String messageId = send(leader, channelId, "처음").id();
		assertGraphQlOk(gql(leader, EDIT, Map.of("messageId", messageId, "content", "수정")));

		assertThat(redis.getExpire(WriteRateLimiter.key(leader, WriteKind.CHAT_MESSAGE_EDIT))).isBetween(1L, 60L);
		assertThat(redis.hasKey(WriteRateLimiter.key(leader, WriteKind.CHAT_MESSAGE))).isFalse();
		assertThat(redis.hasKey(WriteRateLimiter.key(leader, WriteKind.CHAT_MESSAGE_DELETE))).isFalse();
	}

	private GraphQlResponse updatePost(long author, String postId, String title) {
		return gql(author, UPDATE_POST, Map.of("id", postId, "input", Map.of("title", title, "sections",
				Map.of("did", "한 일", "learned", "배운 점"))));
	}

}
