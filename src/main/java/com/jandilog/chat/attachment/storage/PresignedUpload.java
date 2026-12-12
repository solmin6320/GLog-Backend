package com.jandilog.chat.attachment.storage;

import java.time.Instant;
import java.util.List;

// 업로드 주소와 PUT에 그대로 실어야 하는 헤더(host 제외), 만료 시각
public record PresignedUpload(String url, List<Header> headers, Instant expiresAt) {

	public PresignedUpload {
		headers = List.copyOf(headers);
	}

	public record Header(String name, String value) {
	}

}
