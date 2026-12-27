package com.jandilog.profile;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;

import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import com.jandilog.judgment.service.GrassCacheService;
import com.jandilog.judgment.service.GrassHistoryCacheService;
import com.jandilog.testsupport.admin.AdminIntegrationTest;

// 활동 내역 그래프 (기능명세서 8장, 2026-12-14 사용자 결정): 댓글 KST 날짜 집계와 지운 글·댓글 제외,
// 기록글 집계, 두 잔디 캐시 병합, 남의 조회는 GitHub를 부르지 않음
class ActivityLogIntegrationTest extends AdminIntegrationTest {

	private static final ZoneId KST = ZoneId.of("Asia/Seoul");
	// 2045-03-08 수요일 12:00 KST. 이번 주 03-06~03-12
	private static final LocalDate TODAY = LocalDate.of(2045, 3, 8);
	private static final LocalDate MONDAY = LocalDate.of(2045, 3, 6);
	private static final String MINE = """
			query($period: ActivityPeriod!) {
			  myActivityLog(period: $period) {
			    period from to today joinedOn grassStatus contributionsHidden grassFetchedAt
			    days { date contributionCount recordCount commentCount }
			    months { month contributionCount unknownDays recordCount commentCount }
			  }
			}
			""";
	private static final String MEMBER = """
			query($id: ID!, $period: ActivityPeriod!) {
			  memberActivityLog(memberId: $id, period: $period) {
			    period from to today joinedOn grassStatus contributionsHidden grassFetchedAt
			    days { date contributionCount recordCount commentCount }
			    months { month contributionCount unknownDays recordCount commentCount }
			  }
			}
			""";

	private final List<Long> touched = new ArrayList<>();
	private final List<String> extraKeys = new ArrayList<>();

	@BeforeEach
	void fixClock() {
		clock.fixAt(TODAY.atTime(12, 0).atZone(KST).toInstant());
	}

	@AfterEach
	void removeGrassKeys() {
		touched.forEach(id -> redis.delete(List.of(GrassCacheService.key(id, TODAY),
				GrassCacheService.key(id, TODAY.minusDays(1)), GrassHistoryCacheService.key(id))));
		if (!extraKeys.isEmpty()) {
			redis.delete(extraKeys);
		}
	}

	private long member() {
		long id = activeMember();
		touched.add(id);
		return id;
	}

	private JsonNode mine(long memberId, String period) {
		return dataOf(asMember(memberId, MINE, Map.of("period", period))).path("myActivityLog");
	}

	private JsonNode of(long viewer, long target, String period) {
		return dataOf(asMember(viewer, MEMBER, Map.of("id", Long.toString(target), "period", period)))
				.path("memberActivityLog");
	}

	private static JsonNode day(JsonNode log, LocalDate date) {
		for (JsonNode day : log.path("days")) {
			if (day.path("date").asString().equals(date.toString())) {
				return day;
			}
		}
		throw new AssertionError("날짜가 없어요 " + date);
	}

	private ObjectId post(long authorId, boolean deleted) {
		ObjectId id = new ObjectId();
		Document post = new Document("_id", id).append("authorId", authorId).append("title", "글")
				.append("createdAt", new Date()).append("deletedAt", deleted ? new Date() : null);
		mongo.insert(post, "posts");
		return id;
	}

	private void comment(ObjectId postId, long authorId, LocalDateTime kst, boolean deleted) {
		Date createdAt = Date.from(kst.atZone(KST).toInstant());
		Document comment = new Document("_id", new ObjectId()).append("postId", postId).append("authorId", authorId)
				.append("content", "댓글").append("createdAt", createdAt).append("updatedAt", createdAt)
				.append("deletedAt", deleted ? new Date() : null);
		mongo.insert(comment, "comments");
	}

	// 캐시 JSON. from~to를 채우고 counts에 없는 날은 fill
	private void seed(String key, long memberId, LocalDate from, LocalDate to, int fill,
			Map<LocalDate, Integer> counts, LocalDateTime fetchedAt) {
		List<Map<String, Object>> days = new ArrayList<>();
		for (LocalDate date = from; !date.isAfter(to); date = date.plusDays(1)) {
			days.add(Map.of("date", date.toString(), "count", counts.getOrDefault(date, fill)));
		}
		Map<String, Object> entry = Map.of("memberId", memberId, "from", from.toString(), "to", to.toString(),
				"fetchedAt", fetchedAt.toString(), "days", days);
		try {
			redis.opsForValue().set(key, objectMapper.writeValueAsString(entry), Duration.ofHours(1));
		}
		catch (JacksonException e) {
			throw new IllegalStateException("잔디 캐시 JSON 변환 실패", e);
		}
	}

	@Test
	@DisplayName("댓글은 작성 시각의 KST 날짜로 세고 지운 댓글·지운 글의 댓글·남의 댓글은 뺀다. 기록글은 지운 글을 뺀다")
	void countsCommentsAndRecordsByKstDay() {
		long me = member();
		long other = member();
		ObjectId alive = post(other, false);
		ObjectId deletedPost = post(other, true);
		comment(alive, me, MONDAY.atTime(23, 59, 59), false);
		comment(alive, me, MONDAY.plusDays(1).atStartOfDay(), false);
		comment(alive, me, MONDAY.plusDays(1).atTime(9, 0), false);
		comment(alive, me, MONDAY.plusDays(1).atTime(10, 0), true);
		comment(deletedPost, me, MONDAY.plusDays(1).atTime(11, 0), false);
		comment(alive, other, MONDAY.plusDays(1).atTime(12, 0), false);
		// 이번 주 밖(지난 주 일요일 23:59:59)
		comment(alive, me, MONDAY.minusDays(1).atTime(23, 59, 59), false);
		data.postIndexRecord(me, MONDAY);
		data.postIndexRecord(me, MONDAY);
		data.postIndexRecord(me, MONDAY.plusDays(2));
		jdbc.update("update post_index set deleted_at = ? where author_id = ? and written_date = ?",
				TODAY.atTime(9, 0), me, MONDAY.plusDays(2));

		JsonNode week = mine(me, "THIS_WEEK");

		assertThat(week.path("period").asString()).isEqualTo("THIS_WEEK");
		assertThat(week.path("from").asString()).isEqualTo("2045-03-06");
		assertThat(week.path("to").asString()).isEqualTo("2045-03-12");
		assertThat(week.path("today").asString()).isEqualTo("2045-03-08");
		assertThat(week.path("days")).hasSize(7);
		assertThat(day(week, MONDAY).path("commentCount").asInt()).isEqualTo(1);
		assertThat(day(week, MONDAY.plusDays(1)).path("commentCount").asInt()).isEqualTo(2);
		assertThat(day(week, MONDAY).path("recordCount").asInt()).isEqualTo(2);
		assertThat(day(week, MONDAY.plusDays(2)).path("recordCount").asInt()).isZero();

		// 남이 봐도 같은 수
		JsonNode seen = of(other, me, "THIS_WEEK");
		assertThat(day(seen, MONDAY).path("commentCount").asInt()).isEqualTo(1);
		assertThat(day(seen, MONDAY.plusDays(1)).path("commentCount").asInt()).isEqualTo(2);
		// 올해의 3월은 지난 주 일요일 댓글까지 더한다
		JsonNode march = of(other, me, "THIS_YEAR").path("months").get(2);
		assertThat(march.path("month").asString()).isEqualTo("2045-03");
		assertThat(march.path("commentCount").asInt()).isEqualTo(4);
		assertThat(march.path("recordCount").asInt()).isEqualTo(2);
	}

	@Test
	@DisplayName("기여는 2주 캐시와 전체 이력 캐시를 합치고 같은 날은 더 최근 값이며 오늘 뒤는 null이다")
	void mergesGrassCaches() {
		// 2045-03-22 수요일. 2주 캐시는 03-13부터라 03-01~03-12는 전체 이력에서만 온다
		LocalDate today = LocalDate.of(2045, 3, 22);
		clock.fixAt(today.atTime(12, 0).atZone(KST).toInstant());
		long me = member();
		long viewer = member();
		LocalDate lastMonday = GrassCacheService.defaultFrom(today);
		extraKeys.add(GrassCacheService.key(me, today));
		seed(GrassCacheService.key(me, today), me, lastMonday, today, 2, Map.of(), today.atTime(11, 0));
		seed(GrassHistoryCacheService.key(me), me, LocalDate.of(2045, 3, 2), today, 5, Map.of(), today.atTime(6, 0));

		JsonNode week = of(viewer, me, "THIS_WEEK");
		JsonNode march = of(viewer, me, "THIS_YEAR").path("months").get(2);

		assertThat(lastMonday).isEqualTo(LocalDate.of(2045, 3, 13));
		assertThat(day(week, today).path("contributionCount").asInt()).isEqualTo(2);
		assertThat(day(week, today.plusDays(1)).path("contributionCount").isNull()).isTrue();
		// 전체 이력에서만 온 03-02~03-12는 5씩, 03-13~03-22는 더 최근인 2주 캐시의 2씩
		assertThat(march.path("contributionCount").asInt()).isEqualTo(11 * 5 + 10 * 2);
		assertThat(march.path("unknownDays").asInt()).isZero();
		assertThat(week.path("grassStatus").asString()).isEqualTo("OK");
		assertThat(week.path("contributionsHidden").asBoolean()).isFalse();
		assertThat(week.path("grassFetchedAt").asString()).isEqualTo("2045-03-22T11:00:00");
		assertThat(grassClient.calls()).isZero();
	}

	@Test
	@DisplayName("남의 활동 내역은 캐시가 없어도 GitHub를 부르지 않고, 내 것은 프로필처럼 한 번 채운다")
	void fillsOnlyMine() {
		long me = member();
		long target = member();

		JsonNode other = of(me, target, "THIS_WEEK");
		assertThat(grassClient.calls()).isZero();
		assertThat(other.path("grassStatus").asString()).isEqualTo("NOT_LOADED");
		assertThat(other.path("grassFetchedAt").isNull()).isTrue();
		assertThat(other.path("joinedOn").isNull()).isTrue();
		for (JsonNode day : other.path("days")) {
			assertThat(day.path("contributionCount").isNull()).isTrue();
		}

		JsonNode mine = mine(me, "THIS_WEEK");
		assertThat(grassClient.calls()).isEqualTo(1);
		assertThat(mine.path("grassStatus").asString()).isEqualTo("OK");
		// 2주 캐시만 채웠으므로 가입일은 모른다
		assertThat(mine.path("joinedOn").isNull()).isTrue();
		assertThat(day(mine, TODAY).path("contributionCount").asInt()).isEqualTo(1);
		assertThat(day(mine, TODAY.plusDays(1)).path("contributionCount").isNull()).isTrue();
	}

	@Test
	@DisplayName("기여 합이 0인데 이번 주 기록글이 있으면 남이 봐도 CONTRIBUTIONS_HIDDEN이다")
	void contributionsHidden() {
		long me = member();
		long viewer = member();
		seed(GrassCacheService.key(me, TODAY), me, GrassCacheService.defaultFrom(TODAY), TODAY, 0, Map.of(),
				TODAY.atTime(11, 0));
		data.postIndexRecord(me, MONDAY);

		JsonNode log = of(viewer, me, "THIS_WEEK");

		assertThat(log.path("grassStatus").asString()).isEqualTo("CONTRIBUTIONS_HIDDEN");
		assertThat(log.path("contributionsHidden").asBoolean()).isTrue();
		assertThat(day(log, MONDAY).path("contributionCount").asInt()).isZero();
	}

	private static final String YEAR = """
			query($id: ID!) {
			  a: myActivityLog(period: THIS_YEAR) { ...Log }
			  b: memberActivityLog(memberId: $id, period: THIS_YEAR) { ...Log }
			}
			fragment Log on ActivityLog {
			  period from to today joinedOn grassStatus contributionsHidden grassFetchedAt grassRefreshing
			  days { date contributionCount recordCount commentCount }
			  months { month contributionCount unknownDays recordCount commentCount }
			}
			""";

	@Test
	@DisplayName("올해는 달별 합계로 낸다. 모든 필드를 두 번 불러도 복잡도 한도 안이고 남이 봐도 같은 수다")
	void yearByMonth() {
		long me = member();
		long viewer = member();
		// 2045-02-27 가입, 전체 이력은 어제까지
		seed(GrassHistoryCacheService.key(me), me, LocalDate.of(2045, 2, 27), TODAY.minusDays(1), 2, Map.of(),
				TODAY.atTime(6, 0));
		ObjectId alive = post(viewer, false);
		// KST 1월 1일 00:00은 올해, 그 직전은 작년
		comment(alive, me, LocalDate.of(2045, 1, 1).atStartOfDay(), false);
		comment(alive, me, LocalDate.of(2044, 12, 31).atTime(23, 59, 59), false);
		comment(alive, me, LocalDate.of(2045, 1, 31).atTime(23, 59, 59), false);
		comment(alive, me, LocalDate.of(2045, 2, 1).atStartOfDay(), false);
		data.postIndexRecord(me, LocalDate.of(2045, 1, 1));
		data.postIndexRecord(me, TODAY);

		JsonNode both = dataOf(asMember(viewer, YEAR, Map.of("id", Long.toString(me))));

		JsonNode log = both.path("b");
		assertThat(log.path("period").asString()).isEqualTo("THIS_YEAR");
		assertThat(log.path("from").asString()).isEqualTo("2045-01-01");
		assertThat(log.path("to").asString()).isEqualTo("2045-03-08");
		assertThat(log.path("joinedOn").asString()).isEqualTo("2045-02-27");
		assertThat(both.path("a").path("joinedOn").isNull()).isTrue();
		assertThat(log.path("days")).isEmpty();
		assertThat(log.path("grassRefreshing").asBoolean(true)).isFalse();
		assertThat(log.path("months")).hasSize(3);
		assertMonth(log.path("months").get(0), "2045-01", 0, 0, 1, 2);
		assertMonth(log.path("months").get(1), "2045-02", 4, 0, 0, 1);
		assertMonth(log.path("months").get(2), "2045-03", 14, 1, 1, 0);
		assertThat(both.path("a").path("months")).hasSize(3);
	}

	private static void assertMonth(JsonNode month, String name, int contributions, int unknown, int records,
			int comments) {
		assertThat(month.path("month").asString()).isEqualTo(name);
		assertThat(month.path("contributionCount").asInt(-1)).isEqualTo(contributions);
		assertThat(month.path("unknownDays").asInt(-1)).isEqualTo(unknown);
		assertThat(month.path("recordCount").asInt(-1)).isEqualTo(records);
		assertThat(month.path("commentCount").asInt(-1)).isEqualTo(comments);
	}

	@Test
	@DisplayName("없는 회원은 NOT_FOUND다")
	void unknownMember() {
		long me = member();

		assertThat(asMember(me, MEMBER, Map.of("id", "999999999999", "period", "THIS_WEEK")).errorCode())
				.isEqualTo("NOT_FOUND");
	}

}
