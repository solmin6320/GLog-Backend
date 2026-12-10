-- V7__open_questions_1210.sql
-- 2026-12-10 결정 반영 (화면설계서 5-4-10 Q-14·Q-15·Q-20). V6(팀 채팅)과 겹치는 테이블은 없다.

-- Q-14: 개인 면제 승인·거절과 면제 기간 등록·수정·삭제를 admin_action_log에 남긴다. 기존 값은 그대로 두고 끝에 붙인다
ALTER TABLE admin_action_log DROP CONSTRAINT ck_aal_action;
ALTER TABLE admin_action_log
  ADD CONSTRAINT ck_aal_action CHECK (action IN ('REJECT_MEMBER','DELETE_POST','DELETE_COMMENT',
                                                 'FULFILL_PENALTY','CORRECT_JUDGMENT','RESTORE_WARNING',
                                                 'KICK_MEMBER','DELETE_TEAM','PROMOTE_ADMIN',
                                                 'APPROVE_PERSONAL_EXEMPTION','REJECT_PERSONAL_EXEMPTION',
                                                 'CREATE_EXEMPTION_PERIOD','UPDATE_EXEMPTION_PERIOD',
                                                 'DELETE_EXEMPTION_PERIOD'));

-- Q-15: 잔디 조회 한도를 넘어 판정할 수 없게 된 보류 주를 면제로 확정할 때의 사유
ALTER TABLE weekly_judgment DROP CONSTRAINT ck_wj_skip_reason;
ALTER TABLE weekly_judgment
  ADD CONSTRAINT ck_wj_skip_reason
  CHECK (skip_reason IN ('NO_TEAM','FIRST_WEEK','EXEMPTION_PERIOD','PERSONAL_EXEMPTION','LOOKUP_EXPIRED'));

-- Q-20: 아이디 초대를 보낸 사람(팀장 또는 시스템 관리자). 이 마이그레이션 전의 초대는 NULL
ALTER TABLE team_invitation ADD COLUMN invited_by BIGINT NULL;
ALTER TABLE team_invitation
  ADD CONSTRAINT fk_ti_invited_by FOREIGN KEY (invited_by) REFERENCES member(id);
