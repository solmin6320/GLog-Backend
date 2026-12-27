package com.jandilog.common.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.apache.coyote.http11.AbstractHttp11Protocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;

import tools.jackson.databind.JsonNode;
import com.jandilog.common.pagination.CursorCodec;
import com.jandilog.testsupport.auth.AuthIntegrationTest;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;

// 실전 공격 재현: /graphql 본문 상한(S2-04), 끊긴 요청 로그(S2-07), 날짜 극값(S1-02)
@ExtendWith(OutputCaptureExtension.class)
class RequestHardeningIntegrationTest extends AuthIntegrationTest {

	@LocalServerPort
	private int serverPort;
	@Autowired
	private ServletWebServerApplicationContext webContext;

	private HttpResponse<String> postRaw(String bearer, String body) throws Exception {
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + serverPort + "/graphql"))
				.header("Content-Type", "application/json")
				.header("Authorization", "Bearer " + bearer)
				.POST(HttpRequest.BodyPublishers.ofString(body))
				.build();
		return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
	}

	// 본문 길이만 알리는 머리말을 보내고 응답 전체를 읽는다. 서버는 길이만 보고 거부한 뒤 바로 연결을 닫아서,
	// 본문까지 보내면 응답을 읽기 전에 연결이 끊길 수 있다
	private String postHeadersOnly(String path, int contentLength) throws Exception {
		try (Socket socket = new Socket("localhost", serverPort)) {
			socket.setSoTimeout(30_000);
			OutputStream out = socket.getOutputStream();
			out.write(("POST " + path + " HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\n"
					+ "Content-Length: " + contentLength + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
			out.flush();
			socket.shutdownOutput();
			return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	private void assertTooLargeRejected(String response) {
		assertThat(response).startsWith("HTTP/1.1 400");
		// 머리말과 청크 길이를 뺀 JSON 본문
		String json = response.substring(response.indexOf('{'), response.lastIndexOf('}') + 1);
		assertThat(errorCode(json)).isEqualTo("INVALID_INPUT");
	}

	private String errorCode(String json) {
		JsonNode errors = objectMapper.readTree(json).path("errors");
		return errors.path(0).path("extensions").path("code").asString(null);
	}

	private static String paddedQuery(int paddingLength) {
		// 쓰지 않는 extensions 값으로 본문 크기만 키운다
		return "{\"query\":\"{ me { id } }\",\"extensions\":{\"p\":\"" + "x".repeat(paddingLength) + "\"}}";
	}

	@Test
	void 비로그인_1MB_초과_본문은_인증_전에_INVALID_INPUT으로_거부한다() throws Exception {
		assertTooLargeRejected(postHeadersOnly("/graphql", 1024 * 1024 + 1));
	}

	// 보안 1 회귀: 디코딩 전 경로로 비교하던 필터를 /%67raphql로 건너뛰었다
	@Test
	void 인코딩한_경로로_보낸_1MB_초과_본문도_거부한다() throws Exception {
		assertTooLargeRejected(postHeadersOnly("/%67raphql", 2 * 1024 * 1024));
	}

	@Test
	void 상한_1MB_이하_본문은_그대로_처리한다() throws Exception {
		String bearer = bearerFor(members.active());

		HttpResponse<String> response = postRaw(bearer, paddedQuery(900 * 1024));

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(errorCode(response.body())).isNull();
		assertThat(objectMapper.readTree(response.body()).path("data").path("me").path("id").asString()).isNotEmpty();
	}

	private HttpResponse<String> postAs(String contentType, String accept, byte[] body) throws Exception {
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + serverPort + "/graphql"))
				.header("Content-Type", contentType)
				.header("Accept", accept)
				.POST(HttpRequest.BodyPublishers.ofByteArray(body))
				.build();
		return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
	}

	private static String withoutTimestamp(HttpResponse<String> response) {
		return response.body().replaceAll("\"timestamp\":\"[^\"]*\"", "");
	}

	// 보안 1 발견 6: 본문이 JSON null이면 Spring GraphQL 안에서 NullPointerException이 나 500과 스택 로그가 남았다.
	// application/graphql도 JSON으로 읽어 빈 본문과 같은 400이다(Boot 4). 다른 Content-Type은 정상 요청도 415라 넣지 않는다
	@ParameterizedTest
	@CsvSource({ "application/json, application/json, 400", "application/json, application/graphql-response+json, 400",
			"application/json, text/event-stream, 400", "application/graphql, application/json, 400",
			"application/graphql, text/event-stream, 400" })
	void null_본문은_빈_본문과_같은_응답이고_스택_로그를_남기지_않는다(String contentType, String accept, int status,
			CapturedOutput output) throws Exception {
		HttpResponse<String> empty = postAs(contentType, accept, new byte[0]);

		for (String body : List.of("null", " \r\n\tnull \n", "null {}")) {
			HttpResponse<String> response = postAs(contentType, accept, body.getBytes(StandardCharsets.UTF_8));

			assertThat(response.statusCode()).as(body).isEqualTo(status);
			assertThat(withoutTimestamp(response)).as(body).isEqualTo(withoutTimestamp(empty));
			assertThat(response.headers().firstValue("Content-Type")).as(body)
					.isEqualTo(empty.headers().firstValue("Content-Type"));
		}
		assertThat(empty.statusCode()).isEqualTo(status);
		assertThat(output.getAll()).doesNotContain("NullPointerException").doesNotContain("Servlet.service()");
	}

	@Test
	void 본문을_덜_보내고_끊은_요청은_스택_로그를_남기지_않는다(CapturedOutput output) throws Exception {
		for (int i = 0; i < 6; i++) {
			try (Socket socket = new Socket("localhost", serverPort)) {
				OutputStream out = socket.getOutputStream();
				String path = i % 2 == 0 ? "/graphql" : "/%67raphql";
				out.write(("POST " + path + " HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\n"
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

	// 보안 1 회귀(S2-03): 5초마다 1바이트씩 보내는 본문은 마감에 걸려 400을 받은 뒤에도 Tomcat이 남은 본문을 버리며 읽어
	// 스레드를 붙잡았다. 이제 거부 응답 뒤 연결이 곧 닫혀야 한다
	@Test
	void 느린_본문은_마감_뒤_400을_받고_연결이_곧_닫힌다() throws Exception {
		try (Socket socket = new Socket("localhost", serverPort)) {
			socket.setSoTimeout(30_000);
			OutputStream out = socket.getOutputStream();
			out.write(("POST /graphql HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\n"
					+ "Content-Length: 100000\r\n\r\n{").getBytes(StandardCharsets.US_ASCII));
			out.flush();
			long started = System.nanoTime();
			Thread trickle = new Thread(() -> {
				try {
					while (!Thread.currentThread().isInterrupted()) {
						Thread.sleep(2_000);
						out.write(' ');
						out.flush();
					}
				} catch (Exception e) {
					// 서버가 닫으면 끝난다
				}
			});
			trickle.setDaemon(true);
			trickle.start();

			byte[] all = socket.getInputStream().readAllBytes();
			long elapsedSeconds = Duration.ofNanos(System.nanoTime() - started).toSeconds();
			trickle.interrupt();

			assertThat(new String(all, StandardCharsets.UTF_8)).startsWith("HTTP/1.1 400");
			// 마감 10초 + 읽기 간격 2초 + 여유. 남은 본문을 버리며 읽으면 100,000바이트를 다 보낼 때까지 닫히지 않는다
			assertThat(elapsedSeconds).isLessThan(20);
		}
	}

	// application.yml 값이 실제 커넥터에 들어갔는지 본다(0은 Spring Boot가 적용하지 않는다)
	@Test
	void Tomcat_커넥터에_연결_대기_10초와_남은_본문_1바이트가_적용된다() {
		TomcatWebServer server = (TomcatWebServer) webContext.getWebServer();
		AbstractHttp11Protocol<?> protocol = (AbstractHttp11Protocol<?>) server.getTomcat().getConnector().getProtocolHandler();

		assertThat(protocol.getConnectionTimeout()).isEqualTo(10_000);
		assertThat(protocol.getMaxSwallowSize()).isEqualTo(1);
	}

}
