package com.jandilog.member.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.validation.InputRules;

// 회원 검색어 다듬기 · first 자르기 · LIKE 이스케이프
class MemberSearchServiceTest {

	@Test
	void 앞뒤_빈_칸과_맨_앞_골뱅이_하나를_뗀다() {
		assertThat(MemberSearchService.normalize("  @octo ")).isEqualTo("octo");
		assertThat(MemberSearchService.normalize("@ octo\u200B")).isEqualTo("octo");
		assertThat(MemberSearchService.normalize("@@octo")).isEqualTo("@octo");
		assertThat(MemberSearchService.normalize("잔디")).isEqualTo("잔디");
	}

	@ParameterizedTest
	@ValueSource(strings = {"", " ", "a", "@a", "@", "\u3164a"})
	void 다듬은_뒤_2자_미만은_잘못된_입력이다(String raw) {
		assertThatThrownBy(() -> MemberSearchService.normalize(raw)).isInstanceOfSatisfying(ApiException.class,
				e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.INVALID_INPUT));
	}

	@Test
	void 오십자까지_받고_오십일자는_잘못된_입력이다() {
		assertThat(MemberSearchService.normalize("😀".repeat(50))).hasSize(100);
		assertThatThrownBy(() -> MemberSearchService.normalize("a".repeat(51))).isInstanceOf(ApiException.class);
		assertThatThrownBy(() -> MemberSearchService.normalize(null)).isInstanceOf(ApiException.class);
	}

	@Test
	void first는_1에서_10으로_자르고_없으면_5다() {
		assertThat(MemberSearchService.size(null)).isEqualTo(5);
		assertThat(MemberSearchService.size(0)).isEqualTo(1);
		assertThat(MemberSearchService.size(-3)).isEqualTo(1);
		assertThat(MemberSearchService.size(7)).isEqualTo(7);
		assertThat(MemberSearchService.size(11)).isEqualTo(10);
	}

	@Test
	void LIKE_와일드카드와_이스케이프_문자를_글자로_바꾼다() {
		assertThat(InputRules.likeEscape("A%b_C!d\\")).isEqualTo("a!%b!_c!!d\\");
	}

}
