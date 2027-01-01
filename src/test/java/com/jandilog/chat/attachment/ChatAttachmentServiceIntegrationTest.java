package com.jandilog.chat.attachment;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import com.jandilog.chat.attachment.domain.ChatAttachment;
import com.jandilog.chat.attachment.domain.ChatAttachmentKind;
import com.jandilog.chat.attachment.domain.ChatAttachmentStatus;
import com.jandilog.chat.attachment.domain.ChatFileName;
import com.jandilog.chat.attachment.dto.ChatAttachmentUploadView;
import com.jandilog.chat.attachment.dto.ChatAttachmentView;
import com.jandilog.chat.attachment.support.ChatAttachmentIntegrationTest;
import com.jandilog.chat.attachment.support.ChatFiles;
import com.jandilog.chat.attachment.support.ChatImages;
import com.jandilog.chat.attachment.support.InMemoryChatObjectStorage;
import com.jandilog.chat.domain.ChatMessage;
import com.jandilog.chat.dto.ChatMessageView;
import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;

// 채팅 사진·파일 첨부: 발급 검사·상한, 붙이기 확인(남의 것·다른 채널·재사용·크기·형식·매직 바이트), 빈 본문, 스레드·수정,
// 보기 주소, 메시지·채널·팀 삭제와 정리 (기능명세서 12장 '첨부', 2026-12-12 사용자 결정). 저장소는 메모리 구현
class ChatAttachmentServiceIntegrationTest extends ChatAttachmentIntegrationTest {

	private static final long MAX = 10L * 1024 * 1024;

	// ----- 업로드 주소 발급 -----

	@Test
	void 업로드_주소는_네_가지_이미지_형식과_1바이트에서_10MB까지만_발급한다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);

		for (String type : new String[] { "image/png", "image/jpeg", "image/gif", "image/webp" }) {
			assertThat(attachmentService.createUpload(leader, general, type, 1).attachmentId()).isNotBlank();
		}
		assertThat(attachmentService.createUpload(leader, general, "image/png", MAX).attachmentId()).isNotBlank();
		for (String type : new String[] { "image/jpg", "IMAGE/PNG", "image/svg+xml", "text/html", "image/png; a=b",
				" image/png", "", null }) {
			assertApiError(() -> attachmentService.createUpload(leader, general, type, 10), ErrorCode.INVALID_INPUT);
		}
		for (long size : new long[] { 0, -1, MAX + 1 }) {
			assertApiError(() -> attachmentService.createUpload(leader, general, "image/png", size),
					ErrorCode.INVALID_INPUT);
		}
	}

	@Test
	void 발급하면_PENDING_기록을_남기고_키에는_팀_채널_uuid만_쓴다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);

		ChatAttachmentUploadView upload = attachmentService.createUpload(leader, general, "image/webp", 2048);

		ChatAttachment saved = record(upload.attachmentId());
		assertThat(saved.getStatus()).isEqualTo(ChatAttachmentStatus.PENDING);
		assertThat(saved.getUploaderId()).isEqualTo(leader);
		assertThat(saved.getTeamId()).isEqualTo(team.id());
		assertThat(saved.getChannelId()).isEqualTo(general);
		assertThat(saved.getContentType()).isEqualTo("image/webp");
		assertThat(saved.getSize()).isEqualTo(2048);
		assertThat(saved.getCreatedAt()).isNotNull();
		assertThat(saved.getMessageId()).isNull();
		assertThat(saved.getKey()).matches("chat/" + team.id() + "/" + general + "/[0-9a-f-]{36}");
		assertThat(upload.uploadUrl()).isEqualTo(InMemoryChatObjectStorage.BASE_URL + saved.getKey() + "?op=put");
		assertThat(upload.requiredHeaders()).extracting(ChatAttachmentUploadView.Header::name)
				.contains("content-type", "content-length");
		assertThat(upload.expiresAt()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}.*");
	}

	@Test
	void 지금_그_팀의_팀원만_발급받는다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		long outsider = member();
		long admin = adminMember();
		long kicked = joinedMember(team);
		leaveService.kick(leader, team.id(), kicked);

		for (long viewer : new long[] { outsider, admin, kicked }) {
			assertApiError(() -> attachmentService.createUpload(viewer, general, "image/png", 10),
					ErrorCode.FORBIDDEN);
		}
		assertApiError(() -> attachmentService.createUpload(leader, 987_654_321L, "image/png", 10),
				ErrorCode.NOT_FOUND);
	}

	@Test
	void 붙이지_않은_업로드는_회원당_20개까지다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long teammate = joinedMember(team);
		long general = defaultChannel(leader, team);
		List<String> ids = new ArrayList<>();
		for (int i = 0; i < 19; i++) {
			ids.add(attachmentService.createUpload(leader, general, "image/png", 10).attachmentId());
		}
		ids.add(uploadedPng(leader, general));

		assertApiError(() -> attachmentService.createUpload(leader, general, "image/png", 10),
				ErrorCode.CHAT_ATTACHMENT_PENDING_LIMIT_EXCEEDED);
		// 다른 회원은 따로 센다
		assertThat(attachmentService.createUpload(teammate, general, "image/png", 10).attachmentId()).isNotBlank();
		// 하나를 보내면 다시 받을 수 있다
		sendWith(leader, general, "", List.of(ids.get(19)));
		assertThat(attachmentService.createUpload(leader, general, "image/png", 10).attachmentId()).isNotBlank();
	}

	@Test
	void 저장소가_서명하지_못하면_UNAVAILABLE이고_기록을_남기지_않는다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		storage.failing(true);

		assertApiError(() -> attachmentService.createUpload(leader, general, "image/png", 10),
				ErrorCode.CHAT_ATTACHMENT_UNAVAILABLE);
		assertThat(mongo.count(Query.query(Criteria.where("uploaderId").is(leader)), ChatAttachment.class)).isZero();
		// 주소를 주지 못한 발급은 하루 총량에서 돌려준다
		assertThat(quotaUsed(leader)).isZero();
	}

	// ----- 하루 업로드 총량 (보안 검토 M-2, 2026-12-12 사용자 결정) -----

	@Test
	void 발급할_때마다_신고_크기를_그날_총량에_더하고_올리지_않은_발급도_남는다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);

		attachmentService.createUpload(leader, general, "image/png", 1000);
		attachmentService.createUpload(leader, general, "image/gif", 234);
		assertThat(quotaUsed(leader)).isEqualTo(1234);

		// 올리지 않고 버려 기록이 정리돼도 그날 총량은 그대로다
		mongo.remove(Query.query(Criteria.where("uploaderId").is(leader)), ChatAttachment.class);
		assertThat(quotaUsed(leader)).isEqualTo(1234);
		for (String key : redis.keys("chatupload:" + leader + ":*")) {
			assertThat(redis.getExpire(key)).isPositive();
		}
	}

	@Test
	void 하루_총량_200MB를_넘는_발급은_DAILY_LIMIT이고_다른_회원은_따로_센다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long teammate = joinedMember(team);
		long general = defaultChannel(leader, team);
		long daily = 200L * 1024 * 1024;
		quota.reserve(leader, daily - 10);

		// 딱 200MB까지는 된다
		assertThat(attachmentService.createUpload(leader, general, "image/png", 10).attachmentId()).isNotBlank();
		assertApiError(() -> attachmentService.createUpload(leader, general, "image/png", 1),
				ErrorCode.CHAT_ATTACHMENT_DAILY_LIMIT_EXCEEDED);
		// 거부한 양은 잡지 않고 기록도 남기지 않는다
		assertThat(quotaUsed(leader)).isEqualTo(daily);
		assertThat(mongo.count(Query.query(Criteria.where("uploaderId").is(leader)), ChatAttachment.class))
				.isEqualTo(1);
		assertThat(attachmentService.createUpload(teammate, general, "image/png", MAX).attachmentId()).isNotBlank();
	}

	@Test
	void 동시에_발급해도_하루_총량을_넘지_않는다() throws Exception {
		long memberId = member();
		ExecutorService pool = Executors.newFixedThreadPool(16);
		CountDownLatch start = new CountDownLatch(1);
		List<Future<Boolean>> results = new ArrayList<>();
		try {
			for (int i = 0; i < 40; i++) {
				results.add(pool.submit(() -> {
					start.await();
					try {
						quota.reserve(memberId, MAX);
						return true;
					} catch (ApiException e) {
						assertThat(e.getErrorCode()).isEqualTo(ErrorCode.CHAT_ATTACHMENT_DAILY_LIMIT_EXCEEDED);
						return false;
					}
				}));
			}
			start.countDown();
			int granted = 0;
			for (Future<Boolean> result : results) {
				if (result.get(10, TimeUnit.SECONDS)) {
					granted++;
				}
			}
			assertThat(granted).isEqualTo(20);
			assertThat(quotaUsed(memberId)).isEqualTo(20 * MAX);
		} finally {
			pool.shutdownNow();
		}
	}

	// ----- 붙이기 -----

	@Test
	void 첨부가_있으면_본문이_비어도_되고_첨부가_없으면_빈_본문은_거부한다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		String attachmentId = uploaded(leader, general, "image/gif", ChatImages.gif(300));

		ChatMessageView sent = sendWith(leader, general, " ​ ", List.of(attachmentId));

		assertThat(sent.content()).isEmpty();
		assertThat(sent.attachments()).hasSize(1);
		ChatAttachmentView view = sent.attachments().get(0);
		assertThat(view.id()).isEqualTo(attachmentId);
		assertThat(view.contentType()).isEqualTo("image/gif");
		assertThat(view.size()).isEqualTo(300);
		// 보기 주소에 저장 형식과 inline·고정 파일 이름을 서명한다 (보안 검토 L-1)
		assertThat(view.url()).isEqualTo(InMemoryChatObjectStorage.BASE_URL + record(attachmentId).getKey()
				+ "?op=get&type=image/gif&disposition=inline%3B+filename%3D%22image.gif%22&expires=3600");
		ChatAttachment attached = record(attachmentId);
		assertThat(attached.getStatus()).isEqualTo(ChatAttachmentStatus.ATTACHED);
		assertThat(attached.getMessageId().toHexString()).isEqualTo(sent.id());
		assertThat(attached.getAttachedAt()).isNotNull();

		assertApiError(() -> sendWith(leader, general, " ", List.of()), ErrorCode.INVALID_INPUT);
		assertApiError(() -> sendWith(leader, general, " ", null), ErrorCode.INVALID_INPUT);
		// 본문 4000자 규칙은 그대로다
		String another = uploadedPng(leader, general);
		assertApiError(() -> sendWith(leader, general, "a".repeat(4001), List.of(another)), ErrorCode.INVALID_INPUT);
	}

	@Test
	void 메시지당_첨부는_4장까지이고_붙인_순서를_지키며_중복은_거부한다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		List<String> ids = new ArrayList<>();
		ids.add(uploaded(leader, general, "image/jpeg", ChatImages.jpeg(100)));
		ids.add(uploaded(leader, general, "image/png", ChatImages.png(200)));
		ids.add(uploaded(leader, general, "image/webp", ChatImages.webp(300)));
		ids.add(uploaded(leader, general, "image/gif", ChatImages.gif(400)));
		String fifth = uploadedPng(leader, general);

		List<String> five = new ArrayList<>(ids);
		five.add(fifth);
		assertApiError(() -> sendWith(leader, general, "다섯 장", five), ErrorCode.INVALID_INPUT);
		assertApiError(() -> sendWith(leader, general, "중복", List.of(fifth, fifth)), ErrorCode.INVALID_INPUT);
		assertThat(record(fifth).getStatus()).isEqualTo(ChatAttachmentStatus.PENDING);

		ChatMessageView sent = sendWith(leader, general, "네 장", ids);
		assertThat(sent.attachments()).extracting(ChatAttachmentView::id).containsExactlyElementsOf(ids);
		assertThat(sent.attachments()).extracting(ChatAttachmentView::size).containsExactly(100L, 200L, 300L, 400L);
	}

	@Test
	void 남의_첨부나_다른_채널의_첨부나_없는_첨부는_붙일_수_없다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long teammate = joinedMember(team);
		long general = defaultChannel(leader, team);
		long other = Long.parseLong(channelService.create(leader, team.id(), "다른").id());
		String teammates = uploadedPng(teammate, general);
		String otherChannel = uploadedPng(leader, other);

		assertApiError(() -> sendWith(leader, general, "남의 것", List.of(teammates)),
				ErrorCode.CHAT_ATTACHMENT_INVALID);
		assertApiError(() -> sendWith(leader, general, "다른 채널", List.of(otherChannel)),
				ErrorCode.CHAT_ATTACHMENT_INVALID);
		assertApiError(() -> sendWith(leader, general, "없는 것", List.of(new ObjectId().toHexString())),
				ErrorCode.CHAT_ATTACHMENT_INVALID);
		assertApiError(() -> sendWith(leader, general, "형식 틀림", List.of("not-an-id")),
				ErrorCode.CHAT_ATTACHMENT_INVALID);

		assertThat(messageQueryService.messages(leader, general, null).items()).isEmpty();
		assertThat(record(teammates).getStatus()).isEqualTo(ChatAttachmentStatus.PENDING);
		assertThat(record(otherChannel).getStatus()).isEqualTo(ChatAttachmentStatus.PENDING);
		// 자기 채널에서는 붙는다
		assertThat(sendWith(leader, other, "", List.of(otherChannel)).attachments()).hasSize(1);
	}

	@Test
	void 이미_붙인_첨부는_다시_붙일_수_없다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		String attachmentId = uploadedPng(leader, general);
		ChatMessageView first = sendWith(leader, general, "처음", List.of(attachmentId));

		assertApiError(() -> sendWith(leader, general, "다시", List.of(attachmentId)),
				ErrorCode.CHAT_ATTACHMENT_INVALID);
		assertApiError(() -> messageService.send(leader, general, "답글로 다시", first.id(), List.of(attachmentId)),
				ErrorCode.CHAT_ATTACHMENT_INVALID);
		assertThat(record(attachmentId).getMessageId().toHexString()).isEqualTo(first.id());
	}

	@Test
	void 크기나_형식이나_매직_바이트가_신고와_다르거나_올리지_않았으면_메시지_전체를_거부한다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		String good = uploadedPng(leader, general);

		// 형식은 png인데 내용은 HTML·JPEG
		String html = attachmentService.createUpload(leader, general, "image/png", 500).attachmentId();
		storage.put(record(html).getKey(), ChatImages.html(500), "image/png");
		String jpegBytes = attachmentService.createUpload(leader, general, "image/png", 500).attachmentId();
		storage.put(record(jpegBytes).getKey(), ChatImages.jpeg(500), "image/png");
		// 신고 크기와 실제 크기가 다름
		String shorter = attachmentService.createUpload(leader, general, "image/png", 1024).attachmentId();
		storage.put(record(shorter).getKey(), ChatImages.png(1000), "image/png");
		// 저장된 Content-Type이 다름
		String otherType = attachmentService.createUpload(leader, general, "image/png", 500).attachmentId();
		storage.put(record(otherType).getKey(), ChatImages.png(500), "image/jpeg");
		// 올리지 않음
		String missing = attachmentService.createUpload(leader, general, "image/png", 500).attachmentId();

		for (String bad : List.of(html, jpegBytes, shorter, otherType, missing)) {
			assertApiError(() -> sendWith(leader, general, "섞음", List.of(good, bad)),
					ErrorCode.CHAT_ATTACHMENT_INVALID);
		}
		assertThat(messageQueryService.messages(leader, general, null).items()).isEmpty();
		// 통과했던 첨부는 그대로 PENDING이라 다시 쓸 수 있다
		assertThat(record(good).getStatus()).isEqualTo(ChatAttachmentStatus.PENDING);
		assertThat(sendWith(leader, general, "", List.of(good)).attachments()).hasSize(1);
	}

	@Test
	void 형식마다_자기_매직_바이트만_통과한다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);

		List<String> ok = List.of(uploaded(leader, general, "image/png", ChatImages.png(64)),
				uploaded(leader, general, "image/jpeg", ChatImages.jpeg(64)),
				uploaded(leader, general, "image/gif", ChatImages.gif(64)),
				uploaded(leader, general, "image/webp", ChatImages.webp(64)));
		assertThat(sendWith(leader, general, "", ok).attachments()).hasSize(4);

		String gifAsWebp = uploaded(leader, general, "image/webp", ChatImages.gif(64));
		assertApiError(() -> sendWith(leader, general, "", List.of(gifAsWebp)), ErrorCode.CHAT_ATTACHMENT_INVALID);
		// 앞부분보다 짧은 파일도 형식과 맞지 않으면 거부한다
		String tiny = uploaded(leader, general, "image/png", new byte[] { (byte) 0x89, 'P' });
		assertApiError(() -> sendWith(leader, general, "", List.of(tiny)), ErrorCode.CHAT_ATTACHMENT_INVALID);
	}

	@Test
	void 저장소가_응답하지_않으면_UNAVAILABLE이고_첨부는_그대로_남는다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		String attachmentId = uploadedPng(leader, general);
		storage.failing(true);

		assertApiError(() -> sendWith(leader, general, "", List.of(attachmentId)),
				ErrorCode.CHAT_ATTACHMENT_UNAVAILABLE);
		assertThat(record(attachmentId).getStatus()).isEqualTo(ChatAttachmentStatus.PENDING);
	}

	@Test
	void 스레드_답글에도_첨부를_붙이고_스레드_조회에_나온다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long teammate = joinedMember(team);
		long general = defaultChannel(leader, team);
		ChatMessageView top = send(leader, general, "질문");
		String attachmentId = uploadedPng(teammate, general);

		ChatMessageView reply = messageService.send(teammate, general, "", top.id(), List.of(attachmentId));

		assertThat(reply.parentId()).isEqualTo(top.id());
		List<ChatMessageView> thread = messageQueryService.thread(leader, top.id(), null).items();
		assertThat(thread).hasSize(1);
		assertThat(thread.get(0).attachments()).extracting(ChatAttachmentView::id).containsExactly(attachmentId);
		assertThat(messageQueryService.messages(leader, general, null).items().get(0).replyCount()).isEqualTo(1);
	}

	@Test
	void 수정은_첨부를_바꾸지_않고_첨부가_있는_메시지는_본문을_비울_수_있다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		String attachmentId = uploadedPng(leader, general);
		ChatMessageView withImage = sendWith(leader, general, "사진 설명", List.of(attachmentId));
		ChatMessageView textOnly = send(leader, general, "글만");

		ChatMessageView edited = messageService.edit(leader, withImage.id(), " ");

		assertThat(edited.content()).isEmpty();
		assertThat(edited.editedAt()).isNotNull();
		assertThat(edited.attachments()).extracting(ChatAttachmentView::id).containsExactly(attachmentId);
		assertApiError(() -> messageService.edit(leader, textOnly.id(), " "), ErrorCode.INVALID_INPUT);
	}

	// ----- 파일 -----

	@Test
	void 파일은_25MB까지_이름과_함께_받고_형식은_늘_octet_stream으로_저장한다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		long maxFile = 25L * 1024 * 1024;

		for (String type : new String[] { "application/pdf", "text/html", "image/svg+xml", "image/heic", "" }) {
			ChatAttachmentUploadView upload = attachmentService.createUpload(leader, general, type, maxFile, "가/나.pdf");
			assertThat(upload.kind()).isEqualTo(ChatAttachmentKind.FILE);
			assertThat(upload.name()).isEqualTo("가_나.pdf");
			assertThat(upload.requiredHeaders()).extracting(ChatAttachmentUploadView.Header::value)
					.contains("application/octet-stream");
			ChatAttachment saved = record(upload.attachmentId());
			assertThat(saved.getContentType()).isEqualTo("application/octet-stream");
			assertThat(saved.getName()).isEqualTo("가_나.pdf");
			assertThat(saved.getKey()).doesNotContain("pdf");
		}
		// 이미지와 파일의 하루 총량을 함께 센다
		attachmentService.createUpload(leader, general, "image/png", 100, "그림.png");
		assertThat(quotaUsed(leader)).isEqualTo(5 * maxFile + 100);

		assertApiError(() -> attachmentService.createUpload(leader, general, "application/pdf", maxFile + 1, "a.pdf"),
				ErrorCode.INVALID_INPUT);
		assertApiError(() -> attachmentService.createUpload(leader, general, "application/pdf", 0, "a.pdf"),
				ErrorCode.INVALID_INPUT);
		assertApiError(() -> attachmentService.createUpload(leader, general, "application/pdf", 10, "  "),
				ErrorCode.INVALID_INPUT);
		assertApiError(() -> attachmentService.createUpload(leader, general, "application/pdf", 10, "a".repeat(1001)),
				ErrorCode.INVALID_INPUT);
		assertApiError(() -> attachmentService.createUpload(leader, general, "image/png", MAX + 1, "큰 그림.png"),
				ErrorCode.INVALID_INPUT);
	}

	@Test
	void 실행_파일은_이름이면_발급에서_내용이면_보낼_때_거부하고_총량을_쓰지_않는다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);

		for (String name : new String[] { "setup.exe", "SETUP.EXE. ", "사진.png.scr", "a.apk" }) {
			assertApiError(() -> attachmentService.createUpload(leader, general, "", 10, name),
					ErrorCode.CHAT_ATTACHMENT_EXECUTABLE);
		}
		assertThat(quotaUsed(leader)).isZero();

		String disguised = uploadedFile(leader, general, "보고서.pdf", ChatFiles.windowsProgram(5000));
		String fine = uploadedFile(leader, general, "진짜.pdf", ChatFiles.pdf(5000));
		assertApiError(() -> sendWith(leader, general, "받아 주세요", List.of(fine, disguised)),
				ErrorCode.CHAT_ATTACHMENT_EXECUTABLE);
		assertThat(messageQueryService.messages(leader, general, null).items()).isEmpty();
		assertThat(record(fine).getStatus()).isEqualTo(ChatAttachmentStatus.PENDING);
		// 거부된 것을 빼면 보낼 수 있다
		assertThat(sendWith(leader, general, "받아 주세요", List.of(fine)).attachments()).hasSize(1);
	}

	@Test
	void 이름을_준_사진은_화면에_보이고_내려받으면_원래_이름이다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		byte[] png = ChatImages.png(1024);
		String id = attachmentService.createUpload(leader, general, "image/png", png.length, "휴가 사진.png")
				.attachmentId();
		storage.put(record(id).getKey(), png, "image/png");

		ChatAttachmentView view = sendWith(leader, general, "", List.of(id)).attachments().get(0);

		assertThat(view.name()).isEqualTo("휴가 사진.png");
		assertThat(view.url()).contains("disposition=inline%3B+filename%3D%22image.png%22");
		assertThat(view.downloadUrl()).contains("type=image/png")
				.contains(URLEncoder.encode(ChatFileName.attachmentDisposition("휴가 사진.png"), StandardCharsets.UTF_8));
	}

	@Test
	void 사진과_파일을_섞어_4개까지_보내고_파일은_원래_이름으로_내려받기만_한다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		String image = uploadedPng(leader, general);
		String file = uploadedFile(leader, general, "회의록 1차.pdf", ChatFiles.pdf(3000));

		ChatMessageView sent = sendWith(leader, general, "", List.of(image, file));

		assertThat(sent.attachments()).extracting(ChatAttachmentView::kind)
				.containsExactly(ChatAttachmentKind.IMAGE, ChatAttachmentKind.FILE);
		assertThat(sent.attachments().get(0).name()).isEqualTo("image.png");
		assertThat(URLDecoder.decode(sent.attachments().get(0).url(), StandardCharsets.UTF_8))
				.contains("disposition=inline;");
		// 사진도 내려받기 주소는 열지 않고 이름으로 내려받는다
		assertThat(sent.attachments().get(0).downloadUrl()).contains("type=image/png").contains("expires=3600")
				.contains(URLEncoder.encode(ChatFileName.attachmentDisposition("image.png"), StandardCharsets.UTF_8));
		ChatAttachmentView view = sent.attachments().get(1);
		assertThat(view.name()).isEqualTo("회의록 1차.pdf");
		assertThat(view.contentType()).isEqualTo("application/octet-stream");
		assertThat(view.size()).isEqualTo(3000);
		assertThat(view.url()).contains("type=application/octet-stream").contains("expires=3600")
				.contains(URLEncoder.encode(ChatFileName.attachmentDisposition("회의록 1차.pdf"), StandardCharsets.UTF_8));
		assertThat(view.downloadUrl()).isEqualTo(view.url());

		List<String> five = new ArrayList<>();
		for (int i = 0; i < 3; i++) {
			five.add(uploadedPng(leader, general));
			five.add(uploadedFile(leader, general, i + ".txt", ChatFiles.pdf(10)));
		}
		assertApiError(() -> sendWith(leader, general, "", five.subList(0, 5)), ErrorCode.INVALID_INPUT);
		assertThat(sendWith(leader, general, "", five.subList(0, 4)).attachments()).hasSize(4);
	}

	// ----- 보기 -----

	@Test
	void 조회는_팀원에게_첨부와_새로_서명한_보기_주소를_주고_삭제_표시_자리는_빈_목록이다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long teammate = joinedMember(team);
		long general = defaultChannel(leader, team);
		String kept = uploadedPng(leader, general);
		String removed = uploadedPng(leader, general);
		sendWith(leader, general, "남는 글", List.of(kept));
		ChatMessageView top = sendWith(leader, general, "지울 글", List.of(removed));
		reply(teammate, general, top.id(), "답글");
		messageService.delete(leader, top.id());

		List<ChatMessageView> items = messageQueryService.messages(teammate, general, null).items();

		assertThat(items).hasSize(2);
		ChatMessageView placeholder = items.get(0);
		assertThat(placeholder.deleted()).isTrue();
		assertThat(placeholder.attachments()).isEmpty();
		assertThat(items.get(1).attachments()).singleElement()
				.satisfies(a -> assertThat(a.url()).endsWith("&expires=3600"));
		// 채널을 볼 수 없는 회원은 조회 자체가 거부된다
		assertApiError(() -> messageQueryService.messages(member(), general, null), ErrorCode.FORBIDDEN);
	}

	// ----- 지우기 -----

	@Test
	void 메시지를_지우면_첨부_객체를_뒤에서_지우고_업로드_주소가_끝난_뒤_기록도_지운다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		String first = uploadedPng(leader, general);
		String second = uploaded(leader, general, "image/jpeg", ChatImages.jpeg(50));
		ChatMessageView sent = sendWith(leader, general, "", List.of(first, second));
		String firstKey = record(first).getKey();
		String secondKey = record(second).getKey();

		messageService.delete(leader, sent.id());
		awaitPurge();

		assertThat(storage.contains(firstKey)).isFalse();
		assertThat(storage.contains(secondKey)).isFalse();
		// 방금 발급한 업로드 주소가 아직 살아 있어 기록은 DELETING으로 남긴다
		assertThat(record(first).getStatus()).isEqualTo(ChatAttachmentStatus.DELETING);

		clock.fixAt(Instant.now().plus(Duration.ofMinutes(10)));
		purger.cleanup();

		assertThat(record(first)).isNull();
		assertThat(record(second)).isNull();
	}

	@Test
	void 채널을_지우면_그_채널_접두사와_첨부를_지우고_다른_채널은_남긴다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		long doomed = Long.parseLong(channelService.create(leader, team.id(), "지울 채널").id());
		String attached = uploadedPng(leader, doomed);
		sendWith(leader, doomed, "", List.of(attached));
		String pending = uploadedPng(leader, doomed);
		String elsewhere = uploadedPng(leader, general);

		channelService.delete(leader, doomed);
		awaitPurge();

		assertThat(storage.deletedPrefixes()).contains("chat/" + team.id() + "/" + doomed + "/");
		assertThat(storage.contains(record(attached).getKey())).isFalse();
		assertThat(storage.contains(record(pending).getKey())).isFalse();
		assertThat(record(attached).getStatus()).isEqualTo(ChatAttachmentStatus.DELETING);
		assertThat(record(pending).getStatus()).isEqualTo(ChatAttachmentStatus.DELETING);
		assertThat(storage.contains(record(elsewhere).getKey())).isTrue();
		assertThat(record(elsewhere).getStatus()).isEqualTo(ChatAttachmentStatus.PENDING);
	}

	@Test
	void 팀을_지우면_팀_접두사의_객체를_지우고_메시지는_남긴다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		String attached = uploadedPng(leader, general);
		ChatMessageView sent = sendWith(leader, general, "", List.of(attached));
		String key = record(attached).getKey();

		leaveService.delete(leader, team.id());
		awaitPurge();

		assertThat(storage.deletedPrefixes()).contains("chat/" + team.id() + "/");
		assertThat(storage.contains(key)).isFalse();
		assertThat(record(attached).getStatus()).isEqualTo(ChatAttachmentStatus.DELETING);
		assertThat(mongo.findById(new ObjectId(sent.id()), ChatMessage.class)).isNotNull();
	}

	@Test
	void 저장소가_실패해도_메시지_삭제는_되고_정리가_다시_지운다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		String attachmentId = uploadedPng(leader, general);
		ChatMessageView sent = sendWith(leader, general, "", List.of(attachmentId));
		String key = record(attachmentId).getKey();
		storage.failing(true);

		messageService.delete(leader, sent.id());
		awaitPurge();
		assertThat(messageQueryService.messages(leader, general, null).items()).isEmpty();
		assertThat(record(attachmentId).getStatus()).isEqualTo(ChatAttachmentStatus.DELETING);

		storage.failing(false);
		clock.fixAt(Instant.now().plus(Duration.ofMinutes(10)));
		purger.cleanup();

		assertThat(storage.contains(key)).isFalse();
		assertThat(record(attachmentId)).isNull();
	}

	@Test
	void 정리는_24시간_넘은_업로드와_메시지가_지워졌는데_남은_첨부를_지운다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		String stale = uploadedPng(leader, general);
		String fresh = uploadedPng(leader, general);
		String alive = uploadedPng(leader, general);
		sendWith(leader, general, "남는 글", List.of(alive));
		String orphan = uploadedPng(leader, general);
		ChatMessageView orphanMessage = sendWith(leader, general, "", List.of(orphan));
		Instant now = Instant.now();
		setCreatedAt(stale, now.minus(Duration.ofHours(25)));
		// 삭제 때 S3 정리 요청이 빠진 상황: 메시지만 삭제 표시
		mongo.updateFirst(Query.query(Criteria.where("_id").is(new ObjectId(orphanMessage.id()))),
				new Update().set("deletedAt", now), ChatMessage.class);
		String staleKey = record(stale).getKey();
		String orphanKey = record(orphan).getKey();

		clock.fixAt(now.plus(Duration.ofMinutes(10)));
		purger.cleanup();

		assertThat(storage.contains(staleKey)).isFalse();
		assertThat(record(stale)).isNull();
		assertThat(storage.contains(orphanKey)).isFalse();
		assertThat(record(orphan)).isNull();
		assertThat(record(fresh).getStatus()).isEqualTo(ChatAttachmentStatus.PENDING);
		assertThat(storage.contains(record(fresh).getKey())).isTrue();
		assertThat(record(alive).getStatus()).isEqualTo(ChatAttachmentStatus.ATTACHED);
		assertThat(storage.contains(record(alive).getKey())).isTrue();
		// 정리된 업로드는 붙일 수 없다
		assertApiError(() -> sendWith(leader, general, "", List.of(stale)), ErrorCode.CHAT_ATTACHMENT_INVALID);
	}

	private void setCreatedAt(String attachmentId, Instant createdAt) {
		mongo.updateFirst(Query.query(Criteria.where("_id").is(new ObjectId(attachmentId))),
				new Update().set("createdAt", createdAt), ChatAttachment.class);
	}

}
