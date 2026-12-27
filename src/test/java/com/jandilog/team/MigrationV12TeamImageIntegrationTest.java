package com.jandilog.team;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.ThreadLocalRandom;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.dao.DataIntegrityViolationException;

import com.jandilog.testsupport.auth.AuthIntegrationTest;

// V12 마이그레이션 확인: 빈 스키마에 V11까지 올리고 팀을 넣은 뒤 V12를 적용한다. 예전 앱의 쓰기도 그대로 돼야 한다
class MigrationV12TeamImageIntegrationTest extends AuthIntegrationTest {

	@Autowired
	private DataSourceProperties dataSourceProperties;

	private String schema;
	private long leader;

	@BeforeEach
	void createSchemaAtV11() {
		schema = "v12check_" + Long.toString(ThreadLocalRandom.current().nextLong(1L << 40, 1L << 41), 36);
		flyway("11").migrate();
		leader = jdbc.queryForObject("insert into " + schema + ".member (github_id, github_login, nickname, role,"
				+ " created_at) values (1, 'login', 'nick', 'MEMBER', now()) returning id", Long.class);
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

	// 예전 앱이 쓰는 칸만 넣는다
	private long insertTeam(String code) {
		return jdbc.queryForObject("insert into " + schema + ".team (name, leader_id, invite_code, is_public, created_at)"
				+ " values ('팀', ?, ?, true, now()) returning id", Long.class, leader, code);
	}

	private void setImage(long team, String key, String token) {
		jdbc.update("update " + schema + ".team set image_key = ?, image_token = ? where id = ?", key, token, team);
	}

	@Test
	void 있던_팀은_이미지_없이_남고_예전_앱의_쓰기도_된다() {
		long before = insertTeam("old");

		flyway("12").migrate();

		assertThat(jdbc.queryForMap("select image_key, image_token from " + schema + ".team where id = ?", before))
				.containsEntry("image_key", null).containsEntry("image_token", null);
		long after = insertTeam("new");
		setImage(after, "team/2/image/a", "token");
		assertThat(jdbc.update("update " + schema + ".team set name = '새 이름', is_public = false, deleted_at = now()"
				+ " where id = ?", after)).isEqualTo(1);
	}

	@Test
	void 키와_토큰은_함께_있거나_함께_없고_토큰은_겹치지_않는다() {
		flyway("12").migrate();
		long one = insertTeam("one");
		long two = insertTeam("two");
		setImage(one, "k1", "t1");

		assertThatThrownBy(() -> setImage(two, "k2", null)).isInstanceOf(DataIntegrityViolationException.class)
				.hasMessageContaining("ck_team_image");
		assertThatThrownBy(() -> setImage(two, null, "t2")).isInstanceOf(DataIntegrityViolationException.class)
				.hasMessageContaining("ck_team_image");
		assertThatThrownBy(() -> setImage(two, "k2", "t1")).isInstanceOf(DataIntegrityViolationException.class)
				.hasMessageContaining("uk_team_image_token");
		setImage(one, null, null);
	}

}
