package com.jandilog.chat.attachment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import com.jandilog.chat.attachment.domain.ChatAttachment;
import com.jandilog.chat.attachment.dto.ChatAttachmentUploadView;
import com.jandilog.chat.attachment.storage.DisabledChatObjectStorage;
import com.jandilog.chat.attachment.support.ChatImages;
import com.jandilog.chat.attachment.support.InMemoryChatObjectStorage;
import com.jandilog.chat.domain.ChatChannel;
import com.jandilog.chat.service.ChatAccessService;
import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.mongodb.client.result.UpdateResult;

// 첨부 서비스 규칙을 Mongo 없이 본다: 발급 형식·크기·20개 상한·하루 총량, 붙이기 4장·중복·남의 것·다른 채널·재사용·크기·형식·매직 바이트, 꺼짐
class ChatAttachmentServiceTest {

	private static final long MEMBER = 7;
	private static final long OTHER_MEMBER = 8;
	private static final long TEAM = 3;
	private static final long CHANNEL = 11;
	private static final long OTHER_CHANNEL = 12;

	private final ChatAccessService access = mock(ChatAccessService.class);
	private final MongoTemplate mongo = mock(MongoTemplate.class);
	private final ChatAttachmentPurger purger = mock(ChatAttachmentPurger.class);
	private final ChatUploadQuota quota = mock(ChatUploadQuota.class);
	private final ChatUploadQuota.Reservation reservation = new ChatUploadQuota.Reservation("chatupload:7:20261212", 10);
	private final InMemoryChatObjectStorage storage = new InMemoryChatObjectStorage();
	private final Clock clock = Clock.fixed(Instant.parse("2026-12-12T03:00:00Z"), ZoneId.of("Asia/Seoul"));
	private ChatAttachmentService service;

	@BeforeEach
	void setUp() {
		when(access.requireChannelMember(eq(CHANNEL), any(Long.class)))
				.thenReturn(ChatChannel.create(TEAM, "일반", LocalDateTime.now(clock)));
		when(mongo.insert(any(ChatAttachment.class))).thenAnswer(invocation -> invocation.getArgument(0));
		when(quota.reserve(any(Long.class), any(Long.class))).thenReturn(reservation);
		service = new ChatAttachmentService(access, mongo, storage, purger, quota, clock);
	}

	// ----- 발급 -----

	@Test
	void 형식과_크기가_틀리면_저장하지_않고_INVALID_INPUT이다() {
		assertError(() -> service.createUpload(MEMBER, CHANNEL, "image/svg+xml", 10), ErrorCode.INVALID_INPUT);
		assertError(() -> service.createUpload(MEMBER, CHANNEL, "image/png", 0), ErrorCode.INVALID_INPUT);
		assertError(() -> service.createUpload(MEMBER, CHANNEL, "image/png", ChatAttachmentService.MAX_SIZE + 1),
				ErrorCode.INVALID_INPUT);
		verify(mongo, never()).insert(any(ChatAttachment.class));
		verify(quota, never()).reserve(any(Long.class), any(Long.class));
	}

	@Test
	void 발급하면_키는_팀_채널_uuid이고_5분짜리_서명_헤더를_준다() {
		when(mongo.count(any(Query.class), eq(ChatAttachment.class))).thenReturn(0L, 1L);

		ChatAttachmentUploadView upload = service.createUpload(MEMBER, CHANNEL, "image/png",
				ChatAttachmentService.MAX_SIZE);

		assertThat(upload.uploadUrl()).matches(InMemoryChatObjectStorage.BASE_URL.replace(".", "\\.")
				+ "chat/3/11/[0-9a-f-]{36}\\?op=put");
		assertThat(upload.requiredHeaders()).extracting(ChatAttachmentUploadView.Header::value)
				.contains("image/png", Long.toString(ChatAttachmentService.MAX_SIZE));
		assertThat(ChatAttachmentService.UPLOAD_TTL).hasMinutes(5);
		assertThat(ChatAttachmentService.keyOf(3, 11, new UUID(0, 1)))
				.isEqualTo("chat/3/11/00000000-0000-0000-0000-000000000001");
	}

	@Test
	void 붙이지_않은_업로드가_20개면_거부하고_동시에_넘으면_넣은_것을_지운다() {
		when(mongo.count(any(Query.class), eq(ChatAttachment.class))).thenReturn(20L);
		assertError(() -> service.createUpload(MEMBER, CHANNEL, "image/png", 10),
				ErrorCode.CHAT_ATTACHMENT_PENDING_LIMIT_EXCEEDED);
		verify(mongo, never()).insert(any(ChatAttachment.class));

		when(mongo.count(any(Query.class), eq(ChatAttachment.class))).thenReturn(19L, 21L);
		assertError(() -> service.createUpload(MEMBER, CHANNEL, "image/png", 10),
				ErrorCode.CHAT_ATTACHMENT_PENDING_LIMIT_EXCEEDED);
		verify(mongo).remove(any(ChatAttachment.class));
		// 20개에서 먼저 막히면 총량을 잡지 않고, 넣은 뒤 넘으면 잡은 양을 돌려준다
		verify(quota).reserve(MEMBER, 10);
		verify(quota).release(reservation);
	}

	// ----- 하루 총량 (보안 검토 M-2) -----

	@Test
	void 발급할_때_신고_크기로_하루_총량을_잡는다() {
		when(mongo.count(any(Query.class), eq(ChatAttachment.class))).thenReturn(0L, 1L);

		service.createUpload(MEMBER, CHANNEL, "image/png", 1234);

		verify(quota).reserve(MEMBER, 1234);
		verify(quota, never()).release(any());
	}

	@Test
	void 하루_총량을_넘으면_기록을_남기지_않고_그_오류를_그대로_낸다() {
		when(quota.reserve(any(Long.class), any(Long.class)))
				.thenThrow(new ApiException(ErrorCode.CHAT_ATTACHMENT_DAILY_LIMIT_EXCEEDED));

		assertError(() -> service.createUpload(MEMBER, CHANNEL, "image/png", 10),
				ErrorCode.CHAT_ATTACHMENT_DAILY_LIMIT_EXCEEDED);
		verify(mongo, never()).insert(any(ChatAttachment.class));
	}

	@Test
	void 서명이나_저장에_실패하면_잡은_총량을_돌려준다() {
		storage.failing(true);
		assertError(() -> service.createUpload(MEMBER, CHANNEL, "image/png", 10),
				ErrorCode.CHAT_ATTACHMENT_UNAVAILABLE);
		verify(quota).release(reservation);

		storage.failing(false);
		when(mongo.insert(any(ChatAttachment.class))).thenThrow(new IllegalStateException("mongo down"));
		assertThatThrownBy(() -> service.createUpload(MEMBER, CHANNEL, "image/png", 10))
				.isInstanceOf(IllegalStateException.class);
		verify(quota, org.mockito.Mockito.times(2)).release(reservation);
	}

	@Test
	void 버킷이_없으면_발급과_붙이기가_CHAT_ATTACHMENT_UNAVAILABLE이다() {
		ChatAttachmentService disabled = new ChatAttachmentService(access, mongo, new DisabledChatObjectStorage(),
				purger, quota, clock);

		assertError(() -> disabled.createUpload(MEMBER, CHANNEL, "image/png", 10),
				ErrorCode.CHAT_ATTACHMENT_UNAVAILABLE);
		assertError(() -> disabled.verifyForSend(MEMBER, CHANNEL, List.of(new ObjectId().toHexString())),
				ErrorCode.CHAT_ATTACHMENT_UNAVAILABLE);
		assertThat(disabled.verifyForSend(MEMBER, CHANNEL, List.of())).isEmpty();
		assertThat(disabled.views(List.of())).isEmpty();
	}

	// ----- 붙이기 확인 -----

	@Test
	void 첨부는_4장까지이고_같은_첨부를_두_번_넣으면_INVALID_INPUT이다() {
		List<String> five = new ArrayList<>();
		for (int i = 0; i < 5; i++) {
			five.add(new ObjectId().toHexString());
		}
		String same = new ObjectId().toHexString();

		assertError(() -> service.verifyForSend(MEMBER, CHANNEL, five), ErrorCode.INVALID_INPUT);
		assertError(() -> service.verifyForSend(MEMBER, CHANNEL, List.of(same, same)), ErrorCode.INVALID_INPUT);
		assertThat(service.verifyForSend(MEMBER, CHANNEL, null)).isEmpty();
	}

	@Test
	void 내_것이고_이_채널이고_PENDING이고_파일이_맞으면_받은_순서로_통과한다() {
		ChatAttachment png = stored(MEMBER, CHANNEL, "image/png", ChatImages.png(100));
		ChatAttachment gif = stored(MEMBER, CHANNEL, "image/gif", ChatImages.gif(50));
		found(gif, png);

		List<ChatAttachment> verified = service.verifyForSend(MEMBER, CHANNEL,
				List.of(png.getId().toHexString(), gif.getId().toHexString()));

		assertThat(verified).extracting(ChatAttachment::getId).containsExactly(png.getId(), gif.getId());
	}

	@Test
	void 남의_첨부_다른_채널의_첨부_없는_첨부_형식이_틀린_id는_CHAT_ATTACHMENT_INVALID다() {
		ChatAttachment others = stored(OTHER_MEMBER, CHANNEL, "image/png", ChatImages.png(10));
		ChatAttachment otherChannel = stored(MEMBER, OTHER_CHANNEL, "image/png", ChatImages.png(10));
		found(others, otherChannel);

		assertInvalid(others.getId().toHexString());
		assertInvalid(otherChannel.getId().toHexString());
		assertInvalid(new ObjectId().toHexString());
		assertInvalid("xyz");
		assertError(() -> service.verifyForSend(MEMBER, CHANNEL, java.util.Collections.singletonList(null)),
				ErrorCode.CHAT_ATTACHMENT_INVALID);
	}

	@Test
	void 이미_붙인_첨부는_다시_붙일_수_없다() {
		ChatAttachment attachment = stored(MEMBER, CHANNEL, "image/png", ChatImages.png(10));
		org.springframework.test.util.ReflectionTestUtils.setField(attachment, "status",
				com.jandilog.chat.attachment.domain.ChatAttachmentStatus.ATTACHED);
		found(attachment);

		assertInvalid(attachment.getId().toHexString());
	}

	@Test
	void 크기_불일치_형식_불일치_매직_바이트_불일치_파일_없음은_CHAT_ATTACHMENT_INVALID다() {
		ChatAttachment wrongSize = pending(MEMBER, CHANNEL, "image/png", 100);
		storage.put(wrongSize.getKey(), ChatImages.png(99), "image/png");
		ChatAttachment wrongType = pending(MEMBER, CHANNEL, "image/png", 100);
		storage.put(wrongType.getKey(), ChatImages.png(100), "image/webp");
		ChatAttachment wrongMagic = pending(MEMBER, CHANNEL, "image/jpeg", 100);
		storage.put(wrongMagic.getKey(), ChatImages.png(100), "image/jpeg");
		ChatAttachment missing = pending(MEMBER, CHANNEL, "image/png", 100);
		found(wrongSize, wrongType, wrongMagic, missing);

		for (ChatAttachment attachment : List.of(wrongSize, wrongType, wrongMagic, missing)) {
			assertInvalid(attachment.getId().toHexString());
		}
	}

	@Test
	void 저장소가_실패하면_CHAT_ATTACHMENT_UNAVAILABLE이다() {
		ChatAttachment attachment = stored(MEMBER, CHANNEL, "image/png", ChatImages.png(10));
		found(attachment);
		storage.failing(true);

		assertError(() -> service.verifyForSend(MEMBER, CHANNEL, List.of(attachment.getId().toHexString())),
				ErrorCode.CHAT_ATTACHMENT_UNAVAILABLE);
	}

	@Test
	void 붙이는_사이_다른_곳에서_먼저_붙였으면_되돌리고_거부한다() {
		ChatAttachment first = stored(MEMBER, CHANNEL, "image/png", ChatImages.png(10));
		ChatAttachment second = stored(MEMBER, CHANNEL, "image/png", ChatImages.png(10));
		when(mongo.updateFirst(any(Query.class), any(Update.class), eq(ChatAttachment.class)))
				.thenReturn(UpdateResult.acknowledged(1, 1L, null), UpdateResult.acknowledged(0, 0L, null));
		ObjectId messageId = new ObjectId();

		assertError(() -> service.attach(List.of(first, second), messageId), ErrorCode.CHAT_ATTACHMENT_INVALID);
		verify(mongo).updateMulti(any(Query.class), any(Update.class), eq(ChatAttachment.class));
	}

	// ----- 도우미 -----

	private ChatAttachment pending(long uploader, long channel, String contentType, long size) {
		return ChatAttachment.pending(new ObjectId(), uploader, TEAM, channel,
				ChatAttachmentService.keyOf(TEAM, channel, UUID.randomUUID()), contentType, null, size, clock.instant());
	}

	private ChatAttachment stored(long uploader, long channel, String contentType, byte[] bytes) {
		ChatAttachment attachment = pending(uploader, channel, contentType, bytes.length);
		storage.put(attachment.getKey(), bytes, contentType);
		return attachment;
	}

	private void found(ChatAttachment... attachments) {
		when(mongo.find(any(Query.class), eq(ChatAttachment.class))).thenReturn(List.of(attachments));
	}

	private void assertInvalid(String attachmentId) {
		assertError(() -> service.verifyForSend(MEMBER, CHANNEL, List.of(attachmentId)),
				ErrorCode.CHAT_ATTACHMENT_INVALID);
	}

	private static void assertError(ThrowingCallable call, ErrorCode expected) {
		assertThatThrownBy(call).isInstanceOf(ApiException.class)
				.satisfies(e -> assertThat(((ApiException) e).getErrorCode()).isEqualTo(expected));
	}

}
