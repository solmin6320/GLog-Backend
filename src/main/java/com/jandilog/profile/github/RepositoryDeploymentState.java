package com.jandilog.profile.github;

// 배포의 마지막 상태. GitHub의 대기 · 진행 상태는 IN_PROGRESS 하나로 묶는다
public enum RepositoryDeploymentState {

	SUCCESS, FAILURE, IN_PROGRESS, INACTIVE, UNKNOWN;

	// GitHub DeploymentStatusState. 없거나 모르는 값은 UNKNOWN
	static RepositoryDeploymentState of(String state) {
		return switch (state == null ? "" : state) {
			case "SUCCESS" -> SUCCESS;
			case "FAILURE", "ERROR" -> FAILURE;
			case "QUEUED", "PENDING", "IN_PROGRESS", "WAITING" -> IN_PROGRESS;
			case "INACTIVE" -> INACTIVE;
			default -> UNKNOWN;
		};
	}

}
