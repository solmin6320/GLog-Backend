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

	// 우회 시도: 호스트 대소문자, 퍼센트 인코딩 호스트, @ 사용자 정보, 유니코드 호스트, 포트
	@ParameterizedTest
	@ValueSource(strings = {
			"https://AVATARS.GITHUBUSERCONTENT.COM/u/1",
			"https://avatars.GitHubUserContent.com/u/1",
			"https://%61vatars.githubusercontent.com/u/1",
			"https://avatars.githubusercontent.com%2Eevil.com/u/1",
			"https://avatars.githubusercontent.com%40evil.com/u/1",
			"https://avatars.githubusercontent.com@evil.com/",
			"https://user:pass@avatars.githubusercontent.com/u/1",
			"https://\u0430vatars.githubusercontent.com/u/1",
			"https://xn--vatars-3ve.githubusercontent.com/u/1",
			"https://avatars.githubusercontent.com:443/u/1",
			"https://avatars.githubusercontent.com:/u/1"})
	void 호스트를_바꾸려는_주소는_쓰지_않는다(String url) {
		assertThat(MemberService.toProfileImageUrl(url)).isNull();
	}

	// 경로의 퍼센트 인코딩·/../는 호스트가 그대로라 허용한다
	@ParameterizedTest
	@ValueSource(strings = {
			"https://avatars.githubusercontent.com/u/1%2F..%2Fevil",
			"https://avatars.githubusercontent.com/u/%61%62?v=4",
			"https://avatars.githubusercontent.com/../u/1",
			"https://avatars.githubusercontent.com/u/../../evil.com/x"})
	void 경로만_바꾼_GitHub_주소는_그대로_쓴다(String url) {
		assertThat(MemberService.toProfileImageUrl(url)).isEqualTo(url);
	}

	// ASCII 0x21~0x7E 밖의 문자는 거부한다 (U+202E 방향 바꿈, 한글, 전각 문자, NBSP, U+0085, 폭 없는 공백)
	@ParameterizedTest
	@ValueSource(strings = {
			"https://avatars.githubusercontent.com/u/1\u202Egnp.exe",
			"https://avatars.githubusercontent.com/u/\uD55C\uAE00",
			"https://avatars.githubusercontent.com/u/\uFF11",
			"https://avatars.githubusercontent.com/u/1\u00A0x",
			"https://avatars.githubusercontent.com/u/1\u0085",
			"https://avatars.githubusercontent.com/u/1?v=\u200B4"})
	void ASCII_밖의_문자가_있으면_쓰지_않는다(String url) {
		assertThat(MemberService.toProfileImageUrl(url)).isNull();
	}

	@Test
	void 비ASCII_문자로_512자를_넘기면_쓰지_않는다() {
		String url = PREFIX + "u/" + "\u202E".repeat(513 - PREFIX.length() - 2);

		assertThat(url).hasSize(513);
		assertThat(MemberService.toProfileImageUrl(url)).isNull();
	}

}
