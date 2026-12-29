package com.jandilog.chat.attachment.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.jandilog.chat.attachment.domain.ChatFileName;

import com.sun.net.httpserver.HttpServer;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

// S3 presigned 주소를 네트워크 없이 서명만 해 본다. 테스트용 가짜 키를 쓴다
class S3ChatObjectStorageTest {

	private static final StaticCredentialsProvider FAKE = StaticCredentialsProvider
			.create(AwsBasicCredentials.create("AKIATESTONLY00000000", "test-only-secret-key-0000000000000000000000"));

	private final S3Presigner presigner = S3Presigner.builder().region(Region.AP_NORTHEAST_2).credentialsProvider(FAKE)
			.build();
	private final S3Client s3 = S3Client.builder().region(Region.AP_NORTHEAST_2).credentialsProvider(FAKE).build();
	private final S3ChatObjectStorage storage = new S3ChatObjectStorage(s3, presigner, "test-bucket");

	@AfterEach
	void close() {
		storage.close();
	}

	@Test
	void 업로드_주소는_Content_Type과_Content_Length와_덮어쓰기_금지를_서명에_넣는다() {
		Instant before = Instant.now();
		PresignedUpload upload = storage.presignUpload("chat/1/2/abc", "image/png", 1234, Duration.ofMinutes(5));

		Map<String, String> query = query(upload.url());
		assertThat(upload.url()).startsWith("https://test-bucket.s3.ap-northeast-2.amazonaws.com/chat/1/2/abc?");
		assertThat(query.get("X-Amz-Expires")).isEqualTo("300");
		assertThat(query.get("X-Amz-SignedHeaders").split(";")).contains("content-type", "content-length",
				"if-none-match", "host");
		// 브라우저가 따로 채워야 하는 체크섬 헤더 없이 이 셋만 서명한다
		assertThat(upload.headers()).extracting(h -> h.name().toLowerCase())
				.containsExactlyInAnyOrder("content-type", "content-length", "if-none-match");
		assertThat(query.keySet()).noneMatch(k -> k.toLowerCase().contains("checksum"));
		assertThat(header(upload, "content-type")).isEqualTo("image/png");
		assertThat(header(upload, "content-length")).isEqualTo("1234");
		assertThat(header(upload, "if-none-match")).isEqualTo("*");
		assertThat(upload.expiresAt()).isBetween(before.plusSeconds(299), Instant.now().plusSeconds(301));
		// 자격 증명은 주소에 넣지 않는다
		assertThat(upload.url()).doesNotContain("test-only-secret-key");
	}

	@Test
	void 보기_주소는_GET_서명이고_1시간_동안_유효하며_응답_형식과_inline을_서명한다() {
		String url = storage.presignDownload("chat/1/2/abc", "image/png", "inline; filename=\"image.png\"",
				Duration.ofHours(1));

		Map<String, String> query = query(url);
		assertThat(url).startsWith("https://test-bucket.s3.ap-northeast-2.amazonaws.com/chat/1/2/abc?");
		assertThat(query.get("X-Amz-Expires")).isEqualTo("3600");
		assertThat(query.get("X-Amz-SignedHeaders")).isEqualTo("host");
		// 쿼리 값이라 서명에 들어가고, 받는 쪽이 바꾸면 서명이 깨진다 (보안 검토 L-1)
		assertThat(query.get("response-content-type")).isEqualTo("image/png");
		assertThat(query.get("response-content-disposition")).isEqualTo("inline; filename=\"image.png\"");
		assertThat(query).containsKey("X-Amz-Signature");
	}

	@Test
	void 파일_주소는_한글_이름의_내려받기_머리말을_그대로_서명한다() {
		String disposition = ChatFileName.attachmentDisposition("회의록 1차 (최종).pdf");

		Map<String, String> query = query(
				storage.presignDownload("chat/1/2/abc", "application/octet-stream", disposition, Duration.ofHours(1)));

		assertThat(query.get("response-content-type")).isEqualTo("application/octet-stream");
		assertThat(query.get("response-content-disposition")).isEqualTo(disposition).startsWith("attachment;");
	}

	@Test
	void 서버가_저장할_때는_형식과_덮어쓰기_금지를_싣고_거절되면_저장소_오류다() throws Exception {
		AtomicInteger status = new AtomicInteger(200);
		List<String> requests = new CopyOnWriteArrayList<>();
		HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.createContext("/", exchange -> {
			String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1);
			requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath() + " "
					+ exchange.getRequestHeaders().getFirst("Content-Type") + " "
					+ exchange.getRequestHeaders().getFirst("If-None-Match") + " " + body.contains("image-body"));
			exchange.sendResponseHeaders(status.get(), -1);
			exchange.close();
		});
		server.start();
		URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
		try (S3Client local = S3Client.builder().region(Region.AP_NORTHEAST_2).credentialsProvider(FAKE)
				.endpointOverride(endpoint).forcePathStyle(true).build()) {
			S3ChatObjectStorage target = new S3ChatObjectStorage(local, presigner, "test-bucket");
			byte[] bytes = "image-body".getBytes(StandardCharsets.ISO_8859_1);

			target.store("team/1/image/abc", bytes, "image/png");
			assertThat(requests).containsExactly("PUT /test-bucket/team/1/image/abc image/png * true");

			status.set(412);
			assertThatThrownBy(() -> target.store("team/1/image/abc", bytes, "image/png"))
					.isInstanceOf(ChatStorageException.class);
		}
		finally {
			server.stop(0);
		}
	}

	private static String header(PresignedUpload upload, String name) {
		return upload.headers().stream().filter(h -> h.name().equalsIgnoreCase(name)).findFirst().orElseThrow()
				.value();
	}

	private static Map<String, String> query(String url) {
		Map<String, String> values = new HashMap<>();
		for (String pair : URI.create(url).getRawQuery().split("&")) {
			int eq = pair.indexOf('=');
			values.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
					URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
		}
		return values;
	}

}
