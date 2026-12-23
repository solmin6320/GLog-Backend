package com.jandilog.member;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import com.jandilog.common.security.LoginClient;
import com.jandilog.common.security.OAuthLoginSuccessHandler;
import com.jandilog.testsupport.auth.AuthIntegrationTest;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;
import com.jandilog.testsupport.auth.OAuthLoginDriver;
import com.jandilog.testsupport.auth.OAuthLoginDriver.LoginResult;

// 일회용 코드를 로그인을 시작한 브라우저·앱에 묶는다. 운영 기본값(검증 켬)으로 실제 HTTP /graphql을 부른다
@TestPropertySource(properties = "jandilog.auth.require-code-verifier=true")
class LoginCodeBindingIntegrationTest extends AuthIntegrationTest {

	private static final String EXCHANGE = """
			mutation($code: String!, $verifier: String) {
			  exchangeAuthCode(code: $code, codeVerifier: $verifier) { accessToken me { githubLogin } }
			}
			""";
	// 공격자·피해자 각자의 브라우저가 만든 verifier와 base64url(SHA-256) 값
	private static final String ATTACKER_VERIFIER = "dBjftJeZ4CVP-mJ92K27uhbUJU1p1r_wW1gFWFOEjXk";
	private static final String ATTACKER_CHALLENGE = "ngF5GsXcbwljx6u133FFr3Xht9xooA_DuaX_3QwODtc";
	private static final String VICTIM_VERIFIER = "x".repeat(43);

	@Autowired
	private OAuthLoginSuccessHandler successHandler;

	private OAuthLoginDriver driver;

	@BeforeEach
	void setUpDriver() {
		driver = new OAuthLoginDriver(successHandler);
	}

	private long githubId() {
		return members.nextGithubId();
	}

	private GraphQlResponse exchange(String code, String verifier) {
		Map<String, Object> variables = new HashMap<>();
		variables.put("code", code);
		variables.put("verifier", verifier);
		return graphQl.post(null, EXCHANGE, variables);
	}

	private void assertRejected(GraphQlResponse response) {
		assertThat(response.errorCode()).isEqualTo("AUTH_CODE_INVALID");
		assertThat(response.rawBody()).doesNotContain("accessToken\":\"");
	}

	@Test
	void 로그인을_시작한_쪽은_자기_verifier로_토큰을_받는다() {
		LoginResult login = driver.loginWithChallenge(githubId(), "binding-owner", "주인", LoginClient.WEB,
				ATTACKER_CHALLENGE);

		GraphQlResponse response = exchange(login.code(), ATTACKER_VERIFIER);

		assertThat(response.hasErrors()).isFalse();
		assertThat(response.data().path("exchangeAuthCode").path("me").path("githubLogin").asString())
				.isEqualTo("binding-owner");
	}

	@Test
	void 앱도_같은_방식으로_묶인다() {
		LoginResult login = driver.loginWithChallenge(githubId(), "binding-app", "앱", LoginClient.APP,
				ATTACKER_CHALLENGE);

		assertThat(login.location()).startsWith(authProperties.appDeepLink());
		assertThat(exchange(login.code(), ATTACKER_VERIFIER).hasErrors()).isFalse();
	}

	@Test
	void 공격자가_보낸_코드_링크를_피해자_브라우저가_열어도_토큰이_나오지_않는다() {
		// 공격자는 자기 브라우저에서 로그인을 시작해 코드를 받고, 그 코드를 피해자에게 보낸다
		LoginResult attacker = driver.loginWithChallenge(githubId(), "binding-attacker", "공격자", LoginClient.WEB,
				ATTACKER_CHALLENGE);

		// 피해자 브라우저는 자기 verifier만 가지고 있다
		assertRejected(exchange(attacker.code(), VICTIM_VERIFIER));
		// verifier 없이 보내도 안 된다
		LoginResult again = driver.loginWithChallenge(githubId(), "binding-attacker2", "공격자", LoginClient.WEB,
				ATTACKER_CHALLENGE);
		assertRejected(exchange(again.code(), null));
	}

	@Test
	void 검증에_실패한_코드는_사라져서_맞는_verifier로도_다시_바꿀_수_없다() {
		LoginResult login = driver.loginWithChallenge(githubId(), "binding-burn", "소진", LoginClient.WEB,
				ATTACKER_CHALLENGE);

		assertRejected(exchange(login.code(), VICTIM_VERIFIER));
		assertRejected(exchange(login.code(), ATTACKER_VERIFIER));
		assertThat(redis.hasKey("authcode:" + login.code())).isFalse();
	}

	@Test
	void code_challenge_없이_시작한_로그인의_코드는_거부한다() {
		LoginResult login = driver.login(githubId(), "binding-legacy", "옛 방식");

		assertRejected(exchange(login.code(), null));
	}

	@Test
	void 묶인_코드의_Redis_값은_회원_id와_challenge다() {
		LoginResult login = driver.loginWithChallenge(githubId(), "binding-redis", "값", LoginClient.WEB,
				ATTACKER_CHALLENGE);

		assertThat(redis.opsForValue().get("authcode:" + login.code())).endsWith(":" + ATTACKER_CHALLENGE);
	}

}
