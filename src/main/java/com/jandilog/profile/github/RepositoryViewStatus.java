package com.jandilog.profile.github;

// 레포 첫 화면 상태. 겹치면 IDENTITY_MISMATCH > NOT_LOADED > OK 순으로 하나만 낸다
public enum RepositoryViewStatus {
	OK,
	NOT_LOADED,
	IDENTITY_MISMATCH
}
