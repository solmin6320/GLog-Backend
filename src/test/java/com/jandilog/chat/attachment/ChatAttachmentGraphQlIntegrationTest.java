package com.jandilog.chat.attachment;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import com.jandilog.chat.attachment.support.ChatAttachmentIntegrationTest;
import com.jandilog.chat.attachment.support.ChatImages;
import com.jandilog.chat.attachment.support.InMemoryChatObjectStorage;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;

// 채팅 첨부 GraphQL: 권한(비로그인·비팀원·채널을 볼 수 없는 회원), 응답 형식, 보내기와 조회에 attachments (기능명세서 12장 '첨부')
class ChatAttachmentGraphQlIntegrationTest extends ChatAttachmentIntegrationTest {

	private static final String CREATE_UPLOAD = """
			mutation($channelId: ID!, $contentType: String!, $size: Int!) {
			  createChatAttachmentUpload(channelId: $channelId, contentType: $contentType, size: $size) {
			    attachmentId uploadUrl requiredHeaders { name value } expiresAt
			  }
			}""";

	private static final String SEND = """
			mutation($channelId: ID!, $content: String!, $parentId: ID, $attachmentIds: [ID!]) {
			  sendChatMessage(channelId: $channelId, content: $content, parentId: $parentId, attachmentIds: $attachmentIds) {
			    id content attachments { id contentType size url downloadUrl }
			  }
			}""";

	private static final String MESSAGES = """
			query($channelId: ID!) {
			  chatMessages(channelId: $channelId) { items { id content deleted attachments { id contentType size url } } nextCursor }
			}""";

	private static final String THREAD = """
			query($messageId: ID!) {
			  chatThread(messageId: $messageId) { items { id attachments { id url } } }
			}""";

	@Test
	void 업로드_주소_응답에는_id_주소_서명_헤더_만료_시각이_있다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);

		GraphQlResponse response = gql(leader, CREATE_UPLOAD,
				Map.of("channelId", Long.toString(general), "contentType", "image/jpeg", "size", 5000));

		assertGraphQlOk(response);
		JsonNode upload = response.data().path("createChatAttachmentUpload");
		String attachmentId = upload.path("attachmentId").asString();
		String key = record(attachmentId).getKey();
		assertThat(upload.path("uploadUrl").asString()).isEqualTo(InMemoryChatObjectStorage.BASE_URL + key + "?op=put");
		assertThat(upload.path("requiredHeaders").findValuesAsString("name")).contains("content-type", "content-length");
		assertThat(upload.path("requiredHeaders").findValuesAsString("value")).contains("image/jpeg", "5000");
		assertThat(upload.path("expiresAt").asString()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}.*");
	}

	@Test
	void 파일_이름을_주면_고친_이름과_종류를_돌려주고_실행_파일은_거부한다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		String general = Long.toString(defaultChannel(leader, team));
		String mutation = """
				mutation($c: ID!, $n: String) {
				  createChatAttachmentUpload(channelId: $c, contentType: "", size: 26214400, fileName: $n) {
				    attachmentId kind name
				  }
				}""";

		GraphQlResponse response = gql(leader, mutation, Map.of("c", general, "n", "주간 보고?.xlsx"));

		assertGraphQlOk(response);
		JsonNode upload = response.data().path("createChatAttachmentUpload");
		assertThat(upload.path("kind").asString()).isEqualTo("FILE");
		assertThat(upload.path("name").asString()).isEqualTo("주간 보고_.xlsx");
		GraphQlResponse rejected = gql(leader, mutation, Map.of("c", general, "n", "setup.exe"));
		assertGraphQlError(rejected, ErrorCode.CHAT_ATTACHMENT_EXECUTABLE);
		assertThat(rejected.body().path("errors").path(0).path("message").asString())
				.isEqualTo("실행 파일은 올릴 수 없어요.");
		assertGraphQlError(gql(leader, mutation, Map.of("c", general)), ErrorCode.INVALID_INPUT);
	}

	@Test
	void 비로그인_비팀원_팀원이_아닌_관리자_채널을_볼_수_없게_된_추방_회원은_발급받을_수_없다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		long kicked = joinedMember(team);
		leaveService.kick(leader, team.id(), kicked);
		Map<String, Object> variables = Map.of("channelId", Long.toString(general), "contentType", "image/png",
				"size", 10);

		assertGraphQlError(graphQl.post(null, CREATE_UPLOAD, variables), ErrorCode.UNAUTHENTICATED);
		assertGraphQlError(gql(member(), CREATE_UPLOAD, variables), ErrorCode.FORBIDDEN);
		assertGraphQlError(gql(adminMember(), CREATE_UPLOAD, variables), ErrorCode.FORBIDDEN);
		assertGraphQlError(gql(kicked, CREATE_UPLOAD, variables), ErrorCode.FORBIDDEN);
		// 첨부 보기 주소가 실린 메시지 조회도 같은 사람에게 거부된다
		assertGraphQlError(gql(kicked, MESSAGES, Map.of("channelId", Long.toString(general))), ErrorCode.FORBIDDEN);
		assertGraphQlError(graphQl.post(null, MESSAGES, Map.of("channelId", Long.toString(general))),
				ErrorCode.UNAUTHENTICATED);
	}

	@Test
	void 형식이나_크기가_틀리면_INVALID_INPUT이다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		String general = Long.toString(defaultChannel(leader, team));

		assertGraphQlError(gql(leader, CREATE_UPLOAD, Map.of("channelId", general, "contentType", "image/svg+xml",
				"size", 10)), ErrorCode.INVALID_INPUT);
		assertGraphQlError(gql(leader, CREATE_UPLOAD, Map.of("channelId", general, "contentType", "image/png",
				"size", 10_485_761)), ErrorCode.INVALID_INPUT);
		assertGraphQlError(gql(leader, CREATE_UPLOAD, Map.of("channelId", general, "contentType", "image/png",
				"size", 0)), ErrorCode.INVALID_INPUT);
	}

	@Test
	void 하루_총량을_넘으면_DAILY_LIMIT과_다음_자정까지_retryAfterSeconds를_준다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		quota.reserve(leader, 200L * 1024 * 1024);

		GraphQlResponse response = gql(leader, CREATE_UPLOAD,
				Map.of("channelId", Long.toString(general), "contentType", "image/png", "size", 10));

		assertGraphQlError(response, ErrorCode.CHAT_ATTACHMENT_DAILY_LIMIT_EXCEEDED);
		JsonNode error = response.body().path("errors").path(0);
		assertThat(error.path("message").asString()).isEqualTo("오늘 올릴 수 있는 양을 넘었어요. 내일 다시 올려 주세요.");
		assertThat(error.path("extensions").path("retryAfterSeconds").asLong()).isBetween(1L, 86_400L);
	}

	@Test
	void 첨부를_붙여_보내고_채널과_스레드_조회에_attachments가_나온다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long teammate = joinedMember(team);
		long general = defaultChannel(leader, team);
		String attachmentId = uploaded(leader, general, "image/webp", ChatImages.webp(777));

		GraphQlResponse sent = gql(leader, SEND,
				Map.of("channelId", Long.toString(general), "content", "", "attachmentIds", List.of(attachmentId)));

		assertGraphQlOk(sent);
		JsonNode message = sent.data().path("sendChatMessage");
		assertThat(message.path("content").asString()).isEmpty();
		JsonNode attachment = message.path("attachments").path(0);
		assertThat(attachment.path("id").asString()).isEqualTo(attachmentId);
		assertThat(attachment.path("contentType").asString()).isEqualTo("image/webp");
		assertThat(attachment.path("size").asInt()).isEqualTo(777);
		assertThat(attachment.path("url").asString()).contains("type=image/webp")
				.contains("disposition=inline%3B+filename%3D%22image.webp%22").endsWith("&expires=3600");
		assertThat(attachment.path("downloadUrl").asString()).contains("type=image/webp")
				.contains("disposition=attachment%3B+filename%3D%22image.webp%22").endsWith("&expires=3600");

		JsonNode items = gql(teammate, MESSAGES, Map.of("channelId", Long.toString(general))).data()
				.path("chatMessages").path("items");
		assertThat(items.path(0).path("attachments").path(0).path("id").asString()).isEqualTo(attachmentId);

		String replyAttachment = uploadedPng(teammate, general);
		assertGraphQlOk(gql(teammate, SEND, Map.of("channelId", Long.toString(general), "content", "답",
				"parentId", message.path("id").asString(), "attachmentIds", List.of(replyAttachment))));
		JsonNode thread = gql(leader, THREAD, Map.of("messageId", message.path("id").asString())).data()
				.path("chatThread").path("items");
		assertThat(thread.path(0).path("attachments").path(0).path("id").asString()).isEqualTo(replyAttachment);
	}

	@Test
	void 첨부가_없는_메시지의_attachments는_빈_목록이다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);

		GraphQlResponse sent = gql(leader, SEND, Map.of("channelId", Long.toString(general), "content", "글만"));

		assertGraphQlOk(sent);
		assertThat(sent.data().path("sendChatMessage").path("attachments").isArray()).isTrue();
		assertThat(sent.data().path("sendChatMessage").path("attachments")).isEmpty();
	}

	@Test
	void 다섯_장이나_남의_첨부는_GraphQL에서도_거부한다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long teammate = joinedMember(team);
		long general = defaultChannel(leader, team);
		List<String> five = List.of(uploadedPng(leader, general), uploadedPng(leader, general),
				uploadedPng(leader, general), uploadedPng(leader, general), uploadedPng(leader, general));
		String teammates = uploadedPng(teammate, general);

		assertGraphQlError(gql(leader, SEND, Map.of("channelId", Long.toString(general), "content", "",
				"attachmentIds", five)), ErrorCode.INVALID_INPUT);
		assertGraphQlError(gql(leader, SEND, Map.of("channelId", Long.toString(general), "content", "",
				"attachmentIds", List.of(teammates))), ErrorCode.CHAT_ATTACHMENT_INVALID);
		// 첨부도 본문도 없으면 거부한다
		assertGraphQlError(gql(leader, SEND, Map.of("channelId", Long.toString(general), "content", "")),
				ErrorCode.INVALID_INPUT);
	}

}
