package com.jandilog.post.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.jandilog.post.domain.PostType;
import com.jandilog.testsupport.board.BoardIntegrationTest;

// 글 목록과 건수의 실행 계획이 {type, deletedAt, _id} 인덱스를 쓰는지 확인한다 (2026-12-26 사용자 결정)
class PostIndexPlanIntegrationTest extends BoardIntegrationTest {

	private static final String INDEX = "posts_type_deletedAt_id";
	private static final Instant BASE = Instant.parse("2032-01-01T00:00:00Z");

	private final Document filter = PostRepository.filter(new PostSearchCondition(PostType.DEVLOG, null, List.of()));

	// 삭제된 글을 더 최근에 둬서, 삭제 여부를 인덱스에서 거르지 못하는 계획이 더 많이 읽게 한다
	@BeforeEach
	void setUp() {
		long author = activeMember();
		List<Document> posts = new ArrayList<>();
		for (int i = 0; i < 300; i++) {
			Date at = Date.from(BASE.plusSeconds(i));
			posts.add(new Document("_id", new ObjectId(at)).append("authorId", author).append("type", "DEVLOG")
					.append("title", "계획 " + i).append("tags", List.of()).append("createdAt", at)
					.append("deletedAt", i < 100 ? null : at));
		}
		mongo.getCollection("posts").insertMany(posts);
	}

	@Test
	void 글_목록은_새_인덱스를_쓰고_따로_정렬하지_않는다() {
		List<Object> explained = explain(new Document("find", "posts").append("filter", filter)
				.append("sort", new Document("_id", -1)).append("limit", 21));

		assertThat(values(explained, "indexName")).containsOnly(INDEX);
		assertThat(values(explained, "stage")).doesNotContain("SORT", "COLLSCAN");
	}

	@Test
	void 글_목록_건수는_새_인덱스를_쓴다() {
		// countDocuments가 보내는 모양
		Document group = new Document("_id", 1).append("n", new Document("$sum", 1));
		List<Object> explained = explain(new Document("aggregate", "posts")
				.append("pipeline", List.of(new Document("$match", filter), new Document("$group", group)))
				.append("cursor", new Document()));

		assertThat(values(explained, "indexName")).containsOnly(INDEX);
		assertThat(values(explained, "stage")).doesNotContain("COLLSCAN");
	}

	private List<Object> explain(Document command) {
		Document result = mongo.executeCommand(new Document("explain", command).append("verbosity", "queryPlanner"));
		List<Object> plans = values(result, "winningPlan");
		assertThat(plans).as(result.toJson()).isNotEmpty();
		return plans;
	}

	// 문서 안 어디에 있든 그 이름의 값을 모은다
	private static List<Object> values(Object node, String name) {
		List<Object> found = new ArrayList<>();
		if (node instanceof Document document) {
			document.forEach((key, value) -> {
				if (key.equals(name)) {
					found.add(value);
				}
				found.addAll(values(value, name));
			});
		} else if (node instanceof List<?> list) {
			list.forEach(item -> found.addAll(values(item, name)));
		}
		return found;
	}

}
