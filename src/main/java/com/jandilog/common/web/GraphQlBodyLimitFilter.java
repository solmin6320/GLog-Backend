package com.jandilog.common.web;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.web.filter.OncePerRequestFilter;

import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.security.SecurityErrorResponder;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;

// /graphql 본문을 인증·파싱 전에 상한과 마감 안에서 먼저 읽는다
// S2-04: 1MB 초과 거부(글 필수 항목 5000자×5개라 수백 KB면 충분, 2026-12-09 PM 결정)
// S2-03: 본문을 늦게 보내는 연결은 10초 안에 다 못 받으면 끊는다(한 번 읽기 대기는 server.tomcat.connection-timeout)
// S2-07: 본문 도중 끊긴 요청은 스택 없이 DEBUG 한 줄만 남긴다
// JSON null 본문은 빈 본문으로 바꿔 넘긴다. Spring GraphQL이 null을 받지 못해 500과 스택 로그가 났다
// GitHub 웹훅도 같은 필터를 쓴다: Caddy와 같은 1,000,000바이트, 넘으면 빈 본문 413 (S2-C09)
public class GraphQlBodyLimitFilter extends OncePerRequestFilter {

	public static final int MAX_BODY_BYTES = 1024 * 1024;
	public static final int WEBHOOK_MAX_BODY_BYTES = 1_000_000;
	static final Duration READ_DEADLINE = Duration.ofSeconds(10);

	private static final Logger log = LoggerFactory.getLogger(GraphQlBodyLimitFilter.class);

	private final SecurityErrorResponder errorResponder;
	private final Clock clock;
	private final int maxBodyBytes;
	// true면 GraphQL 오류 대신 빈 본문 상태 코드로 답한다(웹훅)
	private final boolean plainStatus;

	public GraphQlBodyLimitFilter(SecurityErrorResponder errorResponder, Clock clock) {
		this(errorResponder, clock, MAX_BODY_BYTES, false);
	}

	private GraphQlBodyLimitFilter(SecurityErrorResponder errorResponder, Clock clock, int maxBodyBytes,
			boolean plainStatus) {
		this.errorResponder = errorResponder;
		this.clock = clock;
		this.maxBodyBytes = maxBodyBytes;
		this.plainStatus = plainStatus;
	}

	// GitHub 웹훅용: 1,000,000바이트 상한, 넘으면 413, 마감을 넘기면 400 (둘 다 빈 본문)
	public static GraphQlBodyLimitFilter forGithubWebhook(SecurityErrorResponder errorResponder, Clock clock) {
		return new GraphQlBodyLimitFilter(errorResponder, clock, WEBHOOK_MAX_BODY_BYTES, true);
	}

	// 경로는 등록(WebFilterConfig, 디코딩된 경로 /graphql)이 거른다. 디코딩 전 URI와 비교하면 /%67raphql로 우회된다
	@Override
	protected boolean shouldNotFilter(HttpServletRequest request) {
		return !"POST".equalsIgnoreCase(request.getMethod());
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		if (request.getContentLengthLong() > maxBodyBytes) {
			reject(response, true);
			return;
		}
		byte[] body;
		try {
			body = readBody(request.getInputStream());
		} catch (IOException e) {
			// 클라이언트가 끊었거나 한 번 읽기 대기가 지났다. 응답을 받을 상대가 없으므로 기록만 한다
			log.debug("GraphQL 요청 본문을 다 받지 못했어요: {}", e.getClass().getSimpleName());
			response.setHeader(HttpHeaders.CONNECTION, "close");
			return;
		}
		if (body == null || body.length > maxBodyBytes) {
			reject(response, body != null);
			return;
		}
		// 웹훅 본문은 서명을 확인하므로 바꾸지 않는다
		if (!plainStatus && startsWithNull(body)) {
			body = new byte[0];
		}
		chain.doFilter(new CachedBodyRequest(request, body), response);
	}

	// 마감이 지나면 null. 상한을 넘으면 거기까지 읽은 것(상한보다 긴 배열)을 돌려준다
	private byte[] readBody(InputStream in) throws IOException {
		long deadline = clock.millis() + READ_DEADLINE.toMillis();
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		byte[] buffer = new byte[8192];
		int read;
		while ((read = in.read(buffer)) != -1) {
			out.write(buffer, 0, read);
			if (out.size() > maxBodyBytes) {
				return out.toByteArray();
			}
			if (clock.millis() > deadline) {
				return null;
			}
		}
		return out.toByteArray();
	}

	// 공백과 BOM을 뺀 앞부분이 null인가. UTF-16·32의 0 바이트도 건너뛴다.
	// null로 시작하는 본문은 뒤에 무엇이 와도 올바른 GraphQL 요청이 아니다
	private static boolean startsWithNull(byte[] body) {
		int matched = 0;
		for (byte b : body) {
			if (b == 0 || matched == 0 && isBlankOrBom(b)) {
				continue;
			}
			if (b != "null".charAt(matched)) {
				return false;
			}
			if (++matched == 4) {
				return true;
			}
		}
		return false;
	}

	private static boolean isBlankOrBom(byte b) {
		return switch (b & 0xFF) {
			case ' ', '\t', '\r', '\n', 0xEF, 0xBB, 0xBF, 0xFE, 0xFF -> true;
			default -> false;
		};
	}

	// GraphQL은 기존 오류 형식(INVALID_INPUT), 웹훅은 빈 본문 413·400. 남은 본문은 받지 않고 연결을 닫는다
	private void reject(HttpServletResponse response, boolean tooLarge) throws IOException {
		response.setHeader(HttpHeaders.CONNECTION, "close");
		if (plainStatus) {
			response.setStatus(tooLarge ? HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE
					: HttpServletResponse.SC_BAD_REQUEST);
			return;
		}
		errorResponder.write(response, ErrorCode.INVALID_INPUT);
	}

	// 미리 읽은 본문을 다시 내주는 요청
	private static final class CachedBodyRequest extends HttpServletRequestWrapper {

		private final byte[] body;

		CachedBodyRequest(HttpServletRequest request, byte[] body) {
			super(request);
			this.body = body;
		}

		@Override
		public ServletInputStream getInputStream() {
			ByteArrayInputStream source = new ByteArrayInputStream(body);
			return new ServletInputStream() {

				@Override
				public int read() {
					return source.read();
				}

				@Override
				public int read(byte[] b, int off, int len) {
					return source.read(b, off, len);
				}

				@Override
				public boolean isFinished() {
					return source.available() == 0;
				}

				@Override
				public boolean isReady() {
					return true;
				}

				@Override
				public void setReadListener(ReadListener listener) {
					throw new UnsupportedOperationException();
				}

			};
		}

		@Override
		public BufferedReader getReader() {
			String encoding = getCharacterEncoding();
			Charset charset = encoding == null ? StandardCharsets.UTF_8 : Charset.forName(encoding);
			return new BufferedReader(new InputStreamReader(getInputStream(), charset));
		}

		@Override
		public int getContentLength() {
			return body.length;
		}

		@Override
		public long getContentLengthLong() {
			return body.length;
		}

	}

}
