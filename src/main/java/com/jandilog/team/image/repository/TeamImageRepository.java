package com.jandilog.team.image.repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

// 업로드 행(team_image_upload)과 지금 쓰는 이미지 키 조회 (DB명세서 1-2 · 1-22)
@Repository
public class TeamImageRepository {

	// 확정에 쓰는 업로드의 신고 값
	public record ClaimedUpload(String contentType, int size) {
	}

	// 정리할 업로드. liveImageKey는 그 팀이 지금 쓰는 이미지 키(없거나 삭제된 팀이면 null)
	public record StoredUpload(UUID id, long teamId, boolean uploadCleaned, String liveImageKey) {
	}

	private static final String STORED_UPLOADS = """
			select u.id, u.team_id, u.upload_cleaned_at is not null as cleaned,
			       case when t.deleted_at is null then t.image_key end as live_key
			from team_image_upload u join team t on t.id = u.team_id
			""";

	private final JdbcClient jdbc;

	public TeamImageRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	public void insertUpload(UUID id, long teamId, long memberId, String contentType, int size, LocalDateTime now) {
		jdbc.sql("""
				insert into team_image_upload (id, team_id, member_id, content_type, size, created_at)
				values (:id, :teamId, :memberId, :contentType, :size, :now)
				""")
				.param("id", id)
				.param("teamId", teamId)
				.param("memberId", memberId)
				.param("contentType", contentType)
				.param("size", size)
				.param("now", now)
				.update();
	}

	// 그 회원이 그 팀에 발급받아 아직 쓰지 않은 업로드를 쓴 것으로 바꾼다. 동시에 불러도 하나만 성공한다
	public Optional<ClaimedUpload> claimUpload(UUID id, long teamId, long memberId, LocalDateTime createdFrom,
			LocalDateTime now) {
		return jdbc.sql("""
				update team_image_upload set used_at = :now
				where id = :id and team_id = :teamId and member_id = :memberId
				  and used_at is null and created_at >= :createdFrom
				returning content_type, size
				""")
				.param("now", now)
				.param("id", id)
				.param("teamId", teamId)
				.param("memberId", memberId)
				.param("createdFrom", createdFrom)
				.query((rs, rowNum) -> new ClaimedUpload(rs.getString("content_type"), rs.getInt("size")))
				.optional();
	}

	public List<StoredUpload> findUploadsBefore(LocalDateTime createdBefore) {
		return storedUploads("where u.created_at < :value order by u.created_at", createdBefore);
	}

	public List<StoredUpload> findUploadsOfTeam(long teamId) {
		return storedUploads("where u.team_id = :value", teamId);
	}

	private List<StoredUpload> storedUploads(String condition, Object value) {
		return jdbc.sql(STORED_UPLOADS + condition)
				.param("value", value)
				.query((rs, rowNum) -> new StoredUpload(rs.getObject("id", UUID.class), rs.getLong("team_id"),
						rs.getBoolean("cleaned"), rs.getString("live_key")))
				.list();
	}

	public void markUploadCleaned(UUID id, LocalDateTime now) {
		jdbc.sql("update team_image_upload set upload_cleaned_at = :now where id = :id")
				.param("now", now)
				.param("id", id)
				.update();
	}

	public void deleteUpload(UUID id) {
		jdbc.sql("delete from team_image_upload where id = :id").param("id", id).update();
	}

	// 지금 쓰는 토큰의 이미지 키. 옛 토큰과 삭제된 팀은 없다
	public Optional<String> findImageKey(String token) {
		return jdbc.sql("select image_key from team where image_token = :token and deleted_at is null")
				.param("token", token)
				.query(String.class)
				.optional();
	}

	public boolean isInUse(String imageKey) {
		return jdbc.sql("select exists (select 1 from team where image_key = :key and deleted_at is null)")
				.param("key", imageKey)
				.query(Boolean.class)
				.single();
	}

}
