package com.jandilog.chat.github.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;

// 레포 이름 owner/name 형식 검사 (DB명세서 1-20)
class RepoFullNamesTest {

	@Test
	void 앞뒤_빈_칸을_빼고_그대로_둔다() {
		assertThat(RepoFullNames.normalize(" ​Owner-1/My.Repo_2-x ")).isEqualTo("Owner-1/My.Repo_2-x");
	}

	@Test
	void 소유자_39자와_레포_100자까지_받는다() {
		String name = "o".repeat(39) + "/" + "r".repeat(100);

		assertThat(RepoFullNames.normalize(name)).isEqualTo(name);
	}

	@ParameterizedTest
	@ValueSource(strings = { "", "owner", "owner/", "/repo", "owner/repo/extra", "own er/repo", "owner/re po",
			"owner/.", "owner/..", "own_er/repo", "owner/레포", "https://github.com/owner/repo", "owner\\repo" })
	void 형식이_틀리면_잘못된_입력(String raw) {
		assertThatThrownBy(() -> RepoFullNames.normalize(raw)).isInstanceOfSatisfying(ApiException.class,
				e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.INVALID_INPUT));
	}

	@Test
	void 길이를_넘으면_잘못된_입력() {
		assertThatThrownBy(() -> RepoFullNames.normalize("o".repeat(40) + "/repo")).isInstanceOf(ApiException.class);
		assertThatThrownBy(() -> RepoFullNames.normalize("owner/" + "r".repeat(101))).isInstanceOf(ApiException.class);
		assertThatThrownBy(() -> RepoFullNames.normalize(null)).isInstanceOf(ApiException.class);
	}

	@Test
	void 비교_키는_소문자() {
		assertThat(RepoFullNames.key("Owner/Repo")).isEqualTo("owner/repo");
	}

}
