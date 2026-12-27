package com.jandilog.team.image.service;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.jandilog.chat.attachment.domain.ChatImageType;
import com.jandilog.chat.attachment.storage.ChatObjectStorage;
import com.jandilog.chat.attachment.storage.ChatObjectStorage.StoredObject;
import com.jandilog.chat.attachment.storage.ChatStorageException;
import com.jandilog.chat.attachment.storage.PresignedUpload;
import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.time.KstFormats;
import com.jandilog.team.dto.TeamResponse;
import com.jandilog.team.image.dto.TeamImageUploadView;
import com.jandilog.team.image.repository.TeamImageRepository;
import com.jandilog.team.image.repository.TeamImageRepository.ClaimedUpload;
import com.jandilog.team.service.TeamAccessService;
import com.jandilog.team.service.TeamService;

// 팀 이미지 올리기 · 확정 · 지우기 · 읽기 (기능명세서 2장 '팀 이미지', 2026-12-27 사용자 결정).
// S3 호출은 모두 DB 트랜잭션 밖에서 한다. 이 클래스에는 @Transactional을 두지 않는다
@Service
public class TeamImageService {

	static final int MAX_SIZE = 1024 * 1024;
	static final Duration UPLOAD_TTL = Duration.ofMinutes(5);
	static final Duration CONFIRM_TTL = Duration.ofMinutes(10);

	private static final Logger log = LoggerFactory.getLogger(TeamImageService.class);

	private final TeamAccessService access;
	private final TeamService teamService;
	private final TeamImageRepository repository;
	private final ChatObjectStorage storage;
	private final TeamImageCodec codec;
	private final TeamImagePurger purger;
	private final Clock clock;

	public TeamImageService(TeamAccessService access, TeamService teamService, TeamImageRepository repository,
			ChatObjectStorage storage, TeamImageCodec codec, TeamImagePurger purger, Clock clock) {
		this.access = access;
		this.teamService = teamService;
		this.repository = repository;
		this.storage = storage;
		this.codec = codec;
		this.purger = purger;
		this.clock = clock;
	}

	public TeamImageUploadView createUpload(long memberId, long teamId, String contentType, int size) {
		boolean asAdmin = access.requireLeaderOrAdmin(access.requireAlive(teamId), memberId);
		ChatImageType type = ChatImageType.of(contentType)
				.filter(found -> found == ChatImageType.PNG || found == ChatImageType.JPEG)
				.orElseThrow(() -> new ApiException(ErrorCode.TEAM_IMAGE_INVALID));
		if (size < 1 || size > MAX_SIZE) {
			throw new ApiException(ErrorCode.TEAM_IMAGE_INVALID);
		}
		requireStorage();
		UUID id = UUID.randomUUID();
		PresignedUpload upload;
		try {
			upload = storage.presignUpload(TeamImageKeys.upload(teamId, id), type.contentType(), size, UPLOAD_TTL);
		}
		catch (ChatStorageException e) {
			log.warn("팀 이미지 업로드 주소를 만들지 못했어요. (teamId={})", teamId, e);
			throw new ApiException(ErrorCode.TEAM_IMAGE_UNAVAILABLE);
		}
		// 주소를 주기 전에 저장해 두어야 올라온 파일을 정리가 찾는다
		repository.insertUpload(id, teamId, memberId, type.contentType(), size, now());
		if (asAdmin) {
			access.logAdminUse("팀 이미지 업로드 주소 발급", memberId, teamId, null);
		}
		return new TeamImageUploadView(id.toString(), upload.url(),
				upload.headers().stream().map(h -> new TeamImageUploadView.Header(h.name(), h.value())).toList(),
				KstFormats.of(upload.expiresAt()));
	}

	// 업로드를 먼저 쓴 것으로 바꿔 한 번만 처리한다(같은 파일로 디코드를 되풀이시키지 못한다).
	// 권한 · 팀 삭제는 DB를 바꾸는 트랜잭션이 팀 행을 잠그고 다시 확인하고, 실패하면 올린 이미지를 지운다
	public TeamResponse setImage(long memberId, long teamId, String rawUploadId) {
		access.requireLeaderOrAdmin(access.requireAlive(teamId), memberId);
		requireStorage();
		UUID uploadId = parseUploadId(rawUploadId);
		LocalDateTime now = now();
		ClaimedUpload upload = repository.claimUpload(uploadId, teamId, memberId, now.minus(CONFIRM_TTL), now)
				.orElseThrow(() -> new ApiException(ErrorCode.TEAM_IMAGE_UPLOAD_EXPIRED));
		String imageKey = TeamImageKeys.image(teamId, uploadId);
		boolean storing = false;
		boolean done = false;
		try {
			byte[] image = readUpload(TeamImageKeys.upload(teamId, uploadId), upload);
			storing = true;
			storage.store(imageKey, image, upload.contentType());
			TeamService.ImageChange change = teamService.changeImage(memberId, teamId, imageKey);
			done = true;
			purger.deleteImageLater(change.previousKey());
			return change.team();
		}
		catch (ChatStorageException e) {
			log.warn("팀 이미지를 확정하지 못했어요. (teamId={}, uploadId={})", teamId, uploadId, e);
			throw new ApiException(ErrorCode.TEAM_IMAGE_UNAVAILABLE);
		}
		finally {
			purger.deleteUploadLater(teamId, uploadId);
			if (storing && !done) {
				purger.deleteImageLater(imageKey);
			}
		}
	}

	// 저장소가 꺼져 있어도 주소는 끊는다
	public TeamResponse removeImage(long memberId, long teamId) {
		TeamService.ImageChange change = teamService.changeImage(memberId, teamId, null);
		purger.deleteImageLater(change.previousKey());
		return change.team();
	}

	// 지금 쓰는 토큰의 이미지 키. 형식이 틀리면 DB를 부르지 않는다(부르는 쪽도 먼저 거른다)
	public Optional<String> findKey(String token) {
		return TeamImageTokens.isValid(token) ? repository.findImageKey(token) : Optional.empty();
	}

	// findKey로 찾은 이미지를 읽는다. 그사이 끊긴 주소면 빈 값, 저장소 장애는 TEAM_IMAGE_UNAVAILABLE
	public Optional<TeamImageFile> read(String token, String key) {
		requireStorage();
		try {
			byte[] bytes = storage.readHead(key, TeamImageCodec.MAX_OUTPUT_BYTES);
			ChatImageType type = ChatImageType.PNG.matches(bytes) ? ChatImageType.PNG : ChatImageType.JPEG;
			return Optional.of(new TeamImageFile(type.contentType(), bytes));
		}
		catch (ChatStorageException e) {
			// 읽는 사이 바뀌거나 지워져 파일이 사라진 것은 장애가 아니다
			if (repository.findImageKey(token).isEmpty()) {
				return Optional.empty();
			}
			log.warn("팀 이미지를 읽지 못했어요. (key={})", key, e);
			throw new ApiException(ErrorCode.TEAM_IMAGE_UNAVAILABLE);
		}
	}

	public record TeamImageFile(String contentType, byte[] bytes) {
	}

	private byte[] readUpload(String key, ClaimedUpload upload) {
		StoredObject stored = storage.head(key).orElseThrow(() -> new ApiException(ErrorCode.TEAM_IMAGE_INVALID));
		if (stored.size() != upload.size() || !upload.contentType().equals(stored.contentType())) {
			throw new ApiException(ErrorCode.TEAM_IMAGE_INVALID);
		}
		byte[] source = storage.readHead(key, MAX_SIZE);
		ChatImageType type = ChatImageType.of(upload.contentType())
				.orElseThrow(() -> new ApiException(ErrorCode.TEAM_IMAGE_INVALID));
		if (source.length != upload.size()) {
			throw new ApiException(ErrorCode.TEAM_IMAGE_INVALID);
		}
		return codec.reencode(type, source);
	}

	private void requireStorage() {
		if (!storage.enabled()) {
			throw new ApiException(ErrorCode.TEAM_IMAGE_UNAVAILABLE);
		}
	}

	// 형식이 틀린 id는 없는 업로드와 같게 본다
	private static UUID parseUploadId(String raw) {
		try {
			return UUID.fromString(raw.strip());
		}
		catch (IllegalArgumentException e) {
			throw new ApiException(ErrorCode.TEAM_IMAGE_UPLOAD_EXPIRED);
		}
	}

	private LocalDateTime now() {
		return LocalDateTime.now(clock).truncatedTo(ChronoUnit.SECONDS);
	}

}
