package com.jandilog.team.image.service;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import org.springframework.stereotype.Component;

import com.jandilog.chat.attachment.storage.ChatObjectStorage;
import com.jandilog.team.image.repository.TeamImageRepository;
import com.jandilog.team.image.repository.TeamImageRepository.StoredUpload;

// 팀 이미지 S3 파일 삭제. 우리가 기록한 키만 지우고 버킷을 나열하지 않는다.
// 바꾸기 · 지우기 · 팀 삭제 뒤에는 요청 스레드 밖(한 스레드)에서 바로 지워 보고, 실패하면 매일 정리(cleanup)가 업로드 행으로 다시 찾아 지운다
@Component
public class TeamImagePurger implements DisposableBean {

	// 업로드 확정은 발급 뒤 10분 안에만 시작하므로 이만큼 지난 행은 새로 이미지가 되지 않는다
	static final Duration KEEP = Duration.ofHours(24);
	private static final int QUEUE_CAPACITY = 500;

	private static final Logger log = LoggerFactory.getLogger(TeamImagePurger.class);

	private final TeamImageRepository repository;
	private final ChatObjectStorage storage;
	private final Clock clock;
	private final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
			new ArrayBlockingQueue<>(QUEUE_CAPACITY), new CustomizableThreadFactory("team-image-s3-"));

	public TeamImagePurger(TeamImageRepository repository, ChatObjectStorage storage, Clock clock) {
		this.repository = repository;
		this.storage = storage;
		this.clock = clock;
	}

	// 확정하고 남은 업로드 파일
	void deleteUploadLater(long teamId, UUID uploadId) {
		later("teamId=" + teamId + ", uploadId=" + uploadId,
				() -> storage.delete(TeamImageKeys.upload(teamId, uploadId)));
	}

	// 더 쓰지 않는 이미지. 커밋 응답을 받지 못한 경우가 있어 지금 쓰는 키인지 다시 본다
	void deleteImageLater(String imageKey) {
		if (imageKey == null) {
			return;
		}
		later("key=" + imageKey, () -> {
			if (!repository.isInUse(imageKey)) {
				storage.delete(imageKey);
			}
		});
	}

	// 삭제된 팀의 파일 전부. 아직 살아 있는 업로드 주소로 다시 올라올 수 있어 행은 매일 정리에 맡긴다
	void deleteTeamLater(long teamId) {
		later("teamId=" + teamId, () -> repository.findUploadsOfTeam(teamId).forEach(this::deleteFiles));
	}

	private void later(String target, Runnable work) {
		if (!storage.enabled()) {
			return;
		}
		try {
			executor.execute(() -> {
				try {
					work.run();
				}
				catch (RuntimeException e) {
					log.warn("팀 이미지 파일을 지우지 못했어요. 정리 작업이 다시 지워요. ({})", target, e);
				}
			});
		}
		catch (RejectedExecutionException e) {
			log.warn("팀 이미지 삭제 대기열이 차서 건너뜁니다. 정리 작업이 다시 지워요. ({})", target);
		}
	}

	// 매일 정리: 24시간 넘은 업로드 중 지금 쓰는 이미지가 아니면 두 파일과 행을 지운다.
	// 지금 쓰는 이미지면 업로드 파일만 한 번 지우고 표시를 남긴다
	public void cleanup() {
		if (!storage.enabled()) {
			return;
		}
		LocalDateTime now = LocalDateTime.now(clock).truncatedTo(ChronoUnit.SECONDS);
		int deleted = 0;
		int failed = 0;
		for (StoredUpload upload : repository.findUploadsBefore(now.minus(KEEP))) {
			boolean inUse = isInUse(upload);
			if (inUse && upload.uploadCleaned()) {
				continue;
			}
			try {
				deleteFiles(upload);
				if (inUse) {
					repository.markUploadCleaned(upload.id(), now);
				}
				else {
					repository.deleteUpload(upload.id());
					deleted++;
				}
			}
			catch (RuntimeException e) {
				failed++;
				log.warn("팀 이미지 업로드를 정리하지 못했어요. 다음 정리 때 다시 해요. (uploadId={})", upload.id(), e);
			}
		}
		log.info("팀 이미지 정리: 쓰지 않는 업로드 {}개를 지웠고 {}개는 실패했어요.", deleted, failed);
	}

	private void deleteFiles(StoredUpload upload) {
		storage.delete(TeamImageKeys.upload(upload.teamId(), upload.id()));
		if (!isInUse(upload)) {
			storage.delete(TeamImageKeys.image(upload.teamId(), upload.id()));
		}
	}

	private static boolean isInUse(StoredUpload upload) {
		return TeamImageKeys.image(upload.teamId(), upload.id()).equals(upload.liveImageKey());
	}

	// 앞서 넘긴 삭제가 모두 끝날 때까지 기다린다. 테스트용
	public void awaitIdle(Duration timeout) throws Exception {
		executor.submit(() -> {
		}).get(timeout.toMillis(), TimeUnit.MILLISECONDS);
	}

	@Override
	public void destroy() {
		executor.shutdownNow();
	}

}
