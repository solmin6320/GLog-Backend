package com.jandilog.judgment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

import com.jandilog.judgment.domain.SkipReason;
import com.jandilog.testsupport.auth.AuthIntegrationTest;

// V7 마이그레이션 확인: weekly_judgment.skip_reason에 LOOKUP_EXPIRED(Q-15, 뒤에 V10의 SUSPENDED), team_invitation.invited_by(Q-20)
class MigrationV7SchemaIntegrationTest extends AuthIntegrationTest {

	private static final List<String> SKIP_REASONS = List.of("NO_TEAM", "FIRST_WEEK", "EXEMPTION_PERIOD",
			"PERSONAL_EXEMPTION", "LOOKUP_EXPIRED", "SUSPENDED");

	private List<String> checkValues(String table, String constraint) {
		String check = jdbc.queryForObject("select pg_get_constraintdef(oid) from pg_constraint "
				+ "where conrelid = '" + table + "'::regclass and conname = ?", String.class, constraint);
		List<String> values = new ArrayList<>();
		Matcher matcher = Pattern.compile("'([A-Z_]+)'").matcher(check);
		while (matcher.find()) {
			values.add(matcher.group(1));
		}
		return values;
	}

	@Test
	void skip_reason_허용_값은_기존_넷_뒤에_LOOKUP_EXPIRED가_붙는다() {
		assertThat(checkValues("weekly_judgment", "ck_wj_skip_reason")).containsExactlyElementsOf(SKIP_REASONS);
	}

	@Test
	void SkipReason의_값은_DB_허용_값과_이름과_순서가_같다() {
		assertThat(Arrays.stream(SkipReason.values()).map(Enum::name).toList()).containsExactlyElementsOf(SKIP_REASONS);
	}

	@Test
	void LOOKUP_EXPIRED로_면제_판정을_넣을_수_있고_허용_값_밖은_막힌다() {
		long member = members.active();
		LocalDate week = LocalDate.of(2026, 1, 5);

		jdbc.update("insert into weekly_judgment (member_id, week_start, status, skip_reason, retry_count, corrected) "
				+ "values (?, ?, 'EXEMPT', 'LOOKUP_EXPIRED', 0, false)", member, week);
		assertThat(jdbc.queryForObject("select skip_reason from weekly_judgment where member_id = ? and week_start = ?",
				String.class, member, week)).isEqualTo("LOOKUP_EXPIRED");

		assertThatThrownBy(() -> jdbc.update("insert into weekly_judgment "
				+ "(member_id, week_start, status, skip_reason, retry_count, corrected) "
				+ "values (?, ?, 'EXEMPT', 'UNKNOWN', 0, false)", member, week.plusWeeks(1)))
				.isInstanceOf(DataIntegrityViolationException.class);
		jdbc.update("delete from weekly_judgment where member_id = ?", member);
	}

	@Test
	void team_invitation에_NULL_허용_invited_by가_생기고_회원_FK가_걸린다() {
		List<Map<String, Object>> columns = jdbc.queryForList("select column_name, is_nullable, data_type "
				+ "from information_schema.columns where table_schema = current_schema() and table_name = 'team_invitation' "
				+ "and column_name = 'invited_by'");
		assertThat(columns).hasSize(1);
		assertThat(columns.get(0).get("is_nullable")).isEqualTo("YES");
		assertThat(columns.get(0).get("data_type")).isEqualTo("bigint");

		String fk = jdbc.queryForObject("select pg_get_constraintdef(oid) from pg_constraint "
				+ "where conrelid = 'team_invitation'::regclass and conname = 'fk_ti_invited_by'", String.class);
		assertThat(fk).contains("FOREIGN KEY (invited_by) REFERENCES member(id)");
	}

}
