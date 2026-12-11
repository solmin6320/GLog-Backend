package com.jandilog.chat.domain;

import java.text.Normalizer;
import java.time.LocalDateTime;
import java.util.Locale;

import com.jandilog.common.validation.InputRules;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

// V6 chat_channel 매핑 (DB명세서 1-17). 채널은 실제로 지운다. name_key는 대소문자 무시 중복 검사용
@Entity
@Table(name = "chat_channel")
public class ChatChannel {

	public static final String DEFAULT_NAME = "일반";

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	@Column(name = "team_id", nullable = false, updatable = false)
	private long teamId;

	@Column(nullable = false, length = 20)
	private String name;

	@Column(name = "name_key", nullable = false, length = 80)
	private String nameKey;

	@Column(name = "created_at", nullable = false, updatable = false)
	private LocalDateTime createdAt;

	protected ChatChannel() {
	}

	public static ChatChannel create(long teamId, String name, LocalDateTime now) {
		ChatChannel channel = new ChatChannel();
		channel.teamId = teamId;
		channel.rename(name);
		channel.createdAt = now;
		return channel;
	}

	public static final int NAME_KEY_MAX_LENGTH = 80;

	// 중복 검사 키: NFKC, 보이지 않는 글자 제거, 소문자 (C-06). 겉보기 같은 이름(전각·NFD·제로폭)을 같은 키로 모은다
	public static String keyOf(String name) {
		String normalized = Normalizer.normalize(name, Normalizer.Form.NFKC);
		StringBuilder key = new StringBuilder(normalized.length());
		normalized.codePoints().filter(codePoint -> !InputRules.isInvisibleChar(codePoint) && !isIgnorableInKey(codePoint))
				.forEach(key::appendCodePoint);
		return key.toString().toLowerCase(Locale.ROOT);
	}

	// 키에서 지우는 글자: 서식 문자 Cf(방향 제어·태그 문자·U+2061~2064·U+180E 등), 결합 문자 무시 기호 CGJ(U+034F),
	// 변형 선택자(U+FE00~FE0F, U+E0100~E01EF) (C-06, S2-C17)
	static boolean isIgnorableInKey(int codePoint) {
		return Character.getType(codePoint) == Character.FORMAT || codePoint == 0x034F
				|| (codePoint >= 0xFE00 && codePoint <= 0xFE0F) || (codePoint >= 0xE0100 && codePoint <= 0xE01EF);
	}

	public void rename(String name) {
		this.name = name;
		this.nameKey = keyOf(name);
	}

	public Long getId() {
		return id;
	}

	public long getTeamId() {
		return teamId;
	}

	public String getName() {
		return name;
	}

	public String getNameKey() {
		return nameKey;
	}

	public LocalDateTime getCreatedAt() {
		return createdAt;
	}

}
