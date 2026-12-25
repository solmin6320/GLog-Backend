package com.jandilog.member;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;

import com.jandilog.testsupport.auth.AuthIntegrationTest;

// V8 마이그레이션 확인(가입 승인제 폐지 1단계, 2026-12-12): 빈 스키마에 V7까지 올리고 데이터를 넣은 뒤 V8을 적용한다
class MigrationV8MemberStatusIntegrationTest extends AuthIntegrationTest {

	private static final ZoneId KST = ZoneId.of("Asia/Seoul");
	private static final LocalDateTime CREATED = LocalDateTime.of(2026, 1, 2, 3, 4, 5);
	private static final LocalDateTime APPROVED = LocalDateTime.of(2026, 2, 3, 4, 5, 6);

	@Autowired
	private DataSourceProperties dataSourceProperties;

	private String schema;

	@BeforeEach
	void createSchemaAtV7() {
		schema = "v8check_" + Long.toString(ThreadLocalRandom.current().nextLong(1L << 40, 1L << 41), 36);
		flyway("7").migrate();
	}

	@AfterEach
	void dropSchema() {
		jdbc.execute("drop schema if exists " + schema + " cascade");
	}

	// 앱 연결 풀과 따로 연결해 풀 연결의 search_path를 건드리지 않는다
	private Flyway flyway(String target) {
		return Flyway.configure()
				.dataSource(dataSourceProperties.determineUrl(), dataSourceProperties.determineUsername(),
						dataSourceProperties.determinePassword())
				.schemas(schema)
				.locations("classpath:db/migration")
				.target(target)
				.load();
	}

	private long insertMember(long githubId, String status, String role, LocalDateTime approvedAt) {
		return jdbc.queryForObject("insert into " + schema + ".member "
				+ "(github_id, github_login, nickname, status, role, created_at, approved_at) "
				+ "values (?, ?, ?, ?, ?, ?, ?) returning id", Long.class,
				githubId, "login" + githubId, "nick" + githubId, status, role, CREATED, approvedAt);
	}

	private Map<String, Object> memberRow(long id) {
		return jdbc.queryForMap("select status, role from " + schema + ".member where id = ?", id);
	}

	private LocalDateTime approvedAt(long id) {
		return jdbc.queryForObject("select approved_at from " + schema + ".member where id = ?", LocalDateTime.class,
				id);
	}

	@Test
	void 승인_대기와_거절_회원은_ACTIVE가_되고_비어_있던_승인_시각은_마이그레이션_시각_KST로_채운다() {
		long pending = insertMember(1L, "PENDING", "MEMBER", null);
		long rejected = insertMember(2L, "REJECTED", "MEMBER", null);
		long pendingAdmin = insertMember(3L, "PENDING", "ADMIN", null);
		long pendingWithApprovedAt = insertMember(4L, "PENDING", "MEMBER", APPROVED);
		LocalDateTime before = LocalDateTime.now(KST).truncatedTo(ChronoUnit.SECONDS).minusSeconds(5);

		flyway("8").migrate();

		LocalDateTime after = LocalDateTime.now(KST).plusSeconds(5);
		for (long id : new long[] {pending, rejected, pendingAdmin}) {
			assertThat(memberRow(id).get("status")).isEqualTo("ACTIVE");
			assertThat(approvedAt(id)).isBetween(before, after);
			assertThat(approvedAt(id).getNano()).isZero();
		}
		assertThat(memberRow(pending).get("role")).isEqualTo("MEMBER");
		assertThat(memberRow(pendingAdmin).get("role")).isEqualTo("ADMIN");
		assertThat(memberRow(pendingWithApprovedAt).get("status")).isEqualTo("ACTIVE");
		assertThat(approvedAt(pendingWithApprovedAt)).isEqualTo(APPROVED);
	}

	@Test
	void 이미_ACTIVE인_회원은_승인_시각과_역할이_그대로다() {
		long active = insertMember(1L, "ACTIVE", "MEMBER", APPROVED);
		long admin = insertMember(2L, "ACTIVE", "ADMIN", APPROVED.plusDays(1));
		long activeWithoutApprovedAt = insertMember(3L, "ACTIVE", "MEMBER", null);

		flyway("8").migrate();

		assertThat(memberRow(active)).containsEntry("status", "ACTIVE").containsEntry("role", "MEMBER");
		assertThat(approvedAt(active)).isEqualTo(APPROVED);
		assertThat(memberRow(admin)).containsEntry("status", "ACTIVE").containsEntry("role", "ADMIN");
		assertThat(approvedAt(admin)).isEqualTo(APPROVED.plusDays(1));
		assertThat(approvedAt(activeWithoutApprovedAt)).isNull();
	}

	@Test
	void 다른_테이블의_PENDING_REJECTED는_바뀌지_않는다() {
		long leader = insertMember(1L, "ACTIVE", "MEMBER", APPROVED);
		long invitee = insertMember(2L, "PENDING", "MEMBER", null);
		long team = jdbc.queryForObject("insert into " + schema + ".team (name, leader_id, invite_code, created_at) "
				+ "values ('팀', ?, 'code-v8', ?) returning id", Long.class, leader, CREATED);
		long invitation = jdbc.queryForObject("insert into " + schema + ".team_invitation "
				+ "(team_id, invitee_id, status, created_at) values (?, ?, 'PENDING', ?) returning id", Long.class,
				team, invitee, CREATED);
		long pendingExemption = insertExemption(leader, LocalDate.of(2026, 1, 5), "PENDING");
		long rejectedExemption = insertExemption(leader, LocalDate.of(2026, 1, 12), "REJECTED");

		flyway("8").migrate();

		assertThat(statusOf("team_invitation", invitation)).isEqualTo("PENDING");
		assertThat(statusOf("personal_exemption", pendingExemption)).isEqualTo("PENDING");
		assertThat(statusOf("personal_exemption", rejectedExemption)).isEqualTo("REJECTED");
		assertThat(memberRow(invitee).get("status")).isEqualTo("ACTIVE");
	}

	@Test
	void 회원_상태_CHECK와_기본값은_1단계에서_바꾸지_않는다() {
		flyway("8").migrate();

		String check = jdbc.queryForObject("select pg_get_constraintdef(c.oid) from pg_constraint c "
				+ "join pg_namespace n on n.oid = c.connamespace "
				+ "where n.nspname = ? and c.conname = 'ck_member_status'", String.class, schema);
		assertThat(check).contains("'PENDING'", "'ACTIVE'", "'REJECTED'");
		String columnDefault = jdbc.queryForObject("select column_default from information_schema.columns "
				+ "where table_schema = ? and table_name = 'member' and column_name = 'status'", String.class, schema);
		assertThat(columnDefault).contains("'PENDING'");
	}

	private long insertExemption(long memberId, LocalDate weekStart, String status) {
		return jdbc.queryForObject("insert into " + schema + ".personal_exemption "
				+ "(member_id, requested_by, week_start, status, reason, created_at) "
				+ "values (?, ?, ?, ?, '사유', ?) returning id", Long.class, memberId, memberId, weekStart, status,
				CREATED);
	}

	private String statusOf(String table, long id) {
		return jdbc.queryForObject("select status from " + schema + "." + table + " where id = ?", String.class, id);
	}

}
