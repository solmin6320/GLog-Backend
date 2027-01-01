package com.jandilog.notice;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;

import com.jandilog.testsupport.auth.AuthIntegrationTest;

// V13 마이그레이션 확인: V12까지 올리고 공지를 넣은 뒤 V13을 적용한다. 저작권 공지의 '보관:' 줄만 바뀌어야 한다
class MigrationV13RepoCopyrightNoticeIntegrationTest extends AuthIntegrationTest {

	private static final String NEW_LINE = "보관: 서버는 프로필의 GitHub 목록과 회원 본인 레포의 첫 화면(README와 맨 위 파일 목록) · 레포 정보를 보관해요. 그 밖의 레포 · 프로젝트 내용은 보관하지 않아요. 하루에 한 번, 그리고 레포를 열 때 새로 확인해요. GitHub에서 비공개로 바꾸거나 지우면 그때 사라지고, 늦어도 하루 안에는 사라져요.";

	@Autowired
	private DataSourceProperties dataSourceProperties;

	private String schema;
	private long admin;

	@BeforeEach
	void createSchemaAtV12() {
		schema = "v13check_" + Long.toString(ThreadLocalRandom.current().nextLong(1L << 40, 1L << 41), 36);
		flyway("12").migrate();
		admin = jdbc.queryForObject("insert into " + schema + ".member (github_id, github_login, nickname, role,"
				+ " created_at) values (1, 'login', 'nick', 'ADMIN', now()) returning id", Long.class);
	}

	@AfterEach
	void dropSchema() {
		jdbc.execute("drop schema if exists " + schema + " cascade");
	}

	private Flyway flyway(String target) {
		return Flyway.configure()
				.dataSource(dataSourceProperties.determineUrl(), dataSourceProperties.determineUsername(),
						dataSourceProperties.determinePassword())
				.schemas(schema)
				.locations("classpath:db/migration")
				.target(target)
				.load();
	}

	private long notice(String systemKey, String content) {
		return jdbc.queryForObject("insert into " + schema + ".notice (title, content, is_pinned, is_system, author_id,"
				+ " created_at, system_key) values ('제목', ?, true, ?, ?, now(), ?) returning id", Long.class, content,
				systemKey != null, admin, systemKey);
	}

	private Map<String, Object> read(long id) {
		return jdbc.queryForMap("select title, content, is_pinned, updated_at from " + schema + ".notice where id = ?", id);
	}

	@Test
	void 저작권_공지의_보관_줄만_바뀌고_나머지와_다른_공지는_그대로다() {
		String before = "보여 주는 것: 공개 레포\n저작권: 작성자. 보관: 이라는 말이 줄 안에 있어도 그대로\n";
		String after = "\n내 레포 숨기기: 관리자가 고친 글";
		long copyright = notice("REPO_COPYRIGHT", before + "보관: 다음 날 새로 받아요. (옛 글)" + after);
		long grass = notice("GRASS_RULES", "보관: 잔디 공지");
		long plain = notice(null, "보관: 일반 공지");

		flyway("13").migrate();

		assertThat(read(copyright)).containsEntry("content", before + NEW_LINE + after).containsEntry("title", "제목")
				.containsEntry("is_pinned", true);
		assertThat(read(copyright).get("updated_at")).isNotNull();
		assertThat(read(grass)).containsEntry("content", "보관: 잔디 공지").containsEntry("updated_at", null);
		assertThat(read(plain)).containsEntry("content", "보관: 일반 공지").containsEntry("updated_at", null);
	}

	@Test
	void 줄바꿈이_CRLF여도_그_줄만_바뀐다() {
		long copyright = notice("REPO_COPYRIGHT", "저작권: 작성자\r\n보관: 옛 글\r\n내 레포 숨기기: 글");

		flyway("13").migrate();

		assertThat(read(copyright)).containsEntry("content", "저작권: 작성자\r\n" + NEW_LINE + "\r\n내 레포 숨기기: 글");
	}

	@Test
	void 보관_줄이_없으면_건드리지_않는다() {
		long copyright = notice("REPO_COPYRIGHT", "관리자가 새로 쓴 글");

		flyway("13").migrate();

		assertThat(read(copyright)).containsEntry("content", "관리자가 새로 쓴 글").containsEntry("updated_at", null);
	}

}
