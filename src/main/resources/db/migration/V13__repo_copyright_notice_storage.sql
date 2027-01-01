-- V13__repo_copyright_notice_storage.sql
-- '레포 보기와 저작권' 고정 공지의 '보관:' 줄을 새 갱신 규칙에 맞춘다 (기능명세서 4장, 2027-01-01 사용자 결정).
-- 레포를 열 때도 다시 확인하고 레포 정보도 보관한다. 다른 줄과 제목 · 고정 여부는 그대로 둔다.

UPDATE notice
   SET content = regexp_replace(content, '^보관:[^\r\n]*',
         '보관: 서버는 프로필의 GitHub 목록과 회원 본인 레포의 첫 화면(README와 맨 위 파일 목록) · 레포 정보를 보관해요. 그 밖의 레포 · 프로젝트 내용은 보관하지 않아요. 하루에 한 번, 그리고 레포를 열 때 새로 확인해요. GitHub에서 비공개로 바꾸거나 지우면 그때 사라지고, 늦어도 하루 안에는 사라져요.', 'n'),
       updated_at = now() AT TIME ZONE 'Asia/Seoul'
 WHERE system_key = 'REPO_COPYRIGHT'
   AND content ~ '(?n)^보관:';
