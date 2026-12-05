package com.jandilog.member.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

// 프로필 사진 주소 규칙: GitHub 사진 주소(https://avatars.githubusercontent.com/)이고 512자 이하만 (2026-12-05 사용자 결정)
class MemberProfileImageUrlTest {

	private static final String PREFIX = "https://avatars.githubusercontent.com/";

	@ParameterizedTest
	@ValueSource(strings = {"https://avatars.githubusercontent.com/u/583231?v=4",
			"https://avatars.githubusercontent.com/u/583231"})
	void GitHub_사진_주소는_그대로_쓴다(String url) {
		assertThat(MemberService.toProfileImageUrl(url)).isEqualTo(url);
	}

	@Test
	void 길이가_512자면_쓴다() {
		String url = PREFIX + "u/" + "1".repeat(512 - PREFIX.length() - 2);

		assertThat(url).hasSize(512);
		assertThat(MemberService.toProfileImageUrl(url)).isEqualTo(url);
	}

	@Test
	void 길이가_513자면_쓰지_않는다() {
		String url = PREFIX + "u/" + "1".repeat(513 - PREFIX.length() - 2);

		assertThat(url).hasSize(513);
		assertThat(MemberService.toProfileImageUrl(url)).isNull();
	}

	@ParameterizedTest
	@NullAndEmptySource
	void 값이_없으면_쓰지_않는다(String url) {
		assertThat(MemberService.toProfileImageUrl(url)).isNull();
	}

	@ParameterizedTest
	@ValueSource(strings = {
			"https://avatars.githubusercontent.com.evil.com/u/1",
			"https://avatars.githubusercontent.com@evil.com/u/1",
			"https://evil.com@avatars.githubusercontent.com/u/1",
			"https://avatars.githubusercontent.com:8443/u/1",
			"http://avatars.githubusercontent.com/u/1",
			"HTTPS://avatars.githubusercontent.com/u/1",
			"https://AVATARS.githubusercontent.com/u/1",
			"https://example.com/avatar.png",
			"//avatars.githubusercontent.com/u/1",
			"javascript:alert(1)",
			" https://avatars.githubusercontent.com/u/1",
			"https://avatars.githubusercontent.com/u/1 onerror=x",
			"https://avatars.githubusercontent.com/u/1\"onerror=\"x",
			"https://avatars.githubusercontent.com/u/1'x",
			"https://avatars.githubusercontent.com/u/<script>",
			"https://avatars.githubusercontent.com/u/1\\x",
			"https://avatars.githubusercontent.com/u/1\nx",
			"https://avatars.githubusercontent.com/u/1\u0000",
			"https://avatars.githubusercontent.com/u/1\u007F"})
	void GitHub_사진_주소가_아니거나_위험한_문자가_있으면_쓰지_않는다(String url) {
		assertThat(MemberService.toProfileImageUrl(url)).isNull();
	}

}
