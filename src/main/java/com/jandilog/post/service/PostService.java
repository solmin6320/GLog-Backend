package com.jandilog.post.service;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.bson.types.ObjectId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.jandilog.common.cache.TimedCache;
import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.pagination.CursorCodec;
import com.jandilog.common.pagination.PageSlice;
import com.jandilog.common.time.TimeZones;
import com.jandilog.post.domain.Post;
import com.jandilog.post.domain.PostSections;
import com.jandilog.post.domain.PostType;
import com.jandilog.post.dto.CreatePostInput;
import com.jandilog.post.dto.PostPageResponse;
import com.jandilog.post.dto.PostResponse;
import com.jandilog.post.dto.TagCount;
import com.jandilog.post.dto.UpdatePostInput;
import com.jandilog.post.repository.CommentRepository;
import com.jandilog.post.repository.PostRepository;
import com.jandilog.post.repository.PostSearchCondition;
import com.jandilog.team.service.TeamAccessService;

// 게시판 글 작성·수정·삭제·상세·목록 (기능명세서 3장).
// 쓰기는 MongoDB를 먼저, post_index를 나중에 쓴다. 분산 트랜잭션은 쓰지 않고, 색인 쓰기가 실패하면
// 방금 쓴 MongoDB 변경을 되돌려 두 곳이 어긋나지 않게 한다 (DB명세서 4-1)
@Service
@EnableConfigurationProperties(PostReadCacheProperties.class)
public class PostService {

	static final int PAGE_SIZE = CursorCodec.PAGE_SIZE;
	private static final int POPULAR_TAG_LIMIT = 10;
	// 태그 줄의 '최근' 기간: 오늘 포함 30일
	private static final int POPULAR_TAG_RECENT_DAYS = 30;
	// 저장해 두는 검색 조건 수 상한
	private static final int READ_CACHE_MAX_ENTRIES = 1_000;

	private static final Logger log = LoggerFactory.getLogger(PostService.class);

	private final PostRepository postRepository;
	private final PostIndexService postIndexService;
	private final CommentRepository commentRepository;
	private final TeamAccessService teamAccess;
	private final TransactionTemplate transaction;
	private final Clock clock;
	// 조건별 글 수와 종류별 인기 태그. 둘 다 글을 많이 읽어서 잠깐 저장해 다시 쓴다
	private final TimedCache<PostSearchCondition, Integer> countCache;
	private final TimedCache<PostType, List<TagCount>> popularTagCache;

	public PostService(PostRepository postRepository, PostIndexService postIndexService,
			CommentRepository commentRepository, TeamAccessService teamAccess,
			PlatformTransactionManager transactionManager, Clock clock, PostReadCacheProperties readCache) {
		this.postRepository = postRepository;
		this.postIndexService = postIndexService;
		this.commentRepository = commentRepository;
		this.teamAccess = teamAccess;
		this.transaction = new TransactionTemplate(transactionManager);
		this.clock = clock;
		this.countCache = new TimedCache<>(readCache.ttl(), READ_CACHE_MAX_ENTRIES, clock);
		this.popularTagCache = new TimedCache<>(readCache.ttl(), READ_CACHE_MAX_ENTRIES, clock);
	}

	// 작성일(written_date)은 서버 저장 시각의 KST 날짜다. 클라이언트 시계는 쓰지 않는다 (E-27)
	public PostResponse create(long memberId, CreatePostInput input) {
		PostType type = input.type();
		String title = PostInputRules.title(input.title());
		PostSections sections = PostInputRules.sections(type, input.sections());
		List<String> tags = PostInputRules.tags(input.tags());
		List<String> commitUrls = PostInputRules.commitUrls(input.commitUrls());
		Long teamId = PostInputRules.teamId(input.teamId());

		Instant now = now();
		// ObjectId 시각을 서버 시계에 맞춰 _id 순서와 createdAt 순서가 같게 한다
		Post post = Post.create(new ObjectId(Date.from(now)), memberId, teamId, type, title, sections, tags, commitUrls,
				LocalDate.now(clock), now);

		// 팀 행 잠금을 쥔 채 Mongo와 post_index를 쓴다. 팀 삭제는 이 트랜잭션이 끝난 뒤 이 글까지 연결을 끊는다 (S2-01)
		boolean[] inserted = {false};
		try {
			return transaction.execute(status -> {
				// 지금 내가 소속인 삭제되지 않은 팀만 연결할 수 있다
				teamAccess.requireLinkable(teamId, memberId);
				postRepository.insert(post);
				inserted[0] = true;
				postIndexService.register(post);
				return PostResponse.from(post);
			});
		} catch (RuntimeException e) {
			if (inserted[0]) {
				undoCreate(post);
			}
			throw e;
		}
	}

	// 수정해도 작성일·종류는 그대로이고, 기록글 여부는 새 본문 기준으로 다시 계산한다 (Q-11).
	// 작성자 본인 또는 그 글이 연결된 팀의 현재 팀장이 고칠 수 있다 (기능명세서 2장, BD-04)
	// 같은 글의 수정은 post_index 행 잠금 안에서 읽고 쓴다. 동시 수정이 Mongo와 is_record를 서로 다른 순서로 쓰지 않게 한다
	public PostResponse update(long memberId, String postId, UpdatePostInput input) {
		String mongoPostId = parseId(postId).toHexString();
		Edit edit = new Edit();
		try {
			return transaction.execute(status -> {
				// 새로 연결할 수 있는 팀 행을 글 색인보다 먼저 잠근다 (S2-01)
				teamAccess.lockForLink(requestedTeamId(input));
				postIndexService.lockForEdit(mongoPostId);
				return updateLocked(memberId, postId, input, edit);
			});
		} catch (RuntimeException e) {
			// 커밋 실패처럼 잠금 안에서 되돌리지 못한 경우
			if (edit.previous != null && !edit.undone) {
				undoUpdate(edit.previous);
			}
			throw e;
		}
	}

	private PostResponse updateLocked(long memberId, String postId, UpdatePostInput input, Edit edit) {
		Post current = loadAlive(postId);
		requireEditor(current, memberId);

		String title = PostInputRules.title(input.title());
		PostSections sections = PostInputRules.sections(current.getType(), input.sections());
		List<String> tags = PostInputRules.tags(input.tags());
		List<String> commitUrls = PostInputRules.commitUrls(input.commitUrls());
		Long teamId = teamIdAfterEdit(current, memberId, input);

		Post replacement = current.edited(teamId, title, sections, tags, commitUrls, now());
		// 그 사이 삭제됐으면 바뀌지 않는다 (EX-BD04-02)
		Optional<Post> previous = postRepository.replaceIfAlive(replacement);
		if (previous.isEmpty()) {
			throw new ApiException(ErrorCode.POST_DELETED);
		}
		edit.previous = previous.get();
		try {
			postIndexService.sync(replacement);
		} catch (RuntimeException e) {
			undoUpdate(edit.previous);
			edit.undone = true;
			throw e;
		}
		return PostResponse.from(replacement);
	}

	// 수정 중 바꾸기 전 글과 되돌림 여부
	private static final class Edit {
		private Post previous;
		private boolean undone;
	}

	// 소프트 삭제: Mongo 글 · 댓글 deletedAt 먼저, post_index.deleted_at 나중. 댓글도 글과 같은 시각이다 (2026-12-10 결정)
	public void delete(long memberId, String postId) {
		Post current = loadAlive(postId);
		requireAuthor(current, memberId);

		Instant at = now();
		if (!postRepository.softDelete(current.getId(), at)) {
			throw new ApiException(ErrorCode.POST_DELETED);
		}
		try {
			commentRepository.softDeleteByPostId(current.getId(), at);
			postIndexService.markDeleted(current.getId().toHexString());
		} catch (RuntimeException e) {
			undoDelete(current, at);
			throw e;
		}
	}

	// 삭제된 글은 404가 아니라 삭제 안내(E-31), 없는 글은 404(E-53)
	public PostResponse get(String postId) {
		return PostResponse.from(loadAlive(postId));
	}

	// 최신순 커서 기반 20개. 검색어는 2~50자(E-61, E-63), 태그는 정확히 일치하는 글만
	public PostPageResponse list(PostType type, String tag, String query, String cursor) {
		PostSearchCondition condition = new PostSearchCondition(type, PostInputRules.tagFilter(tag),
				PostInputRules.searchTerms(query));
		ObjectId after = decodeCursor(cursor);

		// 한 건 더 읽어서 다음 페이지가 있는지 판단한다
		List<Post> rows = postRepository.findPage(condition, after, PAGE_SIZE + 1);
		PageSlice<Post> page = PageSlice.of(rows, last -> encodeCursor(last.getId()));
		return new PostPageResponse(page.rows().stream().map(PostResponse::from).toList(), page.nextCursor(),
				condition);
	}

	// 저장 시간 안에는 같은 조건의 건수를 다시 세지 않는다
	public int count(PostSearchCondition condition) {
		return countCache.get(condition, () -> (int) postRepository.count(condition));
	}

	// 태그 줄: 최근 30일(오늘 포함, KST 0시 기준, 최초 작성 시각) 글에서 많이 쓴 상위 10개, 모자라면 전체 기간에서 많이 쓴 순으로
	// 겹치지 않게 채운다. 같은 수는 이름순. count는 전체 기간에서 그 태그를 단 글 수 (기능명세서 3장, 2026-12-14)
	// 저장 시간 안에는 같은 종류를 다시 집계하지 않는다
	public List<TagCount> popularTags(PostType type) {
		return popularTagCache.get(type, () -> readPopularTags(type));
	}

	private List<TagCount> readPopularTags(PostType type) {
		Instant since = LocalDate.now(clock.withZone(TimeZones.KST)).minusDays(POPULAR_TAG_RECENT_DAYS - 1)
				.atStartOfDay(TimeZones.KST).toInstant();
		PostRepository.PopularTagRows rows = postRepository.popularTags(type, since, POPULAR_TAG_LIMIT);
		Map<String, TagCount> picked = new LinkedHashMap<>();
		for (PostRepository.TagUsage usage : rows.recent()) {
			picked.putIfAbsent(usage.tag(), new TagCount(usage.tag(), usage.total()));
		}
		for (PostRepository.TagUsage usage : rows.all()) {
			if (picked.size() >= POPULAR_TAG_LIMIT) {
				break;
			}
			picked.putIfAbsent(usage.tag(), new TagCount(usage.tag(), usage.total()));
		}
		return List.copyOf(picked.values());
	}

	// 지금 삭제되지 않은 글인가. 댓글 저장 뒤 글 삭제와 겹쳤는지 다시 볼 때 쓴다
	public boolean isAlive(ObjectId postId) {
		return postRepository.findById(postId).map(post -> !post.isDeleted()).orElse(false);
	}

	// 삭제되지 않은 글을 읽는다. 댓글 쓰기도 이 검사를 거친다
	public Post loadAlive(String postId) {
		Post post = postRepository.findById(parseId(postId)).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		if (post.isDeleted()) {
			throw new ApiException(ErrorCode.POST_DELETED);
		}
		return post;
	}

	// Mongo는 밀리초까지만 저장하므로 응답에 싣는 시각도 밀리초로 맞춘다
	private Instant now() {
		return clock.instant().truncatedTo(ChronoUnit.MILLIS);
	}

	static ObjectId parseId(String id) {
		if (id == null || !ObjectId.isValid(id)) {
			throw new ApiException(ErrorCode.NOT_FOUND);
		}
		return new ObjectId(id);
	}

	// 글이 연결된 팀의 현재 팀장인가. 댓글 수정 권한 판단에 쓴다.
	// 삭제된 글도 연결이 남아 있으면 true로 두어, 팀장에게는 이후 단계가 POST_DELETED로 알린다 (EX-BD03-02)
	public boolean isLinkedTeamLeader(ObjectId postId, long memberId) {
		return postRepository.findById(postId)
				.map(post -> teamAccess.isLeaderOfAliveTeam(post.getTeamId(), memberId)).orElse(false);
	}

	// 글 삭제는 작성자 본인만(팀장은 수정만 가능, 관리자 삭제는 관리자 모듈에서 따로 붙인다)
	private static void requireAuthor(Post post, long memberId) {
		if (!isAuthor(post, memberId)) {
			throw new ApiException(ErrorCode.FORBIDDEN);
		}
	}

	// 글 수정은 작성자 본인 또는 그 글이 연결된 팀의 현재 팀장만
	private void requireEditor(Post post, long memberId) {
		if (!isAuthor(post, memberId) && !teamAccess.isLeaderOfAliveTeam(post.getTeamId(), memberId)) {
			throw new ApiException(ErrorCode.FORBIDDEN);
		}
	}

	// 수정 뒤의 팀 연결. 작성자는 입력대로 바꿀 수 있고, 팀장은 남의 글의 팀 연결을 바꾸지 못한다
	// 잠금용으로만 읽는 입력의 팀 id. 형식이 틀리면 null이고 오류는 teamIdAfterEdit가 낸다
	private static Long requestedTeamId(UpdatePostInput input) {
		try {
			return PostInputRules.teamId(input.teamId());
		} catch (ApiException e) {
			return null;
		}
	}

	private Long teamIdAfterEdit(Post current, long memberId, UpdatePostInput input) {
		if (!isAuthor(current, memberId)) {
			// 입력의 teamId는 읽지 않고 기존 연결을 유지한다 (BD-04 ⑨ 비활성)
			return current.getTeamId();
		}
		Long teamId = PostInputRules.teamId(input.teamId());
		// 이미 연결된 팀을 그대로 두는 수정은 다시 검사하지 않는다(팀에서 나간 뒤에도 내용은 고칠 수 있게). 새로 연결하거나 바꿀 때만 소속을 본다
		if (teamId != null && !teamId.equals(current.getTeamId())) {
			teamAccess.requireLinkable(teamId, memberId);
		}
		return teamId;
	}

	private static boolean isAuthor(Post post, long memberId) {
		return post.getAuthorId() == memberId;
	}

	private void undoCreate(Post post) {
		try {
			postRepository.remove(post.getId());
		} catch (RuntimeException e) {
			log.error("post_index 쓰기 실패 뒤 새 글을 지우지 못했어요. 색인이 빠진 글이 남았어요. (postId={})",
					post.getId().toHexString(), e);
		}
	}

	private void undoUpdate(Post previous) {
		try {
			postRepository.restore(previous);
		} catch (RuntimeException e) {
			log.error("post_index 쓰기 실패 뒤 글을 원래대로 되돌리지 못했어요. 두 DB가 어긋났어요. (postId={})",
					previous.getId().toHexString(), e);
		}
	}

	private void undoDelete(Post post, Instant at) {
		try {
			commentRepository.clearDeletedByPostId(post.getId(), at);
			postRepository.clearDeleted(post.getId());
		} catch (RuntimeException e) {
			log.error("post_index 쓰기 실패 뒤 삭제 표시를 되돌리지 못했어요. 두 DB가 어긋났어요. (postId={})",
					post.getId().toHexString(), e);
		}
	}

	// 커서는 마지막 글의 ObjectId를 감싼 불투명 문자열. 관리자 게시물 목록도 같은 형식을 쓴다
	public static String encodeCursor(ObjectId lastId) {
		return CursorCodec.encode(lastId.toHexString());
	}

	// 커서가 없으면 null, 형식이 틀리면 잘못된 입력
	public static ObjectId decodeCursor(String cursor) {
		String hex = CursorCodec.decode(cursor);
		if (hex == null) {
			return null;
		}
		if (!ObjectId.isValid(hex)) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		return new ObjectId(hex);
	}

}
