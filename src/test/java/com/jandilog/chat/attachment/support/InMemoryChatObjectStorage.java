package com.jandilog.chat.attachment.support;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import com.jandilog.chat.attachment.storage.ChatObjectStorage;
import com.jandilog.chat.attachment.storage.ChatStorageException;
import com.jandilog.chat.attachment.storage.PresignedUpload;

// 테스트용 메모리 저장소. 업로드는 put으로 흉내 내고, failing이면 모든 호출이 저장소 장애처럼 실패한다
public class InMemoryChatObjectStorage implements ChatObjectStorage {

	public static final String BASE_URL = "https://memory.test/";

	private record StoredBytes(byte[] bytes, String contentType) {
	}

	private final Map<String, StoredBytes> objects = new ConcurrentHashMap<>();
	private final List<String> deletedPrefixes = new CopyOnWriteArrayList<>();
	private final List<String> deletedKeys = new CopyOnWriteArrayList<>();
	private volatile boolean failing;

	public void reset() {
		objects.clear();
		deletedPrefixes.clear();
		deletedKeys.clear();
		failing = false;
	}

	public void failing(boolean failing) {
		this.failing = failing;
	}

	// 브라우저가 presigned PUT으로 올린 것처럼 넣는다
	public void put(String key, byte[] bytes, String contentType) {
		objects.put(key, new StoredBytes(bytes.clone(), contentType));
	}

	public boolean contains(String key) {
		return objects.containsKey(key);
	}

	public List<String> deletedPrefixes() {
		return List.copyOf(deletedPrefixes);
	}

	public List<String> deletedKeys() {
		return List.copyOf(deletedKeys);
	}

	@Override
	public boolean enabled() {
		return true;
	}

	@Override
	public PresignedUpload presignUpload(String key, String contentType, long size, Duration ttl) {
		check();
		return new PresignedUpload(BASE_URL + key + "?op=put",
				List.of(new PresignedUpload.Header("content-length", Long.toString(size)),
						new PresignedUpload.Header("content-type", contentType),
						new PresignedUpload.Header("if-none-match", "*")),
				Instant.now().plus(ttl));
	}

	@Override
	public void store(String key, byte[] bytes, String contentType) {
		check();
		if (objects.putIfAbsent(key, new StoredBytes(bytes.clone(), contentType)) != null) {
			throw new ChatStorageException("이미 있는 키", null);
		}
	}

	@Override
	public String presignDownload(String key, String contentType, String contentDisposition, Duration ttl) {
		check();
		return BASE_URL + key + "?op=get&type=" + contentType + "&disposition="
				+ URLEncoder.encode(contentDisposition, StandardCharsets.UTF_8) + "&expires=" + ttl.toSeconds();
	}

	@Override
	public Optional<StoredObject> head(String key) {
		check();
		StoredBytes stored = objects.get(key);
		return stored == null ? Optional.empty()
				: Optional.of(new StoredObject(stored.bytes().length, stored.contentType()));
	}

	@Override
	public byte[] readHead(String key, int length) {
		check();
		StoredBytes stored = objects.get(key);
		if (stored == null) {
			throw new ChatStorageException("없는 객체", null);
		}
		return Arrays.copyOf(stored.bytes(), Math.min(length, stored.bytes().length));
	}

	@Override
	public void delete(String key) {
		check();
		objects.remove(key);
		deletedKeys.add(key);
	}

	@Override
	public void deletePrefix(String prefix) {
		check();
		deletedPrefixes.add(prefix);
		objects.keySet().removeIf(key -> key.startsWith(prefix));
	}

	private void check() {
		if (failing) {
			throw new ChatStorageException("테스트 저장소 장애", null);
		}
	}

}
