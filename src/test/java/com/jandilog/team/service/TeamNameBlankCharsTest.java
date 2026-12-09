package com.jandilog.team.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;

// 실전 공격 S1-01: 유니코드 공백·제로폭 문자·소프트 하이픈만 있는 팀 이름은 빈 이름이다
class TeamNameBlankCharsTest {

	@ParameterizedTest
	@ValueSource(strings = {"\u00a0", "\u200b", "\u200c", "\u200d", "\u2060", "\ufeff", "\u00ad", "\u3000",
			"\u200b\u00a0\u00ad"})
	void 보이지_않는_글자만_있는_팀_이름은_TEAM_NAME_REQUIRED다(String raw) {
		assertThatThrownBy(() -> TeamService.normalizeName(raw)).isInstanceOfSatisfying(ApiException.class,
				e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.TEAM_NAME_REQUIRED));
	}

	@Test
	void 앞뒤의_보이지_않는_글자를_지우고_길이를_센다() {
		assertThat(TeamService.normalizeName("\u200b잔디팀\u00a0")).isEqualTo("잔디팀");
		assertThat(TeamService.normalizeName("\ufeff" + "가".repeat(20) + "\u200b")).hasSize(20);
	}

}
