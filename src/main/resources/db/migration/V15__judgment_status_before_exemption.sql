-- V15__judgment_status_before_exemption.sql
-- 면제 기간을 지우거나 다른 주로 옮기면 소급 면제한 판정을 되돌린다 (기능명세서 7장, DB명세서 1-6, 2027-01-02 사용자 결정).
-- 소급 면제로 바뀌기 전의 결과. 처음부터 면제여서 판정하지 않은 주는 NULL이고 되돌리지 않는다

ALTER TABLE weekly_judgment ADD COLUMN status_before_exemption VARCHAR(20) NULL
  CONSTRAINT ck_wj_before_exemption CHECK (status_before_exemption IN ('PASS','FAIL'));

-- 이미 면제 기간으로 소급 면제한 판정: 마지막 정정 결과, 그 주 경고가 있으면 미달,
-- 없으면 남아 있는 인증일 · 기록글 수(3일, 1개)로 채운다. 셋 다 없으면 처음부터 면제였던 주다
UPDATE weekly_judgment j
SET status_before_exemption = COALESCE(
  (SELECT c.after_status FROM judgment_correction c
   WHERE c.judgment_id = j.id AND c.after_status IN ('PASS','FAIL')
   ORDER BY c.id DESC LIMIT 1),
  CASE WHEN EXISTS (SELECT 1 FROM warning w WHERE w.member_id = j.member_id AND w.week_start = j.week_start) THEN 'FAIL'
       WHEN j.verified_days IS NULL OR j.record_count IS NULL THEN NULL
       WHEN j.verified_days >= 3 AND j.record_count >= 1 THEN 'PASS'
       ELSE 'FAIL' END)
WHERE j.status = 'EXEMPT' AND j.skip_reason = 'EXEMPTION_PERIOD';
