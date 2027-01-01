package com.jandilog.chat.attachment.service;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.bson.types.ObjectId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import com.jandilog.chat.attachment.domain.ChatAttachment;
import com.jandilog.chat.attachment.domain.ChatAttachmentKind;
import com.jandilog.chat.attachment.domain.ChatAttachmentStatus;
import com.jandilog.chat.attachment.domain.ChatExecutable;
import com.jandilog.chat.attachment.domain.ChatFileName;
import com.jandilog.chat.attachment.domain.ChatImageType;
import com.jandilog.chat.attachment.dto.ChatAttachmentUploadView;
import com.jandilog.chat.attachment.dto.ChatAttachmentView;
import com.jandilog.chat.attachment.storage.ChatObjectStorage;
import com.jandilog.chat.attachment.storage.ChatObjectStorage.StoredObject;
import com.jandilog.chat.attachment.storage.ChatStorageException;
import com.jandilog.chat.attachment.storage.PresignedUpload;
import com.jandilog.chat.domain.ChatChannel;
import com.jandilog.chat.domain.ChatMessage;
import com.jandilog.chat.service.ChatAccessService;
import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.time.KstFormats;

// 채팅 사진·파일 첨부 (기능명세서 12장 '첨부'·'파일 첨부', 2026-12-12·12-29 사용자 결정). 업로드 주소 발급, 보낼 때 확인·붙이기,
// 보기 주소, 메시지·채널·팀 삭제 때 S3 정리
@Service
public class ChatAttachmentService {

	// 이미지 10MB, 파일 25MB
	public static final long MAX_SIZE = 10L * 1024 * 1024;
	public static final long MAX_FILE_SIZE = 25L * 1024 * 1024;
	// 이미지가 아닌 파일은 신고 형식과 상관없이 이 형식으로 저장하고 내려준다
	public static final String FILE_CONTENT_TYPE = "application/octet-stream";
	public static final int MAX_PER_MESSAGE = 4;
	static final int PENDING_LIMIT = 20;
	// 고치기 전 파일 이름. 이보다 길면 파일 이름으로 보지 않는다
	static final int MAX_RAW_NAME_LENGTH = 1000;
	static final Duration UPLOAD_TTL = Duration.ofMinutes(5);
	static final Duration VIEW_TTL = Duration.ofHours(1);

	private static final Logger log = LoggerFactory.getLogger(ChatAttachmentService.class);

	private final ChatAccessService access;
	private final MongoTemplate mongo;
	private final ChatObjectStorage storage;
	private final ChatAttachmentPurger purger;
	private final ChatUploadQuota quota;
	private final Clock clock;

	public ChatAttachmentService(ChatAccessService access, MongoTemplate mongo, ChatObjectStorage storage,
			ChatAttachmentPurger purger, ChatUploadQuota quota, Clock clock) {
		this.access = access;
		this.mongo = mongo;
		this.storage = storage;
		this.purger = purger;
		this.quota = quota;
		this.clock = clock;
	}

	// ----- 업로드 주소 발급 -----

	// 이름 없이 올리는 이미지
	public ChatAttachmentUploadView createUpload(long memberId, long channelId, String rawContentType, long size) {
		return createUpload(memberId, channelId, rawContentType, size, null);
	}

	// 그 채널에 메시지를 쓸 수 있는 회원만. 네 이미지 형식이 아니면 파일이고 이름이 있어야 한다.
	// 크기가 틀리거나 이름 없는 파일은 INVALID_INPUT, 실행 파일은 CHAT_ATTACHMENT_EXECUTABLE, 버킷이 없으면 CHAT_ATTACHMENT_UNAVAILABLE.
	// 붙이지 않은 업로드는 회원당 20개까지(넣은 뒤 다시 세어 동시에 넘지 않게 한다).
	// 회원당 하루 총량(기본 200MB)을 넘으면 CHAT_ATTACHMENT_DAILY_LIMIT_EXCEEDED
	public ChatAttachmentUploadView createUpload(long memberId, long channelId, String rawContentType, long size,
			String rawFileName) {
		ChatChannel channel = access.requireChannelMember(channelId, memberId);
		ChatImageType image = ChatImageType.of(rawContentType).orElse(null);
		boolean named = rawFileName != null && !rawFileName.isBlank();
		if (size < 1 || size > (image != null ? MAX_SIZE : MAX_FILE_SIZE) || image == null && !named
				|| named && rawFileName.length() > MAX_RAW_NAME_LENGTH) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		String name = named ? ChatFileName.clean(rawFileName) : null;
		if (name != null && ChatExecutable.hasExecutableExtension(name)) {
			throw new ApiException(ErrorCode.CHAT_ATTACHMENT_EXECUTABLE);
		}
		String contentType = image != null ? image.contentType() : FILE_CONTENT_TYPE;
		if (!storage.enabled()) {
			throw new ApiException(ErrorCode.CHAT_ATTACHMENT_UNAVAILABLE);
		}
		if (pendingCount(memberId) >= PENDING_LIMIT) {
			throw new ApiException(ErrorCode.CHAT_ATTACHMENT_PENDING_LIMIT_EXCEEDED);
		}
		// 하루 총량을 신고 크기로 먼저 잡는다. 주소를 주지 못하면 돌려준다
		ChatUploadQuota.Reservation reservation = quota.reserve(memberId, size);
		String key = keyOf(channel.getTeamId(), channelId, UUID.randomUUID());
		ChatAttachment saved;
		try {
			saved = mongo.insert(ChatAttachment.pending(new ObjectId(), memberId, channel.getTeamId(), channelId, key,
					contentType, name, size, clock.instant()));
		} catch (RuntimeException e) {
			quota.release(reservation);
			throw e;
		}
		if (pendingCount(memberId) > PENDING_LIMIT) {
			mongo.remove(saved);
			quota.release(reservation);
			throw new ApiException(ErrorCode.CHAT_ATTACHMENT_PENDING_LIMIT_EXCEEDED);
		}
		PresignedUpload upload;
		try {
			upload = storage.presignUpload(key, contentType, size, UPLOAD_TTL);
		} catch (ChatStorageException e) {
			mongo.remove(saved);
			quota.release(reservation);
			log.warn("채팅 첨부 업로드 주소를 만들지 못했어요. (channelId={})", channelId, e);
			throw new ApiException(ErrorCode.CHAT_ATTACHMENT_UNAVAILABLE);
		}
		List<ChatAttachmentUploadView.Header> headers = upload.headers().stream()
				.map(h -> new ChatAttachmentUploadView.Header(h.name(), h.value())).toList();
		return new ChatAttachmentUploadView(saved.getId().toHexString(), kindOf(image), nameOf(saved, image),
				upload.url(), headers, KstFormats.of(upload.expiresAt()));
	}

	// ----- 보낼 때 확인·붙이기 -----

	// 받은 순서대로 확인한다. 4개 초과·중복은 INVALID_INPUT. 내 것·이 채널·PENDING이 아니거나, S3 객체가 없거나
	// 크기·형식이 신고와 다르거나, 앞부분 바이트가 형식과 맞지 않으면 CHAT_ATTACHMENT_INVALID,
	// 앞부분이 실행 파일이면 CHAT_ATTACHMENT_EXECUTABLE
	public List<ChatAttachment> verifyForSend(long memberId, long channelId, List<String> rawIds) {
		if (rawIds == null || rawIds.isEmpty()) {
			return List.of();
		}
		if (rawIds.size() > MAX_PER_MESSAGE) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		Set<ObjectId> ids = new LinkedHashSet<>();
		for (String raw : rawIds) {
			if (!ids.add(parseId(raw))) {
				throw new ApiException(ErrorCode.INVALID_INPUT);
			}
		}
		if (!storage.enabled()) {
			throw new ApiException(ErrorCode.CHAT_ATTACHMENT_UNAVAILABLE);
		}
		Map<ObjectId, ChatAttachment> found = new HashMap<>();
		for (ChatAttachment attachment : mongo.find(Query.query(Criteria.where("_id").in(ids)), ChatAttachment.class)) {
			found.put(attachment.getId(), attachment);
		}
		List<ChatAttachment> attachments = new ArrayList<>(ids.size());
		for (ObjectId id : ids) {
			ChatAttachment attachment = found.get(id);
			if (attachment == null || attachment.getUploaderId() != memberId || attachment.getChannelId() != channelId
					|| attachment.getStatus() != ChatAttachmentStatus.PENDING) {
				throw new ApiException(ErrorCode.CHAT_ATTACHMENT_INVALID);
			}
			attachments.add(attachment);
		}
		for (ChatAttachment attachment : attachments) {
			checkObject(attachment);
		}
		return attachments;
	}

	// PENDING인 것만 ATTACHED로 바꾼다. 하나라도 못 바꾸면(동시에 붙임·정리됨) 바꾼 것을 되돌리고 CHAT_ATTACHMENT_INVALID
	public void attach(List<ChatAttachment> attachments, ObjectId messageId) {
		for (ChatAttachment attachment : attachments) {
			long modified = mongo.updateFirst(
					Query.query(Criteria.where("_id").is(attachment.getId()).and("uploaderId")
							.is(attachment.getUploaderId()).and("channelId").is(attachment.getChannelId())
							.and("status").is(ChatAttachmentStatus.PENDING)),
					new Update().set("status", ChatAttachmentStatus.ATTACHED).set("messageId", messageId)
							.set("attachedAt", clock.instant()),
					ChatAttachment.class).getModifiedCount();
			if (modified == 0) {
				release(messageId);
				throw new ApiException(ErrorCode.CHAT_ATTACHMENT_INVALID);
			}
		}
	}

	// 메시지 저장이 실패했을 때 그 메시지에 붙인 첨부를 PENDING으로 되돌린다
	public void release(ObjectId messageId) {
		mongo.updateMulti(
				Query.query(Criteria.where("messageId").is(messageId).and("status").is(ChatAttachmentStatus.ATTACHED)),
				new Update().set("status", ChatAttachmentStatus.PENDING).unset("messageId").unset("attachedAt"),
				ChatAttachment.class);
	}

	// ----- 보기 -----

	// 메시지별 첨부(붙인 순서). 삭제된 메시지·첨부 기능이 꺼졌을 때는 넣지 않는다. 보기 주소는 매번 새로 서명한다
	public Map<ObjectId, List<ChatAttachmentView>> views(Collection<ChatMessage> messages) {
		Set<ObjectId> ids = new HashSet<>();
		for (ChatMessage message : messages) {
			if (!message.isDeleted()) {
				ids.addAll(message.getAttachmentIds());
			}
		}
		if (ids.isEmpty() || !storage.enabled()) {
			return Map.of();
		}
		Map<ObjectId, ChatAttachment> byId = new HashMap<>();
		for (ChatAttachment attachment : mongo.find(
				Query.query(Criteria.where("_id").in(ids).and("status").is(ChatAttachmentStatus.ATTACHED)),
				ChatAttachment.class)) {
			byId.put(attachment.getId(), attachment);
		}
		Map<ObjectId, List<ChatAttachmentView>> views = new HashMap<>();
		for (ChatMessage message : messages) {
			if (message.isDeleted() || message.getAttachmentIds().isEmpty()) {
				continue;
			}
			List<ChatAttachmentView> list = new ArrayList<>();
			for (ObjectId id : message.getAttachmentIds()) {
				ChatAttachment attachment = byId.get(id);
				if (attachment != null && message.getId().equals(attachment.getMessageId())) {
					ChatAttachmentView view = view(attachment);
					if (view != null) {
						list.add(view);
					}
				}
			}
			views.put(message.getId(), List.copyOf(list));
		}
		return views;
	}

	// ----- 삭제 -----

	public void onMessageDeleted(ObjectId messageId) {
		purger.markAndPurgeLater(Criteria.where("messageId").is(messageId), null);
	}

	public void onChannelDeleted(long teamId, long channelId) {
		purger.markAndPurgeLater(Criteria.where("channelId").is(channelId), channelPrefix(teamId, channelId));
	}

	public void onTeamDeleted(long teamId) {
		purger.markAndPurgeLater(Criteria.where("teamId").is(teamId), teamPrefix(teamId));
	}

	// ----- 내부 -----

	private void checkObject(ChatAttachment attachment) {
		ChatImageType image = ChatImageType.of(attachment.getContentType()).orElse(null);
		long maxSize = image != null ? MAX_SIZE : MAX_FILE_SIZE;
		try {
			StoredObject stored = storage.head(attachment.getKey())
					.orElseThrow(() -> new ApiException(ErrorCode.CHAT_ATTACHMENT_INVALID));
			if (stored.size() != attachment.getSize() || stored.size() > maxSize
					|| !attachment.getContentType().equals(stored.contentType())) {
				throw new ApiException(ErrorCode.CHAT_ATTACHMENT_INVALID);
			}
			if (image != null) {
				if (!image.matches(storage.readHead(attachment.getKey(), ChatImageType.HEAD_LENGTH))) {
					throw new ApiException(ErrorCode.CHAT_ATTACHMENT_INVALID);
				}
			} else if (ChatExecutable.looksExecutable(
					storage.readHead(attachment.getKey(), ChatExecutable.HEAD_LENGTH), stored.size())) {
				throw new ApiException(ErrorCode.CHAT_ATTACHMENT_EXECUTABLE);
			}
		} catch (ChatStorageException e) {
			log.warn("채팅 첨부를 확인하지 못했어요. (attachmentId={})", attachment.getId(), e);
			throw new ApiException(ErrorCode.CHAT_ATTACHMENT_UNAVAILABLE);
		}
	}

	// 보기 주소에 저장 형식과 열기 방식을 서명해 업로더가 PUT 때 실은 메타데이터를 덮어쓴다 (보안 검토 L-1).
	// 이미지의 보기 주소는 inline·고정 파일 이름, 내려받기 주소는 원래 이름. 파일은 둘이 같다
	private ChatAttachmentView view(ChatAttachment attachment) {
		ChatImageType image = ChatImageType.of(attachment.getContentType()).orElse(null);
		if (image == null && !FILE_CONTENT_TYPE.equals(attachment.getContentType())) {
			return null;
		}
		String name = nameOf(attachment, image);
		try {
			String downloadUrl = presign(attachment, ChatFileName.attachmentDisposition(name));
			String url = image != null ? presign(attachment, image.inlineDisposition()) : downloadUrl;
			return new ChatAttachmentView(attachment.getId().toHexString(), kindOf(image), name,
					attachment.getContentType(), attachment.getSize(), url, downloadUrl);
		} catch (RuntimeException e) {
			log.warn("채팅 첨부 보기 주소를 만들지 못했어요. (attachmentId={})", attachment.getId(), e);
			return null;
		}
	}

	private String presign(ChatAttachment attachment, String disposition) {
		return storage.presignDownload(attachment.getKey(), attachment.getContentType(), disposition, VIEW_TTL);
	}

	private static ChatAttachmentKind kindOf(ChatImageType image) {
		return image != null ? ChatAttachmentKind.IMAGE : ChatAttachmentKind.FILE;
	}

	private static String nameOf(ChatAttachment attachment, ChatImageType image) {
		return attachment.getName() == null && image != null ? image.defaultName() : attachment.getName();
	}

	private long pendingCount(long memberId) {
		return mongo.count(
				Query.query(Criteria.where("uploaderId").is(memberId).and("status").is(ChatAttachmentStatus.PENDING)),
				ChatAttachment.class);
	}

	// 형식이 틀린 id는 없는 첨부와 같게 본다
	private static ObjectId parseId(String raw) {
		if (raw == null || !ObjectId.isValid(raw.strip())) {
			throw new ApiException(ErrorCode.CHAT_ATTACHMENT_INVALID);
		}
		return new ObjectId(raw.strip());
	}

	// 원래 파일 이름은 넣지 않는다
	static String keyOf(long teamId, long channelId, UUID uuid) {
		return channelPrefix(teamId, channelId) + uuid;
	}

	static String channelPrefix(long teamId, long channelId) {
		return teamPrefix(teamId) + channelId + "/";
	}

	static String teamPrefix(long teamId) {
		return "chat/" + teamId + "/";
	}

}
