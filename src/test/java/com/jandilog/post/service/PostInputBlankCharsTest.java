package com.jandilog.post.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.validation.InputRules;
import com.jandilog.post.domain.PostSections;
import com.jandilog.post.domain.PostType;
import com.jandilog.post.dto.PostSectionsInput;

// 실전 공격 S1-01·S1-03 재현과 회귀: 유니코드 공백·제로폭 문자·소프트 하이픈은 빈 칸으로 보고,
// 태그는 NFKC 정규화와 보이지 않는 글자 제거 뒤에 중복을 가린다
class PostInputBlankCharsTest {

	// NBSP, 제로폭 공백·비결합자·결합자, 단어 결합자, BOM, 소프트 하이픈, 전각 공백, 좁은 NBSP, 숫자 폭 공백
	private static final String[] BLANKS = {" ", "​", "‌", "‍", "⁠", "﻿", "­",
			"　", " ", " "};

	private static void assertCode(Runnable action, ErrorCode expected) {
		assertThatThrownBy(action::run).isInstanceOfSatisfying(ApiException.class,
				e -> assertThat(e.getErrorCode()).isEqualTo(expected));
	}

	// ----- S1-01 빈 칸 -----

	@ParameterizedTest
	@ValueSource(strings = {" ", "​", "‌", "‍", "⁠", "﻿", "­", "　",
			"​  ­", "\t⁠\n"})
	void 보이지_않는_글자만_있는_제목은_TITLE_REQUIRED다(String raw) {
		assertCode(() -> PostInputRules.title(raw), ErrorCode.TITLE_REQUIRED);
	}

	@ParameterizedTest
	@ValueSource(strings = {" ", "​", "﻿", "­", "​ "})
	void 보이지_않는_글자만_있는_댓글은_INVALID_INPUT이다(String raw) {
		assertCode(() -> PostInputRules.commentContent(raw), ErrorCode.INVALID_INPUT);
	}

	@Test
	void 공격_재현_제로폭과_NBSP로_채운_개발일지는_기록글이_아니다() {
		PostSections sections = PostInputRules.sections(PostType.DEVLOG,
				new PostSectionsInput(null, null, null, "​", " "));

		assertThat(sections.did()).isEmpty();
		assertThat(sections.learned()).isEmpty();
		assertThat(sections.isComplete(PostType.DEVLOG)).isFalse();
	}

	@Test
	void 보이지_않는_글자만_있는_트러블슈팅_항목은_비어_있는_것으로_본다() {
		for (String blank : BLANKS) {
			PostSections sections = PostInputRules.sections(PostType.TROUBLESHOOTING,
					new PostSectionsInput("문제", blank, "해결", null, null));
			assertThat(sections.isComplete(PostType.TROUBLESHOOTING)).as("U+%04X", (int) blank.charAt(0)).isFalse();
		}
	}

	@Test
	void 저장된_값에_보이지_않는_글자만_있어도_필수_항목을_채운_것으로_보지_않는다() {
		assertThat(new PostSections(null, null, null, "​", "배운 점").isComplete(PostType.DEVLOG)).isFalse();
		assertThat(new PostSections(null, null, null, "한 일", "­").isComplete(PostType.DEVLOG)).isFalse();
	}

	@Test
	void 내용이_있으면_앞뒤의_보이지_않는_글자만_지우고_가운데는_그대로_둔다() {
		assertThat(PostInputRules.title("​ Redis TTL​")).isEqualTo("Redis TTL");
		assertThat(PostInputRules.commentContent("﻿좋아요­")).isEqualTo("좋아요");
		PostSections sections = PostInputRules.sections(PostType.DEVLOG,
				new PostSectionsInput(null, null, null, "　한 일​", "배운 점"));
		assertThat(sections.did()).isEqualTo("한 일");
		assertThat(sections.isComplete(PostType.DEVLOG)).isTrue();
	}

	@Test
	void 제목_길이는_보이지_않는_글자를_지운_뒤에_센다() {
		assertThat(PostInputRules.title("​".repeat(10) + "a".repeat(60) + " ".repeat(10))).hasSize(60);
	}

	@Test
	void 보통_글자와_공백은_지금처럼_처리한다() {
		assertThat(PostInputRules.title("  제목  ")).isEqualTo("제목");
		assertThat(InputRules.isBlank("a")).isFalse();
		assertThat(InputRules.isBlank("가")).isFalse();
		assertThat(InputRules.isBlank("-")).isFalse();
		assertThat(InputRules.isBlank(" \t\n")).isTrue();
		assertThat(InputRules.isBlank(null)).isTrue();
		assertThat(InputRules.trimBlank(null)).isEmpty();
	}

	// ----- S1-03 태그 정규화 -----

	@Test
	void 공격_재현_제로폭_소프트하이픈_전각으로_쪼갠_같은_태그는_하나로_합친다() {
		List<String> tags = PostInputRules.tags(
				List.of("java", "ja​va", "ja­va", "ｊａｖａ", "JAVA⁠", "﻿java‍"));

		assertThat(tags).containsExactly("java");
	}

	@Test
	void 보이지_않는_글자만_있는_태그는_버린다() {
		assertThat(PostInputRules.tags(List.of("​", "­", " ", "spring"))).containsExactly("spring");
	}

	@Test
	void 정규화한_서로_다른_태그_6개는_개수_초과다() {
		assertCode(() -> PostInputRules.tags(List.of("a", "ｂ", "c​", "d", "e", "f")),
				ErrorCode.TAG_LIMIT_EXCEEDED);
	}

	@Test
	void 태그_길이는_정규화한_뒤에_센다() {
		assertThat(PostInputRules.tags(List.of("a".repeat(20) + "​​"))).containsExactly("a".repeat(20));
		assertCode(() -> PostInputRules.tags(List.of("a".repeat(21))), ErrorCode.TAG_TOO_LONG);
	}

	@Test
	void 태그_필터도_같은_정규화로_찾는다() {
		assertThat(PostInputRules.tagFilter("ＪＡＶＡ")).isEqualTo("java");
		assertThat(PostInputRules.tagFilter("ja​va")).isEqualTo("java");
		assertThat(PostInputRules.tagFilter("​")).isNull();
		assertThat(PostInputRules.tagFilter(null)).isNull();
		assertThat(PostInputRules.tagFilter("  spring  ")).isEqualTo("spring");
	}

	@Test
	void 태그_필터는_태그_길이_상한_20자를_넘으면_INVALID_INPUT이다() {
		assertThat(PostInputRules.tagFilter("a".repeat(20))).hasSize(20);
		assertCode(() -> PostInputRules.tagFilter("a".repeat(21)), ErrorCode.INVALID_INPUT);
		assertCode(() -> PostInputRules.tagFilter("a".repeat(100_000)), ErrorCode.INVALID_INPUT);
		// 정규화하면 길어지는 글자(U+FDFA는 18자로 풀린다)도 정리한 길이로 다시 본다
		assertCode(() -> PostInputRules.tagFilter("ﷺﷺ"), ErrorCode.INVALID_INPUT);
	}

	// ----- C-05 한글 채움 문자 -----

	@ParameterizedTest
	@ValueSource(strings = {"\u3164", "\u115F", "\u1160", "\uFFA0"})
	void 한글_채움_문자는_빈_칸_글자다(String filler) {
		assertThat(InputRules.isBlank(filler)).isTrue();
		assertThat(InputRules.trimBlank(filler + "제목" + filler)).isEqualTo("제목");
		assertCode(() -> PostInputRules.title(filler), ErrorCode.TITLE_REQUIRED);
	}

	@Test
	void 태그_안쪽의_한글_채움_문자는_지워진다() {
		assertThat(PostInputRules.normalizeTag("re\u3164act")).isEqualTo("react");
		assertThat(PostInputRules.normalizeTag("re\uFFA0act")).isEqualTo("react");
		assertThat(PostInputRules.normalizeTag("re\u115Fact")).isEqualTo("react");
		assertThat(PostInputRules.normalizeTag("\u3164")).isNull();
	}

}
