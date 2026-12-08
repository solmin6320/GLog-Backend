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
public class GraphQlBodyLimitFilter extends OncePerRequestFilter {

	public static final int MAX_BODY_BYTES = 1024 * 1024;
	static final Duration READ_DEADLINE = Duration.ofSeconds(10);

	private static final Logger log = LoggerFactory.getLogger(GraphQlBodyLimitFilter.class);
	private static final String PATH = "/graphql";

	private final SecurityErrorResponder errorResponder;
	private final Clock clock;

	public GraphQlBodyLimitFilter(SecurityErrorResponder errorResponder, Clock clock) {
		this.errorResponder = errorResponder;
		this.clock = clock;
	}

	@Override
	protected boolean shouldNotFilter(HttpServletRequest request) {
		return !"POST".equalsIgnoreCase(request.getMethod())
				|| !PATH.equals(request.getRequestURI().substring(request.getContextPath().length()));
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		if (request.getContentLengthLong() > MAX_BODY_BYTES) {
			reject(response);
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
		if (body == null) {
			reject(response);
			return;
		}
		chain.doFilter(new CachedBodyRequest(request, body), response);
	}

	// 상한을 넘거나 마감이 지나면 null
	private byte[] readBody(InputStream in) throws IOException {
		long deadline = clock.millis() + READ_DEADLINE.toMillis();
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		byte[] buffer = new byte[8192];
		int read;
		while ((read = in.read(buffer)) != -1) {
			out.write(buffer, 0, read);
			if (out.size() > MAX_BODY_BYTES || clock.millis() > deadline) {
				return null;
			}
		}
		return out.toByteArray();
	}

	// 기존 GraphQL 오류 형식(INVALID_INPUT)으로 답하고 남은 본문은 받지 않고 연결을 닫는다
	private void reject(HttpServletResponse response) throws IOException {
		response.setHeader(HttpHeaders.CONNECTION, "close");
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
