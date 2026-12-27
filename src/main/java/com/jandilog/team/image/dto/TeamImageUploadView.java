package com.jandilog.team.image.dto;

import java.util.List;

// GraphQL TeamImageUpload. requiredHeaders는 PUT에 그대로 실어야 하는 서명 헤더, expiresAt은 KST ISO-8601
public record TeamImageUploadView(String uploadId, String uploadUrl, List<Header> requiredHeaders, String expiresAt) {

	public record Header(String name, String value) {
	}

}
