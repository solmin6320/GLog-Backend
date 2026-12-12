package com.jandilog.chat.attachment.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.bson.types.ObjectId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import org.springframework.stereotype.Component;

import com.jandilog.chat.attachment.domain.ChatAttachment;
import com.jandilog.chat.attachment.domain.ChatAttachmentStatus;
import com.jandilog.chat.attachment.storage.ChatObjectStorage;
import com.jandilog.chat.domain.ChatChannel;
import com.jandilog.chat.domain.ChatMessage;
import com.jandilog.chat.repository.ChatChannelRepository;
import com.jandilog.team.domain.Team;
import com.jandilog.team.repository.TeamRepository;

// 첨부 S3 객체 삭제. 지울 첨부를 DELETING으로 바꾸고, S3 삭제는 요청 스레드 밖(한 스레드)에서 한다.
// 실패하면 로그만 남기고 매일 정리(cleanup)가 다시 지운다
@Component
public class ChatAttachmentPurger implements DisposableBean {

	// 업로드 주소(5분)가 끝난 뒤에도 조금 더 기다려야 지운 키에 다시 올라오지 않는다
	static final Duration UPLOAD_GRACE = ChatAttachmentService.UPLOAD_TTL.plusMinutes(1);
	static final Duration PENDING_EXPIRY = Duration.ofHours(24);
	private static final int BATCH = 200;
	private static final int QUEUE_CAPACITY = 500;

	private static final Logger log = LoggerFactory.getLogger(ChatAttachmentPurger.class);

	private final MongoTemplate mongo;
	private final ChatObjectStorage storage;
	private final ChatChannelRepository channelRepository;
	private final TeamRepository teamRepository;
	private final Clock clock;
	private final ThreadPoolExecutor executor;

	public ChatAttachmentPurger(MongoTemplate mongo, ChatObjectStorage storage,
			ChatChannelRepository channelRepository, TeamRepository teamRepository, Clock clock) {
		this.mongo = mongo;
		this.storage = storage;
		this.channelRepository = channelRepository;
		this.teamRepository = teamRepository;
		this.clock = clock;
		this.executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
				new ArrayBlockingQueue<>(QUEUE_CAPACITY), new CustomizableThreadFactory("chat-s3-"));
	}

	// scope에 드는 PENDING·ATTACHED를 DELETING으로 바꾸고 S3 삭제를 뒤로 넘긴다. prefix가 있으면 그 접두사도 지운다
	public void markAndPurgeLater(Criteria scope, String prefix) {
		if (!storage.enabled()) {
			return;
		}
		try {
			markDeleting(new Criteria().andOperator(scope,
					Criteria.where("status").in(ChatAttachmentStatus.PENDING, ChatAttachmentStatus.ATTACHED)));
		} catch (RuntimeException e) {
			log.error("첨부를 삭제 대상으로 바꾸지 못했어요. 정리 작업이 다시 찾아요. (prefix={})", prefix, e);
			return;
		}
		try {
			executor.execute(() -> purgeNow(scope, prefix));
		} catch (RejectedExecutionException e) {
			log.warn("S3 삭제 대기열이 차서 이번 삭제를 건너뜁니다. 정리 작업이 다시 지워요. (prefix={})", prefix);
		}
	}

	// 접두사를 지운 뒤 scope 안의 DELETING 첨부를 키로 지운다
	void purgeNow(Criteria scope, String prefix) {
		if (prefix != null) {
			try {
				storage.deletePrefix(prefix);
			} catch (RuntimeException e) {
				log.warn("S3 접두사를 지우지 못했어요. 정리 작업이 다시 지워요. (prefix={})", prefix, e);
			}
		}
		deleteMarked(scope);
	}

	// 매일 정리: 24시간 넘게 붙이지 않은 업로드와, 메시지·채널·팀이 지워졌는데 남은 첨부를 지운다
	public void cleanup() {
		if (!storage.enabled()) {
			return;
		}
		Instant now = clock.instant();
		long expired = markDeleting(Criteria.where("status").is(ChatAttachmentStatus.PENDING).and("createdAt")
				.lt(now.minus(PENDING_EXPIRY)));
		long orphans = markOrphans();
		int deleted = deleteMarked(new Criteria());
		log.info("채팅 첨부 정리: 만료 업로드 {}개, 남은 첨부 {}개를 삭제 대상으로 바꾸고 {}개를 지웠어요.", expired, orphans, deleted);
	}

	long markDeleting(Criteria criteria) {
		return mongo.updateMulti(Query.query(criteria),
				new Update().set("status", ChatAttachmentStatus.DELETING).set("deletingAt", clock.instant()),
				ChatAttachment.class).getModifiedCount();
	}

	// 붙은 첨부 중 메시지가 없거나 지워졌거나, 채널이 없거나, 팀이 삭제된 것
	private long markOrphans() {
		long marked = 0;
		ObjectId after = null;
		while (true) {
			Criteria criteria = Criteria.where("status").is(ChatAttachmentStatus.ATTACHED);
			if (after != null) {
				criteria = criteria.and("_id").gt(after);
			}
			List<ChatAttachment> page = mongo.find(
					Query.query(criteria).with(Sort.by(Sort.Direction.ASC, "_id")).limit(BATCH), ChatAttachment.class);
			if (page.isEmpty()) {
				return marked;
			}
			after = page.get(page.size() - 1).getId();
			Set<ObjectId> messageIds = new HashSet<>();
			Set<Long> channelIds = new HashSet<>();
			for (ChatAttachment attachment : page) {
				if (attachment.getMessageId() != null) {
					messageIds.add(attachment.getMessageId());
				}
				channelIds.add(attachment.getChannelId());
			}
			Query aliveMessages = Query.query(Criteria.where("_id").in(messageIds).and("deletedAt").is(null));
			aliveMessages.fields().include("_id");
			Set<ObjectId> alive = new HashSet<>();
			for (ChatMessage message : mongo.find(aliveMessages, ChatMessage.class)) {
				alive.add(message.getId());
			}
			Set<Long> liveChannels = new HashSet<>();
			Set<Long> teamIds = new HashSet<>();
			for (ChatChannel channel : channelRepository.findAllById(channelIds)) {
				liveChannels.add(channel.getId());
				teamIds.add(channel.getTeamId());
			}
			Set<Long> liveTeams = new HashSet<>();
			for (Team team : teamRepository.findAllById(teamIds)) {
				if (!team.isDeleted()) {
					liveTeams.add(team.getId());
				}
			}
			List<ObjectId> orphans = new ArrayList<>();
			for (ChatAttachment attachment : page) {
				if (attachment.getMessageId() == null || !alive.contains(attachment.getMessageId())
						|| !liveChannels.contains(attachment.getChannelId())
						|| !liveTeams.contains(attachment.getTeamId())) {
					orphans.add(attachment.getId());
				}
			}
			if (!orphans.isEmpty()) {
				marked += markDeleting(Criteria.where("_id").in(orphans).and("status").is(ChatAttachmentStatus.ATTACHED));
			}
		}
	}

	// DELETING 첨부의 S3 객체를 지우고, 업로드 주소가 끝난 문서는 지운다. 지운 객체 수
	private int deleteMarked(Criteria scope) {
		int deleted = 0;
		ObjectId after = null;
		Instant uploadClosedBefore = clock.instant().minus(UPLOAD_GRACE);
		while (true) {
			Criteria criteria = Criteria.where("status").is(ChatAttachmentStatus.DELETING);
			if (after != null) {
				criteria = criteria.and("_id").gt(after);
			}
			List<ChatAttachment> page;
			try {
				page = mongo.find(Query.query(new Criteria().andOperator(scope, criteria))
						.with(Sort.by(Sort.Direction.ASC, "_id")).limit(BATCH), ChatAttachment.class);
			} catch (RuntimeException e) {
				log.error("삭제할 첨부를 읽지 못했어요.", e);
				return deleted;
			}
			if (page.isEmpty()) {
				return deleted;
			}
			after = page.get(page.size() - 1).getId();
			for (ChatAttachment attachment : page) {
				try {
					storage.delete(attachment.getKey());
					deleted++;
				} catch (RuntimeException e) {
					log.warn("S3 첨부를 지우지 못했어요. 정리 작업이 다시 지워요. (attachmentId={})", attachment.getId(), e);
					continue;
				}
				if (attachment.getCreatedAt() == null || attachment.getCreatedAt().isBefore(uploadClosedBefore)) {
					mongo.remove(Query.query(Criteria.where("_id").is(attachment.getId()).and("status")
							.is(ChatAttachmentStatus.DELETING)), ChatAttachment.class);
				}
			}
		}
	}

	// 앞서 넘긴 삭제가 모두 끝날 때까지 기다린다(한 스레드라 빈 작업이 끝나면 앞의 작업도 끝났다). 테스트용
	public void awaitIdle(Duration timeout) throws Exception {
		executor.submit(() -> {
		}).get(timeout.toMillis(), TimeUnit.MILLISECONDS);
	}

	@Override
	public void destroy() {
		executor.shutdownNow();
	}

}
