package com.jandilog.common.cache;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Supplier;

// 읽은 값을 서버 메모리에 잠깐 저장해 다시 쓴다 (2026-12-26 사용자 결정).
// 같은 키를 동시에 물으면 한 스레드만 읽고 나머지는 그 결과를 기다린다. 읽기에 실패하면 저장하지 않는다.
// 상한을 넘으면 먼저 읽은 키부터 버린다. ttl이 0이면 저장하지 않고 매번 읽는다
public class TimedCache<K, V> {

	private final Duration ttl;
	private final Clock clock;
	// 읽기 시작한 순서. 이 맵을 잠그고만 만진다
	private final Map<K, Entry<V>> entries;

	public TimedCache(Duration ttl, int maxEntries, Clock clock) {
		this.ttl = ttl;
		this.clock = clock;
		this.entries = new LinkedHashMap<>() {
			@Override
			protected boolean removeEldestEntry(Map.Entry<K, Entry<V>> eldest) {
				return size() > maxEntries;
			}
		};
	}

	public V get(K key, Supplier<V> loader) {
		if (ttl.isZero()) {
			return loader.get();
		}
		Entry<V> entry;
		boolean owner = false;
		synchronized (entries) {
			entry = entries.get(key);
			if (entry == null || entry.expiredAt(clock.instant())) {
				// 순서가 맨 뒤로 가게 지우고 다시 넣는다
				entries.remove(key);
				entry = new Entry<>();
				entries.put(key, entry);
				owner = true;
			}
		}
		return owner ? load(key, entry, loader) : await(entry);
	}

	int size() {
		synchronized (entries) {
			return entries.size();
		}
	}

	private V load(K key, Entry<V> entry, Supplier<V> loader) {
		try {
			V value = loader.get();
			entry.expiresAt = clock.instant().plus(ttl);
			entry.value.complete(value);
			return value;
		} catch (Throwable e) {
			synchronized (entries) {
				entries.remove(key, entry);
			}
			// 기다리던 요청도 같은 오류로 끝낸다
			entry.value.completeExceptionally(e);
			throw e;
		}
	}

	private V await(Entry<V> entry) {
		try {
			return entry.value.join();
		} catch (CompletionException e) {
			if (e.getCause() instanceof RuntimeException cause) {
				throw cause;
			}
			throw e;
		}
	}

	private static final class Entry<V> {

		private final CompletableFuture<V> value = new CompletableFuture<>();
		// 읽는 중이면 null
		private volatile Instant expiresAt;

		private boolean expiredAt(Instant now) {
			Instant end = expiresAt;
			return end != null && !now.isBefore(end);
		}

	}

}
