package com.jandilog.common.validation;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

// DB가 받지 못하는 글자 찾기 (S1-26-01)
class UnstorableInputInstrumentationTest {

	@Test
	@DisplayName("NUL과 짝이 없는 서로게이트는 저장할 수 없는 글자다")
	void findsNulAndLoneSurrogate() {
		assertThat(InputRules.hasUnstorableChar("a\0b")).isTrue();
		assertThat(InputRules.hasUnstorableChar("a" + (char) 0xD800 + "b")).isTrue();
		assertThat(InputRules.hasUnstorableChar("a" + (char) 0xDC00)).isTrue();
		assertThat(InputRules.hasUnstorableChar("" + (char) 0xDE00 + (char) 0xD83D)).isTrue();
	}

	@Test
	@DisplayName("한글, 이모지, 줄바꿈, 탭은 막지 않는다")
	void allowsOrdinaryText() {
		assertThat(InputRules.hasUnstorableChar("")).isFalse();
		assertThat(InputRules.hasUnstorableChar("한글 😀👨‍👩‍👧\r\n\t끝")).isFalse();
	}

	@Test
	@DisplayName("입력 객체와 목록 안쪽까지 찾고 글자가 아닌 값과 null은 넘긴다")
	void looksInsideNestedInput() {
		Map<String, Object> input = Map.of("input", Map.of("title", "제목", "tags", List.of("a", "b\0")));

		assertThat(UnstorableInputInstrumentation.hasUnstorableChar(input)).isTrue();
		assertThat(UnstorableInputInstrumentation.hasUnstorableChar(Map.of("first", 5, "tags", Arrays.asList("a", null))))
				.isFalse();
		assertThat(UnstorableInputInstrumentation.hasUnstorableChar((Object) null)).isFalse();
	}

}
