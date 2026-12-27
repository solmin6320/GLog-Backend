package com.jandilog.team.image.service;

import java.util.UUID;

// 팀 이미지의 S3 키. 확정 전과 확정 뒤 키가 모두 업로드 id로 정해져, 업로드 행만 있으면 두 파일을 찾는다
final class TeamImageKeys {

	private TeamImageKeys() {
	}

	static String upload(long teamId, UUID uploadId) {
		return "team/" + teamId + "/upload/" + uploadId;
	}

	static String image(long teamId, UUID uploadId) {
		return "team/" + teamId + "/image/" + uploadId;
	}

}
