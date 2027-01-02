package com.jandilog.judgment;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.concurrent.ThreadLocalRandom;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;

import com.jandilog.testsupport.auth.AuthIntegrationTest;

// V15 마이그레이션 확인: V14까지 올린 빈 스키마에 소급 면제한 판정을 넣고 바뀌기 전 결과를 채우는지 본다
class MigrationV15StatusBeforeExemptionIntegrationTest extends AuthIntegrationTest {

	private static final LocalDateTime NOW = LocalDateTime.of(2027, 1, 2, 3, 4, 5);

	@Autowired
	private DataSourceProperties dataSourceProperties;

	private String schema;
	private long member;
	private LocalDate week = LocalDate.of(2026, 1, 5);

	@BeforeEach
	void createSchemaAtV14() {
		schema = "v15check_" + Long.toString(ThreadLocalRandom.current().nextLong(1L << 40, 1L << 41), 36);
		flyway("14").migrate();
		member = jdbc.queryForObject("insert into " + schema + ".member (github_id, github_login, nickname, status, role,"
				+ " created_at) values (1, 'login', 'nick', 'ACTIVE', 'ADMIN', ?) returning id", Long.class, NOW);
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

	@Test
	void 소급_면제한_판정에만_바뀌기_전_결과를_채운다() {
		long pass = judgment("EXEMPT", "EXEMPTION_PERIOD", 3, 1);
		long fewDays = judgment("EXEMPT", "EXEMPTION_PERIOD", 2, 5);
		long noPost = judgment("EXEMPT", "EXEMPTION_PERIOD", 7, 0);
		long neverJudged = judgment("EXEMPT", "EXEMPTION_PERIOD", null, null);
		long expiredFail = judgment("EXEMPT", "EXEMPTION_PERIOD", null, null);
		warning();
		long correctedToPass = judgment("EXEMPT", "EXEMPTION_PERIOD", 1, 0);
		warning();
		correction(correctedToPass, "FAIL", "EXEMPT");
		correction(correctedToPass, "EXEMPT", "PASS");
		long personal = judgment("EXEMPT", "PERSONAL_EXEMPTION", 3, 1);
		long normal = judgment("PASS", null, 3, 1);

		flyway("15").migrate();

		assertThat(before(pass)).isEqualTo("PASS");
		assertThat(before(fewDays)).isEqualTo("FAIL");
		assertThat(before(noPost)).isEqualTo("FAIL");
		assertThat(before(neverJudged)).isNull();
		assertThat(before(expiredFail)).isEqualTo("FAIL");
		assertThat(before(correctedToPass)).isEqualTo("PASS");
		assertThat(before(personal)).isNull();
		assertThat(before(normal)).isNull();
	}

	private long judgment(String status, String skipReason, Integer verifiedDays, Integer recordCount) {
		week = week.plusWeeks(1);
		return jdbc.queryForObject("insert into " + schema + ".weekly_judgment (member_id, week_start, status,"
				+ " skip_reason, retry_count, verified_days, record_count, corrected, judged_at)"
				+ " values (?, ?, ?, ?, 0, ?, ?, false, ?) returning id", Long.class, member, week, status, skipReason,
				verifiedDays, recordCount, NOW);
	}

	// 마지막에 넣은 판정 주의 경고
	private void warning() {
		jdbc.update("insert into " + schema + ".warning (member_id, week_start, created_at) values (?, ?, ?)", member,
				week, NOW);
	}

	private void correction(long judgmentId, String before, String after) {
		jdbc.update("insert into " + schema + ".judgment_correction (judgment_id, before_status, after_status, reason,"
				+ " admin_id, created_at) values (?, ?, ?, '사유', ?, ?)", judgmentId, before, after, member, NOW);
	}

	private String before(long id) {
		return jdbc.queryForObject("select status_before_exemption from " + schema + ".weekly_judgment where id = ?",
				String.class, id);
	}

}
