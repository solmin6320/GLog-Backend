package com.jandilog.common.pagination;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;

import org.junit.jupiter.api.Test;

import com.jandilog.common.exception.ApiException;

class TimeIdCursorTest {

	@Test
	void 만든_커서를_다시_읽는다() {
		TimeIdCursor cursor = new TimeIdCursor(LocalDateTime.of(2027, 1, 2, 3, 4, 5), 9);

		assertThat(TimeIdCursor.parse(cursor.encode())).isEqualTo(cursor);
	}

	@Test
	void 커서가_없으면_모든_행보다_앞이다() {
		assertThat(TimeIdCursor.parse(null).time()).isBefore(LocalDateTime.of(2000, 1, 1, 0, 0));
		assertThat(TimeIdCursor.parse("").id()).isZero();
	}

	@Test
	void 읽을_수_없는_커서는_입력_오류다() {
		for (String raw : new String[] { "2027-01-02T00:00:00", "2027-01-02T00:00:00|x", "어제|1", "1|2|3",
				"+999999999-01-01T00:00:00|1" }) {
			assertThatThrownBy(() -> TimeIdCursor.parse(CursorCodec.encode(raw))).as(raw)
					.isInstanceOf(ApiException.class);
		}
	}

}
