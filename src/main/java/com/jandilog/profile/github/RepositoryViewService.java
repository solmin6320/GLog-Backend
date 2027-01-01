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

// 레포 첫 화면과 레포 정보 조회 (기능명세서 8장 '사이트 안 레포 보기'). 캐시만 읽고 응답은 GitHub를 기다리지 않는다.
// 읽을 때마다 프로필 캐시의 본인 소유 공개 레포와 대조해 비공개로 바뀐 레포를 바로 닫는다
@Service
public class RepositoryViewService {

	private static final Logger log = LoggerFactory.getLogger(RepositoryViewService.class);

	private final MemberRepository memberRepository;
	private final GitHubProfileCacheService profileCache;
	private final RepositoryViewCacheService viewCache;
	private final RepositoryInfoCacheService infoCache;
	private final RepositoryOpenRefreshService openRefreshService;

	public RepositoryViewService(MemberRepository memberRepository, GitHubProfileCacheService profileCache,
			RepositoryViewCacheService viewCache, RepositoryInfoCacheService infoCache,
			RepositoryOpenRefreshService openRefreshService) {
		this.memberRepository = memberRepository;
		this.profileCache = profileCache;
		this.viewCache = viewCache;
		this.infoCache = infoCache;
		this.openRefreshService = openRefreshService;
	}

	public RepositoryView view(String memberId, String name) {
		Target target = target(memberId, name);
		if (target.identityMismatch()) {
			return RepositoryView.withoutContent(RepositoryViewStatus.IDENTITY_MISMATCH, name, null, null, false);
		}
		GitHubRepository repository = target.repository();
		if (repository == null) {
			return RepositoryView.withoutContent(RepositoryViewStatus.NOT_LOADED, name, null, null, false);
		}
		boolean refreshing = offerRefresh(target);
		RepositoryViewSnapshot snapshot = find(target.memberId(), repository);
		return snapshot == null ? RepositoryView.withoutContent(RepositoryViewStatus.NOT_LOADED, repository.name(),
				repository.nameWithOwner(), repository.url(), refreshing)
				: RepositoryView.of(repository, snapshot, refreshing);
	}

	private boolean offerRefresh(Target target) {
		try {
			return openRefreshService.offer(target.memberId(), target.githubId(), target.repository());
		}
		catch (DataAccessException e) {
			log.warn("레포 갱신을 맡기지 못했어요 memberId={} type={}", target.memberId(), e.getClass().getSimpleName());
			return false;
		}
	}

	// 레포 정보. 받지 못했거나 읽지 못하면 null
	public RepositoryInfo info(String memberId, String name) {
		Target target = target(memberId, name);
		if (target.repository() == null) {
			return null;
		}
		try {
			return infoCache.find(target.memberId(), target.repository().nameWithOwner()).orElse(null);
		}
		catch (DataAccessException e) {
			log.warn("레포 정보 캐시를 읽지 못했어요 memberId={} type={}", target.memberId(), e.getClass().getSimpleName());
			return null;
		}
	}

	// repository는 프로필 캐시가 없거나 아이디가 바뀌었으면 null
	private record Target(long memberId, Long githubId, boolean identityMismatch, GitHubRepository repository) {
	}

	// 활성 회원의 공개 레포 목록에 없으면 NOT_FOUND
	private Target target(String memberId, String name) {
		Member member = memberRepository.findById(InputRules.id(memberId))
				.filter(found -> found.getStatus() == MemberStatus.ACTIVE)
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		if (!RepositoryViewHttpClient.isRepositoryName(name)) {
			throw new ApiException(ErrorCode.NOT_FOUND);
		}
		// 옛 아이디 주소가 남의 것일 수 있어 주소도 주지 않는다
		if (profileCache.identityMismatch(member.getId(), member.getGithubLogin())) {
			return new Target(member.getId(), member.getGithubId(), true, null);
		}
		GitHubProfileSnapshot profile = profileCache.lookup(member.getId()).snapshot();
		if (profile == null) {
			return new Target(member.getId(), member.getGithubId(), false, null);
		}
		return new Target(member.getId(), member.getGithubId(), false, profile.data().repositories().stream()
				.filter(found -> found.name().equals(name))
				.findFirst()
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND)));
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
