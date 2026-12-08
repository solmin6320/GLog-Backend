package com.jandilog.common.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;

import com.fasterxml.jackson.databind.JsonNode;
import com.jandilog.common.pagination.CursorCodec;
import com.jandilog.testsupport.auth.AuthIntegrationTest;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;

// 실전 공격 재현: /graphql 본문 상한(S2-04), 끊긴 요청 로그(S2-07), 날짜 극값(S1-02)
@ExtendWith(OutputCaptureExtension.class)
class RequestHardeningIntegrationTest extends AuthIntegrationTest {

	@LocalServerPort
	private int serverPort;

	private HttpResponse<String> postRaw(String bearer, String body) throws Exception {
		HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + serverPort + "/graphql"))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(body));
		if (bearer != null) {
			builder.header("Authorization", "Bearer " + bearer);
		}
		return HttpClient.newHttpClient().send(builder.build(), HttpResponse.BodyHandlers.ofString());
	}

	private String errorCode(HttpResponse<String> response) throws Exception {
		JsonNode errors = objectMapper.readTree(response.body()).path("errors");
		return errors.path(0).path("extensions").path("code").asText(null);
	}

	private static String paddedQuery(int paddingLength) {
		// 쓰지 않는 extensions 값으로 본문 크기만 키운다
		return "{\"query\":\"{ me { id } }\",\"extensions\":{\"p\":\"" + "x".repeat(paddingLength) + "\"}}";
	}

	@Test
	void 비로그인_1MB_초과_본문은_인증_전에_INVALID_INPUT으로_거부한다() throws Exception {
		HttpResponse<String> response = postRaw(null, paddedQuery(1024 * 1024 + 10));

		assertThat(response.statusCode()).isEqualTo(400);
		assertThat(errorCode(response)).isEqualTo("INVALID_INPUT");
	}

	@Test
	void 상한_1MB_이하_본문은_그대로_처리한다() throws Exception {
		String bearer = bearerFor(members.active());

		HttpResponse<String> response = postRaw(bearer, paddedQuery(900 * 1024));

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(errorCode(response)).isNull();
		assertThat(objectMapper.readTree(response.body()).path("data").path("me").path("id").asText()).isNotEmpty();
	}

	@Test
	void 본문을_덜_보내고_끊은_요청은_스택_로그를_남기지_않는다(CapturedOutput output) throws Exception {
		for (int i = 0; i < 5; i++) {
			try (Socket socket = new Socket("localhost", serverPort)) {
				OutputStream out = socket.getOutputStream();
				out.write(("POST /graphql HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\n"
						+ "Content-Length: 100\r\n\r\n{\"q").getBytes(StandardCharsets.US_ASCII));
				out.flush();
				Thread.sleep(100);
			}
		}
		Thread.sleep(1000);

		assertThat(output.getAll()).doesNotContain("ServerWebInputException")
				.doesNotContain("Cannot call sendError()").doesNotContain("ClientAbortException");
	}

	// 월요일이라 형식 검사를 통과하던 값과 날짜 커서 극값 (sec1/12-dates.mjs)
	@ParameterizedTest
	@ValueSource(strings = { "-999999999-01-01", "+999999999-12-31", "1999-12-31", "2101-01-01" })
	void 날짜_커서_극값은_INVALID_INPUT이다(String date) {
		String bearer = bearerFor(members.active());
		String cursor = CursorCodec.encode(date);

		for (String query : new String[] {
				"query($c: String) { myJudgmentHistory(after: $c) { nextCursor } }",
				"query($c: String) { myWarningHistory(after: $c) { onHold } }"}) {
			GraphQlResponse response = graphQl.post(bearer, query, Map.of("c", cursor));
			assertThat(response.errorCode()).as(query).isEqualTo("INVALID_INPUT");
		}
	}

	@ParameterizedTest
	@ValueSource(strings = { "+6000000-01-03", "+999999999-01-04", "1999-12-27" })
	void 월요일인_weekStart_극값은_INVALID_INPUT이다(String weekStart, CapturedOutput output) {
		String admin = bearerFor(members.admin());

		GraphQlResponse preview = graphQl.post(admin,
				"query($w: String!) { previewExemptionPeriod(weekStart: $w) { weekStart } }", Map.of("w", weekStart));
		GraphQlResponse activity = graphQl.post(admin,
				"query($w: String) { myWeeklyActivity(weekStart: $w) { weekStart } }", Map.of("w", weekStart));

		assertThat(preview.errorCode()).isEqualTo("INVALID_INPUT");
		assertThat(activity.errorCode()).isEqualTo("INVALID_INPUT");
		assertThat(output.getAll()).doesNotContain("date out of range").doesNotContain("PSQLException");
	}

}
