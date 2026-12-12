package com.jandilog.chat.attachment.storage;

// 저장소 호출 실패(권한·네트워크·설정). 사용자에게는 CHAT_ATTACHMENT_UNAVAILABLE로 보인다
public class ChatStorageException extends RuntimeException {

	public ChatStorageException(String message, Throwable cause) {
		super(message, cause);
	}

}
