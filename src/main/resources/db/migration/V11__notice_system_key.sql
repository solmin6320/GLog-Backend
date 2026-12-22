-- V11__notice_system_key.sql
-- 고정 공지가 두 건(잔디 인정 규칙 · 레포 보기와 저작권)이 되어 어느 공지인지 구분한다 (기능명세서 4장, 2026-12-14 사용자 결정).
-- 일반 공지는 NULL. 같은 고정 공지는 한 건만 있다. V10은 회원 관리가 쓴다.

ALTER TABLE notice ADD COLUMN system_key VARCHAR(40) NULL;

-- 지금까지 서버가 만든 고정 공지는 잔디 인정 규칙뿐이다. 제목은 관리자가 고칠 수 있어 보지 않는다
UPDATE notice SET system_key = 'GRASS_RULES'
 WHERE id = (SELECT MIN(id) FROM notice WHERE is_system);

ALTER TABLE notice
  ADD CONSTRAINT ck_notice_system_key CHECK (system_key IN ('GRASS_RULES','REPO_COPYRIGHT'));
ALTER TABLE notice
  ADD CONSTRAINT ck_notice_system_key_only_system CHECK (system_key IS NULL OR is_system);
ALTER TABLE notice ADD CONSTRAINT uk_notice_system_key UNIQUE (system_key);
