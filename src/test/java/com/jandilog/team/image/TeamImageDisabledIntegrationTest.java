package com.jandilog.team.image;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.jandilog.common.exception.ErrorCode;
import com.jandilog.team.dto.TeamResponse;
import com.jandilog.team.image.service.TeamImagePurger;
import com.jandilog.team.image.service.TeamImageService;
import com.jandilog.team.support.TeamIntegrationTest;

// CHAT_S3_BUCKET이 없는 기본 설정: 팀 이미지 올리기만 꺼지고 팀 기능은 그대로다
class TeamImageDisabledIntegrationTest extends TeamIntegrationTest {

	@Autowired
	private TeamImageService imageService;
	@Autowired
	private TeamImagePurger purger;

	@Test
	void 버킷이_없으면_발급과_확정은_UNAVAILABLE이고_팀_기능은_그대로다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);

		assertApiError(() -> imageService.createUpload(leader, team.id(), "image/png", 10),
				ErrorCode.TEAM_IMAGE_UNAVAILABLE);
		assertApiError(() -> imageService.setImage(leader, team.id(), UUID.randomUUID().toString()),
				ErrorCode.TEAM_IMAGE_UNAVAILABLE);
		// 권한과 입력을 먼저 본다
		assertApiError(() -> imageService.createUpload(member(), team.id(), "image/png", 10), ErrorCode.FORBIDDEN);
		assertApiError(() -> imageService.createUpload(leader, team.id(), "image/gif", 10),
				ErrorCode.TEAM_IMAGE_INVALID);
		assertGraphQlOk(gql(leader, "query($id: ID!) { team(id: $id) { name imageUrl } }",
				Map.of("id", Long.toString(team.id()))));
		purger.cleanup();
		leaveService.delete(leader, team.id());
	}

	@Test
	void 버킷을_끈_뒤에도_이미지를_지우면_주소가_끊긴다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		String token = "t".repeat(32);
		jdbc.update("update team set image_key = ?, image_token = ? where id = ?",
				"team/" + team.id() + "/image/" + UUID.randomUUID(), token, team.id());
		assertThat(graphQl.get("/team-images/" + token, null).status()).isEqualTo(503);

		TeamResponse removed = imageService.removeImage(leader, team.id());

		assertThat(removed.imageToken()).isNull();
		assertThat(graphQl.get("/team-images/" + token, null).status()).isEqualTo(404);
	}

}
