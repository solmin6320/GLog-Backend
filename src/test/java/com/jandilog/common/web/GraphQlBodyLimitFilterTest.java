package com.jandilog.common.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.EOFException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jandilog.common.security.SecurityErrorResponder;

import jakarta.servlet.ServletInputStream;

// /graphql 본문 상한 1MB(S2-04), 본문 읽기 마감 10초(S2-03), 끊긴 요청 조용히 처리(S2-07)
@ExtendWith(OutputCaptureExtension.class)
class GraphQlBodyLimitFilterTest {

	private static final ObjectMapper JSON = new ObjectMapper();

	private final GraphQlBodyLimitFilter filter = filterWith(Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));

	private static GraphQlBodyLimitFilter filterWith(Clock clock) {
		return new GraphQlBodyLimitFilter(new SecurityErrorResponder(JSON), clock);
	}

	private static MockHttpServletRequest post(byte[] body) {
		MockHttpServletRequest request = new MockHttpServletRequest("POST", "/graphql");
		request.setContentType("application/json");
		request.setContent(body);
		return request;
	}

	private static void assertInvalidInput(MockHttpServletResponse response) throws Exception {
		assertThat(response.getStatus()).isEqualTo(400);
		assertThat(response.getHeader("Connection")).isEqualTo("close");
		JsonNode error = JSON.readTree(response.getContentAsString(StandardCharsets.UTF_8)).path("errors").path(0);
		assertThat(error.path("extensions").path("code").asText()).isEqualTo("INVALID_INPUT");
	}

	// millis()를 부를 때마다 step만큼 흐르는 시계
	private static Clock steppingClock(long stepMillis) {
		return new Clock() {
			private long now;

			@Override
			public long millis() {
				long current = now;
				now += stepMillis;
				return current;
			}

			@Override
			public Instant instant() {
				return Instant.ofEpochMilli(millis());
			}

			@Override
			public ZoneId getZone() {
				return ZoneOffset.UTC;
			}

			@Override
			public Clock withZone(ZoneId zone) {
				return this;
			}
		};
	}

	@Test
	void 상한_이하_본문은_그대로_다음_단계로_넘긴다() throws Exception {
		byte[] body = "{\"query\":\"{ me { id } }\"}".getBytes(StandardCharsets.UTF_8);
		MockFilterChain chain = new MockFilterChain();

		filter.doFilter(post(body), new MockHttpServletResponse(), chain);

		assertThat(chain.getRequest()).isNotNull();
		assertThat(chain.getRequest().getInputStream().readAllBytes()).isEqualTo(body);
		assertThat(chain.getRequest().getContentLength()).isEqualTo(body.length);
	}

	@ParameterizedTest
	@ValueSource(strings = { "null", " \r\n\tnull \n", "null {}", "\uFEFFnull" })
	void JSON_null_본문은_빈_본문으로_바꿔_넘긴다(String body) throws Exception {
		for (Charset charset : List.of(StandardCharsets.UTF_8, StandardCharsets.UTF_16LE, StandardCharsets.UTF_16BE)) {
			MockFilterChain chain = new MockFilterChain();

			filter.doFilter(post(body.getBytes(charset)), new MockHttpServletResponse(), chain);

			assertThat(chain.getRequest()).as(charset.name()).isNotNull();
			assertThat(chain.getRequest().getInputStream().readAllBytes()).as(charset.name()).isEmpty();
			assertThat(chain.getRequest().getContentLength()).as(charset.name()).isZero();
		}
	}

	@ParameterizedTest
	@ValueSource(strings = { "", "   ", "nul", "[null]", "\"null\"", "{\"query\":null}", "{\"query\":\"{ me { id } }\",\"variables\":null}" })
	void null로_시작하지_않는_본문은_바꾸지_않는다(String body) throws Exception {
		byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
		MockFilterChain chain = new MockFilterChain();

		filter.doFilter(post(bytes), new MockHttpServletResponse(), chain);

		assertThat(chain.getRequest().getInputStream().readAllBytes()).isEqualTo(bytes);
	}

	@Test
	void 정확히_1MB_본문은_통과한다() throws Exception {
		MockFilterChain chain = new MockFilterChain();

		filter.doFilter(post(new byte[GraphQlBodyLimitFilter.MAX_BODY_BYTES]), new MockHttpServletResponse(), chain);

		assertThat(chain.getRequest()).isNotNull();
	}

	@Test
	void Content_Length가_1MB를_넘으면_본문을_읽지_않고_INVALID_INPUT이다() throws Exception {
		MockHttpServletRequest request = new MockHttpServletRequest("POST", "/graphql") {
			@Override
			public long getContentLengthLong() {
				return 19L * 1024 * 1024;
			}

			@Override
			public ServletInputStream getInputStream() {
				throw new AssertionError("본문을 읽으면 안 된다");
			}
		};
		MockHttpServletResponse response = new MockHttpServletResponse();
		MockFilterChain chain = new MockFilterChain();

		filter.doFilter(request, response, chain);

		assertThat(chain.getRequest()).isNull();
		assertInvalidInput(response);
	}

	@Test
	void 길이를_밝히지_않은_본문도_1MB를_넘으면_INVALID_INPUT이다() throws Exception {
		MockHttpServletRequest request = post(new byte[GraphQlBodyLimitFilter.MAX_BODY_BYTES + 1]);
		request.removeHeader("Content-Length");
		MockHttpServletRequest chunked = new MockHttpServletRequest("POST", "/graphql") {
			@Override
			public long getContentLengthLong() {
				return -1;
			}

			@Override
			public ServletInputStream getInputStream() {
				return request.getInputStream();
			}
		};
		MockHttpServletResponse response = new MockHttpServletResponse();
		MockFilterChain chain = new MockFilterChain();

		filter.doFilter(chunked, response, chain);

		assertThat(chain.getRequest()).isNull();
		assertInvalidInput(response);
	}

	@Test
	void 본문을_10초_안에_다_보내지_않으면_끊는다() throws Exception {
		// 읽기 사이마다 6초씩 흐른다. 20,000바이트는 세 번에 나눠 읽혀 두 번째 읽기 뒤 마감을 넘는다
		GraphQlBodyLimitFilter slow = filterWith(steppingClock(6_000));
		MockHttpServletResponse response = new MockHttpServletResponse();
		MockFilterChain chain = new MockFilterChain();

		slow.doFilter(post(new byte[20_000]), response, chain);

		assertThat(chain.getRequest()).isNull();
		assertInvalidInput(response);
	}

	@Test
	void 본문_도중_끊긴_요청은_다음_단계로_넘기지_않고_스택_로그를_남기지_않는다(CapturedOutput output) throws Exception {
		MockHttpServletRequest request = new MockHttpServletRequest("POST", "/graphql") {
			@Override
			public ServletInputStream getInputStream() {
				return new ServletInputStream() {
					@Override
					public int read() throws java.io.IOException {
						throw new EOFException();
					}

					@Override
					public boolean isFinished() {
						return false;
					}

					@Override
					public boolean isReady() {
						return true;
					}

					@Override
					public void setReadListener(jakarta.servlet.ReadListener listener) {
					}
				};
			}
		};
		MockHttpServletResponse response = new MockHttpServletResponse();
		MockFilterChain chain = new MockFilterChain();

		filter.doFilter(request, response, chain);

		assertThat(chain.getRequest()).isNull();
		assertThat(response.getHeader("Connection")).isEqualTo("close");
		assertThat(output.getAll()).doesNotContain("EOFException").doesNotContain("\tat ");
	}

	@Test
	void POST가_아니면_건드리지_않는다() throws Exception {
		MockHttpServletRequest request = new MockHttpServletRequest("GET", "/graphql");
		MockFilterChain chain = new MockFilterChain();

		filter.doFilter(request, new MockHttpServletResponse(), chain);

		assertThat(chain.getRequest()).isSameAs(request);
	}

	// 경로는 등록 매핑(디코딩된 경로)이 거른다. 디코딩 전 URI가 달라도 걸러야 한다
	@Test
	void 인코딩한_경로로_와도_1MB_초과_본문은_INVALID_INPUT이다() throws Exception {
		MockHttpServletRequest request = post(new byte[GraphQlBodyLimitFilter.MAX_BODY_BYTES + 1]);
		request.setRequestURI("/%67raphql");
		MockHttpServletResponse response = new MockHttpServletResponse();
		MockFilterChain chain = new MockFilterChain();

		filter.doFilter(request, response, chain);

		assertThat(chain.getRequest()).isNull();
		assertInvalidInput(response);
	}


	// ----- GitHub 웹훅 (S2-C09) -----

	private static GraphQlBodyLimitFilter webhookFilter(Clock clock) {
		return GraphQlBodyLimitFilter.forGithubWebhook(new SecurityErrorResponder(JSON), clock);
	}

	private static MockHttpServletRequest webhookPost(byte[] body) {
		MockHttpServletRequest request = new MockHttpServletRequest("POST", "/webhooks/github/1");
		request.setContentType("application/json");
		request.setContent(body);
		return request;
	}

	@Test
	void 웹훅은_Caddy와_같은_1_000_000바이트까지_받는다() throws Exception {
		MockFilterChain chain = new MockFilterChain();

		webhookFilter(Clock.systemUTC()).doFilter(webhookPost(new byte[1_000_000]), new MockHttpServletResponse(),
				chain);

		assertThat(chain.getRequest()).isNotNull();
	}

	@Test
	void 웹훅의_null_본문은_서명_확인을_위해_그대로_넘긴다() throws Exception {
		byte[] body = "null".getBytes(StandardCharsets.UTF_8);
		MockFilterChain chain = new MockFilterChain();

		webhookFilter(Clock.systemUTC()).doFilter(webhookPost(body), new MockHttpServletResponse(), chain);

		assertThat(chain.getRequest().getInputStream().readAllBytes()).isEqualTo(body);
	}

	@Test
	void 웹훅_본문이_상한을_넘으면_빈_본문_413이다() throws Exception {
		MockHttpServletResponse declared = new MockHttpServletResponse();
		MockFilterChain chain = new MockFilterChain();
		webhookFilter(Clock.systemUTC()).doFilter(webhookPost(new byte[1_000_001]), declared, chain);

		MockHttpServletRequest undeclared = webhookPost(new byte[1_000_001]);
		MockHttpServletRequest chunked = new MockHttpServletRequest("POST", "/webhooks/github/1") {
			@Override
			public long getContentLengthLong() {
				return -1;
			}

			@Override
			public ServletInputStream getInputStream() {
				return undeclared.getInputStream();
			}
		};
		MockHttpServletResponse streamed = new MockHttpServletResponse();
		webhookFilter(Clock.systemUTC()).doFilter(chunked, streamed, chain);

		assertThat(chain.getRequest()).isNull();
		for (MockHttpServletResponse response : java.util.List.of(declared, streamed)) {
			assertThat(response.getStatus()).isEqualTo(413);
			assertThat(response.getContentAsByteArray()).isEmpty();
			assertThat(response.getHeader("Connection")).isEqualTo("close");
		}
	}

	@Test
	void 웹훅_본문을_마감_안에_다_못_받으면_빈_본문_400이다() throws Exception {
		MockHttpServletResponse response = new MockHttpServletResponse();
		MockFilterChain chain = new MockFilterChain();

		webhookFilter(steppingClock(11_000)).doFilter(webhookPost(new byte[20_000]), response, chain);

		assertThat(chain.getRequest()).isNull();
		assertThat(response.getStatus()).isEqualTo(400);
		assertThat(response.getContentAsByteArray()).isEmpty();
	}

}
