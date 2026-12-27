package com.jandilog.team.image;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;

import tools.jackson.databind.JsonNode;
import com.jandilog.chat.attachment.support.ChatAttachmentTestConfig;
import com.jandilog.chat.attachment.support.ChatImages;
import com.jandilog.chat.attachment.support.InMemoryChatObjectStorage;
import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.team.dto.UpdateTeamInput;
import com.jandilog.team.image.service.TeamImagePurger;
import com.jandilog.team.image.service.TeamImageService;
import com.jandilog.team.image.support.TeamImages;
import com.jandilog.team.support.TeamIntegrationTest;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;

// 팀 이미지 올리기 · 바꾸기 · 지우기 · 읽기 · 정리 (기능명세서 2장 '팀 이미지'). S3 대신 메모리 저장소를 쓴다
@Import(ChatAttachmentTestConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class TeamImageIntegrationTest extends TeamIntegrationTest {

	private static final String CREATE = """
			mutation($id: ID!, $type: String!, $size: Int!) {
			  createTeamImageUpload(teamId: $id, contentType: $type, size: $size) {
			    uploadId uploadUrl expiresAt requiredHeaders { name value }
			  }
			}""";
	private static final String SET = """
			mutation($id: ID!, $uploadId: ID!) { setTeamImage(teamId: $id, uploadId: $uploadId) { id imageUrl } }""";
	private static final String REMOVE = "mutation($id: ID!) { removeTeamImage(teamId: $id) { id imageUrl } }";
	private static final String TEAM = "query($id: ID!) { team(id: $id) { imageUrl } }";

	@LocalServerPort
	private int serverPort;
	@Autowired
	private InMemoryChatObjectStorage storage;
	@Autowired
	private TeamImageService imageService;
	@Autowired
	private TeamImagePurger purger;

	private final HttpClient http = HttpClient.newHttpClient();

	@BeforeEach
	void resetStorage() {
		storage.reset();
		clock.fixAt(Instant.now());
	}

	private void advance(Duration duration) {
		clock.fixAt(clock.instant().plus(duration));
	}

	// ----- 올리기와 읽기 -----

	@Test
	void 팀장이_올린_이미지는_로그인_없이_열리고_현황판_내_팀_프로필에_같은_주소가_나온다() throws Exception {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		byte[] png = TeamImages.pngWithText(64, 64);

		JsonNode upload = createUpload(leader, team.id(), "image/png", png.length);
		String uploadId = upload.path("uploadId").asString();
		assertThat(upload.path("uploadUrl").asString()).contains("team/" + team.id() + "/upload/" + uploadId);
		assertThat(upload.path("requiredHeaders")).hasSize(3);
		assertThat(upload.path("expiresAt").asString()).isNotBlank();
		storage.put(uploadKey(team.id(), uploadId), png, "image/png");
		String url = set(leader, team.id(), uploadId);

		assertThat(url).matches("http://localhost:8080/team-images/[A-Za-z0-9_-]{32}");
		HttpResponse<byte[]> image = open(url);
		assertThat(image.statusCode()).isEqualTo(200);
		assertThat(image.headers().allValues("Content-Type")).containsExactly("image/png");
		assertThat(image.headers().allValues("X-Content-Type-Options")).containsExactly("nosniff");
		assertThat(image.headers().allValues("Cache-Control")).containsExactly("public, max-age=86400, immutable");
		assertThat(image.headers().firstValue("Pragma")).isEmpty();
		assertThat(TeamImages.decode(image.body()).getWidth()).isEqualTo(64);
		assertThat(TeamImages.contains(image.body(), TeamImages.SECRET)).isFalse();

		JsonNode data = okData(leader, """
				query($id: ID!, $me: ID!) {
				  team(id: $id) { imageUrl }
				  myTeams { imageUrl }
				  teamBoard(teamId: $id) { imageUrl }
				  profile(memberId: $me) { teams { imageUrl } }
				}""", Map.of("id", Long.toString(team.id()), "me", Long.toString(leader)));
		assertThat(data.path("team").path("imageUrl").asString()).isEqualTo(url);
		assertThat(data.path("myTeams").path(0).path("imageUrl").asString()).isEqualTo(url);
		assertThat(data.path("teamBoard").path("imageUrl").asString()).isEqualTo(url);
		assertThat(data.path("profile").path("teams").path(0).path("imageUrl").asString()).isEqualTo(url);
		// 확정한 뒤 업로드 파일은 지우고 만든 파일만 남는다
		awaitPurge();
		assertThat(storage.contains(uploadKey(team.id(), uploadId))).isFalse();
		assertThat(storage.contains(imageKey(team.id(), uploadId))).isTrue();
	}

	@Test
	void jpg는_위치_정보를_지우고_jpg로_내려준다() throws Exception {
		long leader = member();
		CreatedTeam team = newTeam(leader);

		HttpResponse<byte[]> image = open(setImage(leader, team.id(), "image/jpeg", TeamImages.jpegWithExif(80, 40)));

		assertThat(image.headers().firstValue("Content-Type")).contains("image/jpeg");
		assertThat(TeamImages.contains(image.body(), "Exif")).isFalse();
		assertThat(TeamImages.contains(image.body(), TeamImages.SECRET)).isFalse();
		assertThat(TeamImages.decode(image.body()).getHeight()).isEqualTo(40);
	}

	@Test
	void 이미지가_없으면_주소는_null이다() {
		long leader = member();

		assertThat(imageUrl(leader, newTeam(leader).id())).isNull();
	}

	// ----- 발급과 확정에서 거절하는 것 -----

	@Test
	void 형식이나_신고_크기가_틀리면_발급하지_않는다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);

		for (String type : List.of("image/gif", "image/webp", "image/svg+xml", "IMAGE/PNG", "image/png; a=b", "")) {
			assertGraphQlError(requestUpload(leader, team.id(), type, 100), ErrorCode.TEAM_IMAGE_INVALID);
		}
		for (int size : new int[] {-1, 0, 1024 * 1024 + 1}) {
			assertGraphQlError(requestUpload(leader, team.id(), "image/png", size), ErrorCode.TEAM_IMAGE_INVALID);
		}
		assertGraphQlOk(requestUpload(leader, team.id(), "image/png", 1024 * 1024));
		assertThat(uploadRows(team.id())).isEqualTo(1);
	}

	@Test
	void 내용이_규칙과_다른_파일은_확정하지_않고_파일을_지운다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		String before = setImage(leader, team.id(), "image/png", TeamImages.png(10, 10));

		for (byte[] bad : List.of(ChatImages.html(500), TeamImages.jpeg(20, 20), TeamImages.png(1025, 5),
				TeamImages.pngClaiming(30_000, 30_000))) {
			String uploadId = uploaded(leader, team.id(), "image/png", bad);
			assertGraphQlError(requestSet(leader, team.id(), uploadId), ErrorCode.TEAM_IMAGE_INVALID);
			awaitPurge();
			assertThat(storage.contains(uploadKey(team.id(), uploadId))).isFalse();
			assertThat(storage.contains(imageKey(team.id(), uploadId))).isFalse();
			// 같은 업로드로 다시 시도하지 못한다
			assertGraphQlError(requestSet(leader, team.id(), uploadId), ErrorCode.TEAM_IMAGE_UPLOAD_EXPIRED);
		}
		// 원래 이미지는 그대로다
		assertThat(imageUrl(leader, team.id())).isEqualTo(before);
	}

	@Test
	void 올리지_않았거나_크기와_형식이_신고와_다르면_INVALID다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		byte[] png = TeamImages.png(10, 10);

		String missing = uploadId(leader, team.id(), "image/png", png.length);
		assertGraphQlError(requestSet(leader, team.id(), missing), ErrorCode.TEAM_IMAGE_INVALID);

		String wrongSize = uploadId(leader, team.id(), "image/png", png.length + 1);
		storage.put(uploadKey(team.id(), wrongSize), png, "image/png");
		assertGraphQlError(requestSet(leader, team.id(), wrongSize), ErrorCode.TEAM_IMAGE_INVALID);

		String wrongType = uploadId(leader, team.id(), "image/png", png.length);
		storage.put(uploadKey(team.id(), wrongType), png, "text/html");
		assertGraphQlError(requestSet(leader, team.id(), wrongType), ErrorCode.TEAM_IMAGE_INVALID);
		assertThat(imageUrl(leader, team.id())).isNull();
	}

	@Test
	void 남의_업로드_다른_팀_업로드_없는_업로드_만료된_업로드는_EXPIRED다() {
		long leader = member();
		long admin = adminMember();
		CreatedTeam team = newTeam(leader);
		CreatedTeam other = newTeam(leader);
		byte[] png = TeamImages.png(10, 10);
		String uploadId = uploaded(leader, team.id(), "image/png", png);

		assertGraphQlError(requestSet(admin, team.id(), uploadId), ErrorCode.TEAM_IMAGE_UPLOAD_EXPIRED);
		assertGraphQlError(requestSet(leader, other.id(), uploadId), ErrorCode.TEAM_IMAGE_UPLOAD_EXPIRED);
		assertGraphQlError(requestSet(leader, team.id(), UUID.randomUUID().toString()),
				ErrorCode.TEAM_IMAGE_UPLOAD_EXPIRED);
		assertGraphQlError(requestSet(leader, team.id(), "../../chat/1"), ErrorCode.TEAM_IMAGE_UPLOAD_EXPIRED);
		// 앞의 시도가 이 업로드를 쓰지 않았으므로 10분까지는 확정된다
		advance(Duration.ofMinutes(10));
		assertGraphQlOk(requestSet(leader, team.id(), uploadId));

		String late = uploaded(leader, team.id(), "image/png", png);
		advance(Duration.ofMinutes(10).plusSeconds(1));
		assertGraphQlError(requestSet(leader, team.id(), late), ErrorCode.TEAM_IMAGE_UPLOAD_EXPIRED);
	}

	@Test
	void 팀원과_남은_FORBIDDEN이고_없는_팀은_NOT_FOUND다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long mate = joinedMember(team);
		String url = setImage(leader, team.id(), "image/png", TeamImages.png(10, 10));
		String uploadId = uploaded(leader, team.id(), "image/png", TeamImages.png(12, 12));

		for (long actor : new long[] {mate, member()}) {
			assertGraphQlError(requestUpload(actor, team.id(), "image/png", 10), ErrorCode.FORBIDDEN);
			assertGraphQlError(requestSet(actor, team.id(), uploadId), ErrorCode.FORBIDDEN);
			assertGraphQlError(gql(actor, REMOVE, id(team.id())), ErrorCode.FORBIDDEN);
		}
		assertThat(imageUrl(leader, team.id())).isEqualTo(url);
		long missing = 9_000_000_000L;
		assertGraphQlError(requestUpload(leader, missing, "image/png", 10), ErrorCode.NOT_FOUND);
		assertGraphQlError(requestSet(leader, missing, uploadId), ErrorCode.NOT_FOUND);
		assertGraphQlError(gql(leader, REMOVE, id(missing)), ErrorCode.NOT_FOUND);
	}

	@Test
	void 시스템_관리자는_모든_팀의_이미지를_바꾸고_로그를_남기며_토큰은_로그에_없다(CapturedOutput output) throws Exception {
		CreatedTeam team = newTeam(member());
		long admin = adminMember();

		String url = setImage(admin, team.id(), "image/png", TeamImages.png(10, 10));
		assertThat(open(url).statusCode()).isEqualTo(200);
		assertGraphQlOk(gql(admin, REMOVE, id(team.id())));
		awaitPurge();

		for (String action : List.of("팀 이미지 업로드 주소 발급", "팀 이미지 변경", "팀 이미지 삭제")) {
			assertThat(output.getAll()).contains("action=" + action + ", adminId=" + admin + ", teamId=" + team.id());
		}
		assertThat(output.getAll()).doesNotContain(tokenOf(url));
	}

	// ----- 주소가 끊기는 때 -----

	@Test
	void 바꾸면_새_주소가_되고_옛_주소와_옛_파일은_없어진다() throws Exception {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		String first = uploaded(leader, team.id(), "image/png", TeamImages.png(10, 10));
		String oldUrl = set(leader, team.id(), first);

		String newUrl = setImage(leader, team.id(), "image/jpeg", TeamImages.jpeg(20, 20));

		assertThat(newUrl).isNotEqualTo(oldUrl);
		assertNotFound(open(oldUrl));
		assertThat(open(newUrl).statusCode()).isEqualTo(200);
		awaitPurge();
		assertThat(storage.contains(imageKey(team.id(), first))).isFalse();
	}

	@Test
	void 비공개로_바꾸면_주소만_바뀌고_그_밖의_수정은_주소를_지킨다() throws Exception {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		String publicUrl = setImage(leader, team.id(), "image/png", TeamImages.png(10, 10));
		teamService.update(leader, team.id(), new UpdateTeamInput("새 이름", "새 설명", true));
		assertThat(imageUrl(leader, team.id())).isEqualTo(publicUrl);

		teamService.update(leader, team.id(), UpdateTeamInput.visibility(false));

		String privateUrl = imageUrl(leader, team.id());
		assertThat(privateUrl).isNotEqualTo(publicUrl);
		assertNotFound(open(publicUrl));
		assertThat(open(privateUrl).statusCode()).isEqualTo(200);
		// 비공개 팀의 주소는 남의 화면에 나오지 않는다
		assertThat(gql(member(), "query($id: ID!) { profile(memberId: $id) { teams { imageUrl } } }", id(leader)).rawBody())
				.doesNotContain(tokenOf(privateUrl));
		assertGraphQlError(gql(member(), TEAM, id(team.id())), ErrorCode.FORBIDDEN);

		// 비공개 그대로거나 공개로 돌리면 바꾸지 않는다
		teamService.update(leader, team.id(), UpdateTeamInput.visibility(false));
		teamService.update(leader, team.id(), UpdateTeamInput.visibility(true));
		assertThat(imageUrl(leader, team.id())).isEqualTo(privateUrl);
		// 이미지 없는 팀도 비공개로 바뀐다
		CreatedTeam plain = newTeam(leader);
		teamService.update(leader, plain.id(), UpdateTeamInput.visibility(false));
		assertThat(imageUrl(leader, plain.id())).isNull();
	}

	@Test
	void 지우거나_팀을_삭제하면_404이고_파일과_DB_값도_없어진다() throws Exception {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		String first = uploaded(leader, team.id(), "image/png", TeamImages.png(10, 10));
		String removed = set(leader, team.id(), first);
		GraphQlResponse response = gql(leader, REMOVE, id(team.id()));
		assertGraphQlOk(response);
		assertThat(response.data().path("removeTeamImage").path("imageUrl").isNull()).isTrue();
		assertNotFound(open(removed));
		awaitPurge();
		assertThat(storage.contains(imageKey(team.id(), first))).isFalse();
		// 이미지가 없어도 오류가 아니다
		assertGraphQlOk(gql(leader, REMOVE, id(team.id())));

		String second = uploaded(leader, team.id(), "image/png", TeamImages.png(10, 10));
		String deleted = set(leader, team.id(), second);
		String waiting = uploaded(leader, team.id(), "image/png", TeamImages.png(11, 11));
		leaveService.delete(leader, team.id());

		assertNotFound(open(deleted));
		assertThat(teamRow(team.id())).containsEntry("image_key", null).containsEntry("image_token", null);
		awaitPurge();
		assertThat(storage.contains(imageKey(team.id(), second))).isFalse();
		assertThat(storage.contains(uploadKey(team.id(), waiting))).isFalse();
		assertThat(storage.deletedPrefixes()).noneMatch(prefix -> prefix.startsWith("team/"));
		assertGraphQlError(requestSet(leader, team.id(), waiting), ErrorCode.NOT_FOUND);
	}

	@Test
	void 형식이_틀리거나_없는_토큰은_404이고_캐시하지_않으며_다른_메서드는_열리지_않는다() throws Exception {
		assertNotFound(open("/team-images/" + "a".repeat(32)));
		assertNotFound(open("/team-images/short"));
		assertNotFound(open("/team-images/" + "a".repeat(200)));
		for (String method : List.of("POST", "PUT", "DELETE", "HEAD")) {
			assertThat(send(method, "/team-images/" + "a".repeat(32)).statusCode()).as(method).isEqualTo(401);
		}
		assertThat(open("/team-images").statusCode()).isEqualTo(401);
		assertThat(open("/team-images/a/b").statusCode()).isEqualTo(401);
	}

	// ----- 동시 확정과 장애 -----

	@Test
	void 같은_업로드를_동시에_확정하면_하나만_성공한다() throws Exception {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		String uploadId = uploaded(leader, team.id(), "image/png", TeamImages.png(300, 300));

		List<ErrorCode> results = together(4, i -> imageService.setImage(leader, team.id(), uploadId));

		assertThat(results).containsOnlyOnce((ErrorCode) null);
		assertThat(results).filteredOn(code -> code != null).hasSize(3)
				.containsOnly(ErrorCode.TEAM_IMAGE_UPLOAD_EXPIRED);
		awaitPurge();
		assertThat(open(imageUrl(leader, team.id())).statusCode()).isEqualTo(200);
	}

	@Test
	void 둘이_동시에_확정하면_마지막_이미지_하나만_남는다() throws Exception {
		long leader = member();
		long admin = adminMember();
		CreatedTeam team = newTeam(leader);
		String mine = uploaded(leader, team.id(), "image/png", TeamImages.png(300, 300));
		String theirs = uploaded(admin, team.id(), "image/png", TeamImages.png(301, 301));

		List<ErrorCode> results = together(2, i -> i == 0 ? imageService.setImage(leader, team.id(), mine)
				: imageService.setImage(admin, team.id(), theirs));

		assertThat(results).containsOnly((ErrorCode) null);
		awaitPurge();
		String live = (String) teamRow(team.id()).get("image_key");
		assertThat(List.of(imageKey(team.id(), mine), imageKey(team.id(), theirs))).filteredOn(storage::contains)
				.containsExactly(live);
	}

	@Test
	void 확정하는_중에_팀이_삭제되면_이미지가_붙지_않고_파일도_남지_않는다() throws Exception {
		for (int round = 0; round < 5; round++) {
			long leader = member();
			CreatedTeam team = newTeam(leader);
			String uploadId = uploaded(leader, team.id(), "image/png", TeamImages.png(200, 200));

			List<ErrorCode> results = together(2, i -> {
				if (i == 0) {
					return imageService.setImage(leader, team.id(), uploadId);
				}
				leaveService.delete(leader, team.id());
				return null;
			});

			assertThat(results.get(0)).isIn(null, ErrorCode.NOT_FOUND);
			assertThat(results.get(1)).isNull();
			awaitPurge();
			assertThat(teamRow(team.id())).containsEntry("image_key", null).containsEntry("image_token", null);
			assertThat(storage.contains(imageKey(team.id(), uploadId))).isFalse();
			assertThat(storage.contains(uploadKey(team.id(), uploadId))).isFalse();
		}
	}

	@Test
	void 저장소_장애면_발급_확정_읽기는_503_계열이고_지우기는_된다() throws Exception {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		String url = setImage(leader, team.id(), "image/png", TeamImages.png(10, 10));
		String uploadId = uploaded(leader, team.id(), "image/png", TeamImages.png(12, 12));
		awaitPurge();
		storage.failing(true);

		assertGraphQlError(requestUpload(leader, team.id(), "image/png", 10), ErrorCode.TEAM_IMAGE_UNAVAILABLE);
		assertGraphQlError(requestSet(leader, team.id(), uploadId), ErrorCode.TEAM_IMAGE_UNAVAILABLE);
		HttpResponse<byte[]> image = open(url);
		assertThat(image.statusCode()).isEqualTo(503);
		assertThat(image.headers().firstValue("Cache-Control").orElse("")).doesNotContain("max-age=86400");
		assertThat(imageUrl(leader, team.id())).isEqualTo(url);
		assertGraphQlOk(gql(leader, REMOVE, id(team.id())));
		assertNotFound(open(url));
	}

	@Test
	void 한_화면이_이미지_40개를_한꺼번에_불러도_모두_열린다() throws Exception {
		long leader = member();
		String url = setImage(leader, newTeam(leader).id(), "image/png", TeamImages.noisePng(256, 256));
		CountDownLatch start = new CountDownLatch(1);
		List<Future<Integer>> results = new ArrayList<>();
		try (ExecutorService pool = Executors.newFixedThreadPool(40)) {
			for (int i = 0; i < 40; i++) {
				results.add(pool.submit(() -> {
					start.await();
					return open(url).statusCode();
				}));
			}
			start.countDown();
			for (Future<Integer> result : results) {
				assertThat(result.get()).isEqualTo(200);
			}
		}
	}

	@Test
	void 받지_않고_멈춘_연결이_220개여도_다른_요청은_바로_답하고_끊으면_다시_열린다() throws Exception {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		String url = setImage(leader, team.id(), "image/png", TeamImages.noisePng(256, 256));
		assertThat(open(url).body().length).isGreaterThan(256 * 1024);
		byte[] request = ("GET " + URI.create(url).getPath() + " HTTP/1.1\r\nHost: localhost\r\n\r\n")
				.getBytes(StandardCharsets.US_ASCII);
		List<Socket> stalled = new ArrayList<>();
		try {
			for (int i = 0; i < 220; i++) {
				Socket socket = new Socket();
				stalled.add(socket);
				socket.setReceiveBufferSize(1024);
				socket.connect(new InetSocketAddress("localhost", serverPort), 5000);
				socket.getOutputStream().write(request);
			}
			// 응답 첫 줄만 읽고 멈춘다
			for (Socket socket : stalled) {
				socket.setSoTimeout(5000);
				assertThat(new String(socket.getInputStream().readNBytes(12), StandardCharsets.US_ASCII))
						.isIn("HTTP/1.1 200", "HTTP/1.1 503");
			}
			assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertThat(send("GET", "/team-images/short")
					.statusCode()).isEqualTo(404));
		}
		finally {
			for (Socket socket : stalled) {
				socket.close();
			}
		}
		Instant limit = Instant.now().plusSeconds(20);
		while (open(url).statusCode() != 200) {
			assertThat(Instant.now()).as("끊긴 연결의 자리를 돌려주지 않았다").isBefore(limit);
			Thread.sleep(100);
		}
	}

	// ----- 매일 정리 -----

	@Test
	void 정리는_하루_지난_업로드의_파일과_행을_지우고_새_업로드는_남긴다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		String old = uploaded(leader, team.id(), "image/png", TeamImages.png(10, 10));
		advance(Duration.ofHours(23));
		String recent = uploaded(leader, team.id(), "image/png", TeamImages.png(10, 10));
		advance(Duration.ofHours(1).plusSeconds(1));

		purger.cleanup();

		assertThat(storage.contains(uploadKey(team.id(), old))).isFalse();
		assertThat(rowExists(old)).isFalse();
		assertThat(storage.contains(uploadKey(team.id(), recent))).isTrue();
		assertThat(rowExists(recent)).isTrue();
	}

	@Test
	void 정리는_지금_쓰는_이미지를_지우지_않고_다시_올라온_업로드_파일만_한_번_지운다() throws Exception {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		String uploadId = uploaded(leader, team.id(), "image/png", TeamImages.png(10, 10));
		String url = set(leader, team.id(), uploadId);
		awaitPurge();
		// 업로드 주소가 살아 있는 5분 안에 같은 파일을 다시 올렸다
		storage.put(uploadKey(team.id(), uploadId), TeamImages.png(10, 10), "image/png");
		advance(Duration.ofHours(25));

		purger.cleanup();

		assertThat(storage.contains(uploadKey(team.id(), uploadId))).isFalse();
		assertThat(open(url).statusCode()).isEqualTo(200);
		assertThat(rowExists(uploadId)).isTrue();
		int calls = storage.deletedKeys().size();
		purger.cleanup();
		assertThat(storage.deletedKeys()).hasSize(calls);

		// 더 쓰지 않게 되면 표시가 있어도 두 파일과 행을 지운다
		storage.failing(true);
		assertGraphQlOk(gql(leader, REMOVE, id(team.id())));
		awaitPurge();
		purger.cleanup();
		assertThat(rowExists(uploadId)).isTrue();
		storage.failing(false);
		assertThat(storage.contains(imageKey(team.id(), uploadId))).isTrue();
		purger.cleanup();
		assertThat(storage.contains(imageKey(team.id(), uploadId))).isFalse();
		assertThat(rowExists(uploadId)).isFalse();
	}

	@Test
	void 만료_직전에_확정한_이미지는_정리_기준_시각에도_남는다() throws Exception {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		String uploadId = uploaded(leader, team.id(), "image/png", TeamImages.png(10, 10));
		advance(Duration.ofMinutes(10));
		String url = set(leader, team.id(), uploadId);
		purger.cleanup();
		assertThat(open(url).statusCode()).isEqualTo(200);
		advance(Duration.ofHours(24));

		purger.cleanup();

		assertThat(open(url).statusCode()).isEqualTo(200);
		// 정리 대상이 된 업로드는 이미 만료돼 새로 이미지가 될 수 없다
		String stale = uploaded(leader, team.id(), "image/png", TeamImages.png(10, 10));
		advance(Duration.ofHours(24).plusSeconds(1));
		assertGraphQlError(requestSet(leader, team.id(), stale), ErrorCode.TEAM_IMAGE_UPLOAD_EXPIRED);
	}

	@Test
	void 팀_삭제_때_지우지_못한_파일은_정리가_지운다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		String uploadId = uploaded(leader, team.id(), "image/png", TeamImages.png(10, 10));
		set(leader, team.id(), uploadId);
		awaitPurge();
		storage.failing(true);
		leaveService.delete(leader, team.id());
		awaitPurge();
		storage.failing(false);
		assertThat(storage.contains(imageKey(team.id(), uploadId))).isTrue();
		advance(Duration.ofHours(25));

		purger.cleanup();

		assertThat(storage.contains(imageKey(team.id(), uploadId))).isFalse();
		assertThat(rowExists(uploadId)).isFalse();
	}

	// ----- 도우미 -----

	private interface Work {
		Object run(int index) throws Exception;
	}

	// 동시에 시작하고 순서대로 결과를 모은다. 성공은 null, 실패는 오류 코드
	private List<ErrorCode> together(int count, Work work) throws Exception {
		CountDownLatch start = new CountDownLatch(1);
		List<Future<ErrorCode>> futures = new ArrayList<>();
		try (ExecutorService pool = Executors.newFixedThreadPool(count)) {
			for (int i = 0; i < count; i++) {
				int index = i;
				futures.add(pool.submit(() -> {
					start.await();
					try {
						work.run(index);
						return null;
					}
					catch (ApiException e) {
						return e.getErrorCode();
					}
				}));
			}
			start.countDown();
			List<ErrorCode> results = new ArrayList<>();
			for (Future<ErrorCode> future : futures) {
				results.add(future.get());
			}
			return results;
		}
	}

	private static Map<String, Object> id(long id) {
		return Map.of("id", Long.toString(id));
	}

	private GraphQlResponse requestUpload(long actor, long teamId, String type, int size) {
		return gql(actor, CREATE, Map.of("id", Long.toString(teamId), "type", type, "size", size));
	}

	private GraphQlResponse requestSet(long actor, long teamId, String uploadId) {
		return gql(actor, SET, Map.of("id", Long.toString(teamId), "uploadId", uploadId));
	}

	private JsonNode okData(long actor, String query, Map<String, Object> variables) {
		GraphQlResponse response = gql(actor, query, variables);
		assertGraphQlOk(response);
		return response.data();
	}

	private JsonNode createUpload(long actor, long teamId, String type, int size) {
		GraphQlResponse response = requestUpload(actor, teamId, type, size);
		assertGraphQlOk(response);
		return response.data().path("createTeamImageUpload");
	}

	private String uploadId(long actor, long teamId, String type, int size) {
		return createUpload(actor, teamId, type, size).path("uploadId").asString();
	}

	// 발급받고 그 키에 파일을 올린다
	private String uploaded(long actor, long teamId, String type, byte[] bytes) {
		String uploadId = uploadId(actor, teamId, type, bytes.length);
		storage.put(uploadKey(teamId, uploadId), bytes, type);
		return uploadId;
	}

	private String set(long actor, long teamId, String uploadId) {
		GraphQlResponse response = requestSet(actor, teamId, uploadId);
		assertGraphQlOk(response);
		return response.data().path("setTeamImage").path("imageUrl").asString();
	}

	private String setImage(long actor, long teamId, String type, byte[] bytes) {
		return set(actor, teamId, uploaded(actor, teamId, type, bytes));
	}

	private String imageUrl(long viewer, long teamId) {
		return okData(viewer, TEAM, id(teamId)).path("team").path("imageUrl").asString(null);
	}

	private static String uploadKey(long teamId, String uploadId) {
		return "team/" + teamId + "/upload/" + uploadId;
	}

	private static String imageKey(long teamId, String uploadId) {
		return "team/" + teamId + "/image/" + uploadId;
	}

	private static String tokenOf(String url) {
		return url.substring(url.lastIndexOf('/') + 1);
	}

	private int uploadRows(long teamId) {
		return jdbc.queryForObject("select count(*) from team_image_upload where team_id = ?", Integer.class, teamId);
	}

	private boolean rowExists(String uploadId) {
		return jdbc.queryForObject("select count(*) from team_image_upload where id = ?", Integer.class,
				UUID.fromString(uploadId)) == 1;
	}

	private void awaitPurge() {
		try {
			purger.awaitIdle(Duration.ofSeconds(10));
		}
		catch (Exception e) {
			throw new IllegalStateException("팀 이미지 삭제 대기 실패", e);
		}
	}

	private static void assertNotFound(HttpResponse<byte[]> response) {
		assertThat(response.statusCode()).isEqualTo(404);
		assertThat(response.body()).isEmpty();
		assertThat(response.headers().firstValue("Cache-Control").orElse("")).doesNotContain("public", "86400");
	}

	// 응답 주소의 앞부분은 설정값이라 경로만 떼어 테스트 서버로 부른다
	private HttpResponse<byte[]> open(String url) throws IOException, InterruptedException {
		return send("GET", URI.create(url).getPath());
	}

	private HttpResponse<byte[]> send(String method, String path) throws IOException, InterruptedException {
		return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + serverPort + path))
				.method(method, HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofByteArray());
	}

}
