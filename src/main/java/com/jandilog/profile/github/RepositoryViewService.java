package com.jandilog.profile.github;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.validation.InputRules;
import com.jandilog.member.domain.Member;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.repository.MemberRepository;

// 레포 첫 화면 조회 (기능명세서 8장 '사이트 안 레포 보기'). 캐시만 읽고 GitHub는 부르지 않는다.
// 읽을 때마다 프로필 캐시의 본인 소유 공개 레포와 대조해 비공개로 바뀐 레포를 바로 닫는다
@Service
public class RepositoryViewService {

	private static final Logger log = LoggerFactory.getLogger(RepositoryViewService.class);

	private final MemberRepository memberRepository;
	private final GitHubProfileCacheService profileCache;
	private final RepositoryViewCacheService viewCache;

	public RepositoryViewService(MemberRepository memberRepository, GitHubProfileCacheService profileCache,
			RepositoryViewCacheService viewCache) {
		this.memberRepository = memberRepository;
		this.profileCache = profileCache;
		this.viewCache = viewCache;
	}

	public RepositoryView view(String memberId, String name) {
		Member member = memberRepository.findById(InputRules.id(memberId))
				.filter(found -> found.getStatus() == MemberStatus.ACTIVE)
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		if (!RepositoryViewHttpClient.isRepositoryName(name)) {
			throw new ApiException(ErrorCode.NOT_FOUND);
		}
		// 옛 아이디 주소가 남의 것일 수 있어 주소도 주지 않는다
		if (profileCache.identityMismatch(member.getId(), member.getGithubLogin())) {
			return RepositoryView.withoutContent(RepositoryViewStatus.IDENTITY_MISMATCH, name, null, null);
		}
		GitHubProfileSnapshot profile = profileCache.lookup(member.getId()).snapshot();
		if (profile == null) {
			return RepositoryView.withoutContent(RepositoryViewStatus.NOT_LOADED, name, null, null);
		}
		GitHubRepository repository = profile.data().repositories().stream()
				.filter(found -> found.name().equals(name))
				.findFirst()
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		RepositoryViewSnapshot snapshot = find(member.getId(), repository);
		return snapshot == null ? RepositoryView.withoutContent(RepositoryViewStatus.NOT_LOADED, repository.name(),
				repository.nameWithOwner(), repository.url()) : RepositoryView.of(repository, snapshot);
	}

	private RepositoryViewSnapshot find(long memberId, GitHubRepository repository) {
		try {
			return viewCache.find(memberId, repository.name())
					.filter(found -> found.nameWithOwner().equals(repository.nameWithOwner()))
					.orElse(null);
		}
		catch (DataAccessException e) {
			log.warn("레포 첫 화면 캐시를 읽지 못했어요 memberId={} type={}", memberId, e.getClass().getSimpleName());
			return null;
		}
	}

}
