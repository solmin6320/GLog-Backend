package com.jandilog.member;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.catalina.Context;
import org.apache.catalina.Manager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.embedded.tomcat.TomcatWebServer;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.util.UriComponentsBuilder;

import com.jandilog.common.security.EncryptedCookieAuthorizationRequestRepository;
import com.jandilog.testsupport.auth.AuthIntegrationTest;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

// 비로그인 OAuth 시작 요청이 서버 세션을 만들지 않는다 (S2-02). 없는 registrationId는 404 (S1-04)
// 가짜 GitHub 서버를 두고 실제 필터 체인으로 시작 → 콜백 → 코드 교환까지 PKCE가 이어지는지 본다
@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = "jandilog.auth.require-code-verifier=true")
class OAuthStartWithoutSessionIntegrationTest extends AuthIntegrationTest {

	private static final String TOKEN_PREFIX = "gho_test_";
	private static final HttpServer GITHUB = startFakeGithub();
	private static final String VERIFIER = "dBjftJeZ4CVP-mJ92K27uhbUJU1p1r_wW1gFWFOEjXk";
	private static final String CHALLENGE = "ngF5GsXcbwljx6u133FFr3Xht9xooA_DuaX_3QwODtc";
	private static final String EXCHANGE = """
			mutation($code: String!, $verifier: String) {
			  exchangeAuthCode(code: $code, codeVerifier: $verifier) { accessToken me { githubLogin } }
			}
			""";

	private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

	@LocalServerPort
	private int serverPort;
	@Autowired
	private ServletWebServerApplicationContext webContext;

	@DynamicPropertySource
	static void fakeGithubEndpoints(DynamicPropertyRegistry registry) {
		String base = "http://localhost:" + GITHUB.getAddress().getPort();
		registry.add("spring.security.oauth2.client.provider.github.authorization-uri", () -> base + "/login/oauth/authorize");
		registry.add("spring.security.oauth2.client.provider.github.token-uri", () -> base + "/login/oauth/access_token");
		registry.add("spring.security.oauth2.client.provider.github.user-info-uri", () -> base + "/user");
	}

	@AfterAll
	static void stopFakeGithub() {
		GITHUB.stop(0);
	}

	// code 파라미터에 GitHub 숫자 id를 실어 토큰·사용자 정보 응답에 그대로 쓴다
	private static HttpServer startFakeGithub() {
		try {
			HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
			server.createContext("/login/oauth/access_token", exchange -> {
				String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
				String code = body.replaceAll(".*(?:^|&)code=([^&]*).*", "$1");
				respondJson(exchange, "{\"access_token\":\"" + TOKEN_PREFIX + code
						+ "\",\"token_type\":\"bearer\",\"scope\":\"read:user\"}");
			});
			server.createContext("/user", exchange -> {
				String id = exchange.getRequestHeaders().getFirst("Authorization").substring(("Bearer " + TOKEN_PREFIX).length());
				respondJson(exchange, "{\"id\":" + id + ",\"login\":\"cookie-flow-" + id + "\",\"name\":\"쿠키\"}");
			});
			server.start();
			return server;
		} catch (IOException e) {
			throw new IllegalStateException(e);
		}
	}

	private static void respondJson(HttpExchange exchange, String json) throws IOException {
		byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().set("Content-Type", "application/json");
		exchange.sendResponseHeaders(200, bytes.length);
		exchange.getResponseBody().write(bytes);
		exchange.close();
	}

	private Manager sessionManager() {
		TomcatWebServer server = (TomcatWebServer) webContext.getWebServer();
		return ((Context) server.getTomcat().getHost().findChildren()[0]).getManager();
	}

	private HttpResponse<String> send(String method, String path, String cookie) throws Exception {
		HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + serverPort + path))
				.method(method, HttpRequest.BodyPublishers.noBody());
		if (cookie != null) {
			builder.header("Cookie", cookie);
		}
		return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
	}

	private static String cookiePair(HttpResponse<?> response) {
		return response.headers().allValues("Set-Cookie").stream()
				.filter(c -> c.startsWith(EncryptedCookieAuthorizationRequestRepository.COOKIE_NAME + "="))
				.findFirst().orElseThrow().split(";")[0];
	}

	private static String stateOf(HttpResponse<?> start) {
		URI authorize = URI.create(start.headers().firstValue("Location").orElseThrow());
		return UriComponentsBuilder.fromUri(authorize).build().getQueryParams().getFirst("state");
	}

	private static String queryParam(String location, String name) {
		return UriComponentsBuilder.fromUriString(location).build().getQueryParams().getFirst(name);
	}

	@Test
	void 비로그인_시작_요청을_반복해도_세션이_생기지_않는다() throws Exception {
		Manager manager = sessionManager();
		long createdBefore = manager.getSessionCounter();

		for (int i = 0; i < 50; i++) {
			HttpResponse<String> start = send("GET", "/oauth2/authorization/github", null);
			assertThat(start.statusCode()).isEqualTo(302);
			assertThat(start.headers().allValues("Set-Cookie")).noneMatch(c -> c.startsWith("JSESSIONID="));
		}

		assertThat(manager.getSessionCounter()).isEqualTo(createdBefore);
	}

	@Test
	void POST로_시작_콜백_경로를_불러도_세션이_생기지_않는다() throws Exception {
		Manager manager = sessionManager();
		long createdBefore = manager.getSessionCounter();

		for (String path : new String[] {"/oauth2/authorization/github", "/login/oauth2/code/github", "/oauth2/x"}) {
			HttpResponse<String> response = send("POST", path, null);
			assertThat(response.headers().allValues("Set-Cookie")).noneMatch(c -> c.startsWith("JSESSIONID="));
		}

		assertThat(manager.getSessionCounter()).isEqualTo(createdBefore);
	}

	@Test
	void 없는_registrationId로_시작하면_404이고_스택_로그를_남기지_않는다(CapturedOutput output) throws Exception {
		HttpResponse<String> response = send("GET", "/oauth2/authorization/google", null);

		assertThat(response.statusCode()).isEqualTo(404);
		assertThat(response.headers().allValues("Set-Cookie")).isEmpty();
		assertThat(output.getAll()).doesNotContain("InvalidClientRegistrationIdException");
	}

	@Test
	void code_challenge를_실은_로그인이_쿠키로_콜백까지_이어져_자기_verifier로만_교환된다() throws Exception {
		long githubId = members.nextGithubId();
		HttpResponse<String> start = send("GET", "/oauth2/authorization/github?client=web&code_challenge=" + CHALLENGE, null);
		assertThat(start.statusCode()).isEqualTo(302);

		HttpResponse<String> callback = send("GET",
				"/login/oauth2/code/github?code=" + githubId + "&state=" + stateOf(start), cookiePair(start));

		assertThat(callback.statusCode()).isEqualTo(302);
		String location = callback.headers().firstValue("Location").orElseThrow();
		assertThat(location).startsWith(authProperties.webBaseUrl() + "/auth/callback?code=");
		// 콜백 응답은 인증 요청 쿠키를 지운다
		assertThat(callback.headers().allValues("Set-Cookie"))
				.anyMatch(c -> c.startsWith(EncryptedCookieAuthorizationRequestRepository.COOKIE_NAME + "=;")
						&& c.contains("Max-Age=0"));

		String code = queryParam(location, "code");
		Map<String, Object> wrong = new HashMap<>();
		wrong.put("code", code);
		wrong.put("verifier", "x".repeat(43));
		assertThat(graphQl.post(null, EXCHANGE, wrong).errorCode()).isEqualTo("AUTH_CODE_INVALID");

		// 틀린 verifier로 코드가 소모되므로 다시 로그인해 자기 verifier로 교환한다
		HttpResponse<String> again = send("GET", "/oauth2/authorization/github?client=web&code_challenge=" + CHALLENGE, null);
		HttpResponse<String> againCallback = send("GET",
				"/login/oauth2/code/github?code=" + githubId + "&state=" + stateOf(again), cookiePair(again));
		Map<String, Object> right = new HashMap<>();
		right.put("code", queryParam(againCallback.headers().firstValue("Location").orElseThrow(), "code"));
		right.put("verifier", VERIFIER);
		GraphQlResponse exchanged = graphQl.post(null, EXCHANGE, right);
		assertThat(exchanged.hasErrors()).isFalse();
		assertThat(exchanged.data().path("exchangeAuthCode").path("me").path("githubLogin").asText())
				.isEqualTo("cookie-flow-" + githubId);
	}

	@Test
	void 앱으로_시작한_로그인은_쿠키로_콜백까지_이어져_딥링크로_돌아간다() throws Exception {
		long githubId = members.nextGithubId();
		HttpResponse<String> start = send("GET", "/oauth2/authorization/github?client=app&code_challenge=" + CHALLENGE, null);

		HttpResponse<String> callback = send("GET",
				"/login/oauth2/code/github?code=" + githubId + "&state=" + stateOf(start), cookiePair(start));

		assertThat(callback.headers().firstValue("Location").orElseThrow()).startsWith(authProperties.appDeepLink());
	}

	@Test
	void 쿠키_없이_또는_다른_로그인의_state로_콜백하면_실패로_돌려보낸다() throws Exception {
		long githubId = members.nextGithubId();
		HttpResponse<String> mine = send("GET", "/oauth2/authorization/github?client=web", null);
		HttpResponse<String> other = send("GET", "/oauth2/authorization/github?client=web", null);

		HttpResponse<String> noCookie = send("GET",
				"/login/oauth2/code/github?code=" + githubId + "&state=" + stateOf(mine), null);
		HttpResponse<String> otherState = send("GET",
				"/login/oauth2/code/github?code=" + githubId + "&state=" + stateOf(other), cookiePair(mine));

		for (HttpResponse<String> response : List.of(noCookie, otherState)) {
			assertThat(response.statusCode()).isEqualTo(302);
			assertThat(queryParam(response.headers().firstValue("Location").orElseThrow(), "error")).isEqualTo("failed");
		}
		assertThat(members.findByGithubId(githubId)).isEmpty();
	}

}
