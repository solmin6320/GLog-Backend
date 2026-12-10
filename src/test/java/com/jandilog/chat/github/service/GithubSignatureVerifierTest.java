package com.jandilog.chat.github.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

// 웹훅 서명 검증: 위조·누락·다른 비밀값·형식 오류
class GithubSignatureVerifierTest {

	private static final String SECRET = "a".repeat(64);
	private static final byte[] BODY = "{\"zen\":\"hi\"}".getBytes(StandardCharsets.UTF_8);

	@Test
	void 같은_비밀값으로_만든_서명은_통과한다() {
		String header = "sha256=" + GithubSignatureVerifier.sign(SECRET, BODY);

		assertThat(GithubSignatureVerifier.verify(SECRET, BODY, header)).isTrue();
	}

	@Test
	void GitHub_문서의_예시_서명과_같다() {
		// docs.github.com webhooks 서명 검증 예시 값
		String sign = GithubSignatureVerifier.sign("It's a Secret to Everybody",
				"Hello, World!".getBytes(StandardCharsets.UTF_8));

		assertThat(sign).isEqualTo("757107ea0eb2509fc211221cce984b8a37570b6d7586c22c46f4379c8b043e17");
	}

	@Test
	void 소문자_접두사와_소문자_16진수_64자만_받는다() {
		String hex = GithubSignatureVerifier.sign(SECRET, BODY);

		assertThat(GithubSignatureVerifier.verify(SECRET, BODY, "sha256=" + hex)).isTrue();
		assertThat(GithubSignatureVerifier.verify(SECRET, BODY, "SHA256=" + hex)).isFalse();
		assertThat(GithubSignatureVerifier.verify(SECRET, BODY, "sha256=" + hex.toUpperCase())).isFalse();
		assertThat(GithubSignatureVerifier.verify(SECRET, BODY, " sha256=" + hex)).isFalse();
		assertThat(GithubSignatureVerifier.verify(SECRET, BODY, "sha256=" + hex + " ")).isFalse();
		assertThat(GithubSignatureVerifier.verify(SECRET, BODY, "sha256=" + hex + "0")).isFalse();
	}

	@Test
	void 다른_비밀값으로_만든_서명은_거부한다() {
		String header = "sha256=" + GithubSignatureVerifier.sign("b".repeat(64), BODY);

		assertThat(GithubSignatureVerifier.verify(SECRET, BODY, header)).isFalse();
	}

	@Test
	void 본문이_바뀌면_거부한다() {
		String header = "sha256=" + GithubSignatureVerifier.sign(SECRET, BODY);
		byte[] forged = "{\"zen\":\"bye\"}".getBytes(StandardCharsets.UTF_8);

		assertThat(GithubSignatureVerifier.verify(SECRET, forged, header)).isFalse();
	}

	@Test
	void 서명_헤더가_없거나_비면_거부한다() {
		assertThat(GithubSignatureVerifier.verify(SECRET, BODY, null)).isFalse();
		assertThat(GithubSignatureVerifier.verify(SECRET, BODY, "")).isFalse();
		assertThat(GithubSignatureVerifier.verify(SECRET, BODY, "sha256=")).isFalse();
	}

	@Test
	void 형식이_틀린_서명은_거부한다() {
		String hex = GithubSignatureVerifier.sign(SECRET, BODY);

		// sha1 헤더 형식, 접두어 없음, 길이 다름, 16진수 아님
		assertThat(GithubSignatureVerifier.verify(SECRET, BODY, "sha1=" + hex)).isFalse();
		assertThat(GithubSignatureVerifier.verify(SECRET, BODY, hex)).isFalse();
		assertThat(GithubSignatureVerifier.verify(SECRET, BODY, "sha256=" + hex.substring(1))).isFalse();
		assertThat(GithubSignatureVerifier.verify(SECRET, BODY, "sha256=" + "z".repeat(64))).isFalse();
	}

	@Test
	void 비밀값이_없으면_거부한다() {
		String header = "sha256=" + GithubSignatureVerifier.sign(SECRET, BODY);

		assertThat(GithubSignatureVerifier.verify(null, BODY, header)).isFalse();
		assertThat(GithubSignatureVerifier.verify("", BODY, header)).isFalse();
	}

}
