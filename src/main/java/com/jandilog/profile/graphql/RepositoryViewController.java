package com.jandilog.profile.graphql;

import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

import com.jandilog.profile.github.RepositoryInfo;
import com.jandilog.profile.github.RepositoryView;
import com.jandilog.profile.github.RepositoryViewService;

// 레포 첫 화면과 레포 정보 조회 (기능명세서 8장 '사이트 안 레포 보기')
@Controller
public class RepositoryViewController {

	private final RepositoryViewService repositoryViewService;

	public RepositoryViewController(RepositoryViewService repositoryViewService) {
		this.repositoryViewService = repositoryViewService;
	}

	@QueryMapping
	@PreAuthorize("hasRole('MEMBER')")
	public RepositoryView repositoryView(@Argument String memberId, @Argument String name) {
		return repositoryViewService.view(memberId, name);
	}

	@QueryMapping
	@PreAuthorize("hasRole('MEMBER')")
	public RepositoryInfo repositoryInfo(@Argument String memberId, @Argument String name) {
		return repositoryViewService.info(memberId, name);
	}

}
