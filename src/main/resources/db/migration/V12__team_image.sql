-- V12__team_image.sql
-- 팀 이미지 (기능명세서 2장 '팀 이미지', DB명세서 1-2 · 1-22, 2026-12-27 사용자 결정).
-- 새 칸은 모두 NULL을 받아 이 칸을 모르는 예전 앱도 팀을 그대로 만들고 고친다.

ALTER TABLE team ADD COLUMN image_key VARCHAR(200) NULL;
-- 읽기 주소에 넣는 무작위 값
ALTER TABLE team ADD COLUMN image_token VARCHAR(64) NULL;
ALTER TABLE team ADD CONSTRAINT uk_team_image_token UNIQUE (image_token);
ALTER TABLE team
  ADD CONSTRAINT ck_team_image CHECK ((image_key IS NULL) = (image_token IS NULL));

-- 업로드 주소를 발급할 때 만든다. S3 키는 id로 정해진다: team/{team_id}/upload/{id}, 확정하면 team/{team_id}/image/{id}.
-- 확정해도 남기고, 두 파일을 모두 지운 뒤에 행을 지운다
CREATE TABLE team_image_upload (
  id                UUID PRIMARY KEY,
  team_id           BIGINT NOT NULL,
  member_id         BIGINT NOT NULL,
  content_type      VARCHAR(20) NOT NULL,
  size              INT NOT NULL,
  created_at        TIMESTAMP NOT NULL,
  -- 확정에 쓴 시각. 업로드 하나로 한 번만 확정한다
  used_at           TIMESTAMP NULL,
  -- 지금 쓰는 이미지의 업로드 파일을 매일 정리가 지운 시각. 있으면 다시 지우지 않는다
  upload_cleaned_at TIMESTAMP NULL,
  CONSTRAINT fk_tiu_team   FOREIGN KEY (team_id) REFERENCES team(id),
  CONSTRAINT fk_tiu_member FOREIGN KEY (member_id) REFERENCES member(id)
);
