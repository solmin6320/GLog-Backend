package com.jandilog.chat.service;

import org.bson.types.ObjectId;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.validation.InputRules;

// 메시지 본문·미리보기·id의 입력 규칙 (화면설계서 5-2-8)
final class ChatMessageRules {

	static final int CONTENT_MAX_LENGTH = 4000;
	static final int PREVIEW_LENGTH = 100;

	private ChatMessageRules() {
	}

	// 앞뒤 빈 칸 글자를 지우고(5-2-8), 비었거나 4000자(코드포인트)를 넘거나 줄바꿈·탭 밖의 제어 문자가 있으면 INVALID_INPUT (C-07)
	static String normalizeContent(String raw) {
		return normalizeContent(raw, false);
	}

	// allowEmpty면 빈 본문을 받는다(첨부가 있는 메시지)
	static String normalizeContent(String raw, boolean allowEmpty) {
		String content = InputRules.trimBlank(raw);
		if ((content.isEmpty() && !allowEmpty) || content.codePointCount(0, content.length()) > CONTENT_MAX_LENGTH
				|| InputRules.hasControlChar(content, true)) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		return content;
	}

	static String preview(String content) {
		if (content == null) {
			return "";
		}
		int count = content.codePointCount(0, content.length());
		return count <= PREVIEW_LENGTH ? content : content.substring(0, content.offsetByCodePoints(0, PREVIEW_LENGTH));
	}

	// 메시지 id(Mongo _id 16진수). 형식이 틀리면 없는 메시지와 같게 본다
	static ObjectId parseId(String raw) {
		if (raw == null || !ObjectId.isValid(raw.strip())) {
			throw new ApiException(ErrorCode.NOT_FOUND);
		}
		return new ObjectId(raw.strip());
	}

}
