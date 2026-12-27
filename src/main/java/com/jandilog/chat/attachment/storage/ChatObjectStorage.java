package com.jandilog.chat.attachment.storage;

import java.time.Duration;
import java.util.Optional;

// 채팅 첨부(chat/)와 팀 이미지(team/)가 함께 쓰는 객체 저장소. 운영은 S3, 테스트는 메모리 구현.
// 저장소 호출이 실패하면 ChatStorageException(없는 객체는 예외가 아니라 빈 값)
public interface ChatObjectStorage {

	// 버킷이 설정돼 첨부를 쓸 수 있는지
	boolean enabled();

	// 형식·크기를 서명에 넣은 업로드 주소. 덮어쓰기는 막는다
	PresignedUpload presignUpload(String key, String contentType, long size, Duration ttl);

	// 서버가 만든 파일을 바로 저장한다. 같은 키가 이미 있으면 실패한다
	void store(String key, byte[] bytes, String contentType);

	// 짧게 유효한 보기 주소. 응답 Content-Type·Content-Disposition을 서명에 넣어 저장된 메타데이터를 덮어쓴다
	String presignDownload(String key, String contentType, String contentDisposition, Duration ttl);

	// 객체 크기·형식. 없으면 빈 값
	Optional<StoredObject> head(String key);

	// 앞부분 바이트(범위 GET). 객체가 더 짧으면 있는 만큼
	byte[] readHead(String key, int length);

	void delete(String key);

	// 그 접두사의 객체를 모두 지운다
	void deletePrefix(String prefix);

	record StoredObject(long size, String contentType) {
	}

}
