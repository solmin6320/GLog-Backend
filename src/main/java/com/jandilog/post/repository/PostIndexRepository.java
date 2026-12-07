package com.jandilog.post.repository;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;

import com.jandilog.post.domain.PostIndex;

public interface PostIndexRepository extends JpaRepository<PostIndex, Long> {

	Optional<PostIndex> findByMongoPostId(String mongoPostId);

	// 글 수정 잠금. 같은 글의 수정을 줄 세워 Mongo 본문과 is_record를 같은 순서로 쓴다
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select p from PostIndex p where p.mongoPostId = :mongoPostId")
	Optional<PostIndex> findByMongoPostIdForUpdate(@Param("mongoPostId") String mongoPostId);

}
