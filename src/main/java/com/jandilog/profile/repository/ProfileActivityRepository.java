package com.jandilog.profile.repository;

import static com.jandilog.common.time.TimeZones.KST;

import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.bson.Document;
import org.bson.types.ObjectId;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.aggregation.DateOperators;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Repository;

import com.jandilog.post.domain.Comment;
import com.jandilog.post.domain.Post;

// 프로필의 게시글 수 · 댓글 수 (DB명세서 4-5). post_index가 아니라 MongoDB를 직접 센다:
// post_index는 판정용 색인이라 집계 대상이 달라질 수 있고, 프로필에 보이는 수는 본문이 있는 글의 수여야 한다
@Repository
public class ProfileActivityRepository {

	private final MongoTemplate mongo;

	public ProfileActivityRepository(MongoTemplate mongo) {
		this.mongo = mongo;
	}

	// 삭제되지 않은 글 수
	public long countPosts(long authorId) {
		return mongo.count(Query.query(Criteria.where("authorId").is(authorId).and("deletedAt").isNull()), Post.class);
	}

	// 삭제되지 않은 댓글 수
	public long countComments(long authorId) {
		return mongo.count(Query.query(Criteria.where("authorId").is(authorId).and("deletedAt").isNull()),
				Comment.class);
	}

	// 활동 내역 그래프의 날짜별 댓글 수 (기능명세서 8장). 작성 시각의 KST 날짜로 from~to를 센다.
	// 지운 댓글과 지운 글(또는 없는 글)에 달린 댓글은 뺀다. 댓글 집계 1번 + 글 확인 1번
	public Map<LocalDate, Integer> countCommentsByDay(long authorId, LocalDate from, LocalDate to) {
		Instant start = from.atStartOfDay(KST).toInstant();
		Instant end = to.plusDays(1).atStartOfDay(KST).toInstant();
		Aggregation aggregation = Aggregation.newAggregation(
				Aggregation.match(Criteria.where("authorId").is(authorId).and("deletedAt").isNull()
						.and("createdAt").gte(start).lt(end)),
				Aggregation.project("postId")
						.and(DateOperators.DateToString.dateOf("createdAt").toString("%Y-%m-%d")
								.withTimezone(DateOperators.Timezone.valueOf(KST.getId())))
						.as("day"),
				Aggregation.group("postId", "day").count().as("count"));
		List<Document> rows = mongo.aggregate(aggregation, Comment.class, Document.class).getMappedResults();
		if (rows.isEmpty()) {
			return Map.of();
		}
		Set<ObjectId> postIds = new HashSet<>();
		rows.forEach(row -> postIds.add(row.get("_id", Document.class).getObjectId("postId")));
		Set<ObjectId> alive = alivePostIds(postIds);

		Map<LocalDate, Integer> counts = new HashMap<>();
		for (Document row : rows) {
			Document key = row.get("_id", Document.class);
			if (alive.contains(key.getObjectId("postId"))) {
				counts.merge(LocalDate.parse(key.getString("day")), row.getInteger("count"), Integer::sum);
			}
		}
		return counts;
	}

	private Set<ObjectId> alivePostIds(Set<ObjectId> postIds) {
		Query query = Query.query(Criteria.where("_id").in(postIds).and("deletedAt").isNull());
		query.fields().include("_id");
		Set<ObjectId> alive = new HashSet<>();
		mongo.find(query, Document.class, mongo.getCollectionName(Post.class))
				.forEach(post -> alive.add(post.getObjectId("_id")));
		return alive;
	}

}
