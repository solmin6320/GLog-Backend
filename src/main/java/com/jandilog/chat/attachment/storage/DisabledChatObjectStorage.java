package com.jandilog.chat.attachment.storage;

import java.time.Duration;
import java.util.Optional;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;

// 버킷이 설정되지 않았을 때. 첨부 기능만 끄고 발급·확인은 CHAT_ATTACHMENT_UNAVAILABLE
public class DisabledChatObjectStorage implements ChatObjectStorage {

	@Override
	public boolean enabled() {
		return false;
	}

	@Override
	public PresignedUpload presignUpload(String key, String contentType, long size, Duration ttl) {
		throw unavailable();
	}

	@Override
	public void store(String key, byte[] bytes, String contentType) {
		throw unavailable();
	}

	@Override
	public String presignDownload(String key, String contentType, String contentDisposition, Duration ttl) {
		throw unavailable();
	}

	@Override
	public Optional<StoredObject> head(String key) {
		throw unavailable();
	}

	@Override
	public byte[] readHead(String key, int length) {
		throw unavailable();
	}

	@Override
	public void delete(String key) {
		throw unavailable();
	}

	@Override
	public void deletePrefix(String prefix) {
		throw unavailable();
	}

	private static ApiException unavailable() {
		return new ApiException(ErrorCode.CHAT_ATTACHMENT_UNAVAILABLE);
	}

}
