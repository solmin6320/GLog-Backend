# 채팅 이미지 첨부(S3) 켜기

기능명세서 12장 '첨부'(2026-12-12 사용자 결정). `CHAT_S3_BUCKET`이 비어 있으면 첨부만 꺼지고(발급 시 `CHAT_ATTACHMENT_UNAVAILABLE`) 앱과 기존 채팅은 그대로 동작한다.
아래는 운영에서 첨부를 켤 때 사람이 AWS 콘솔(또는 CLI)에서 한 번 하는 일이다. 서버는 키를 저장하지 않고 EC2 인스턴스 역할로 S3를 부른다.

## 1. 버킷 만들기

- 리전: 서울(`ap-northeast-2`). 이름 예: `glog-chat-attachments-<임의 접미사>`
- 퍼블릭 액세스 차단: **4개 모두 켬**
- 객체 소유권: ACL 비활성화(버킷 소유자 강제)
- 기본 암호화: SSE-S3
- 버전 관리: **끔** (켜면 지운 객체가 이전 버전으로 남는다)

서버가 쓰는 키는 `chat/{teamId}/{channelId}/{uuid}` 하나뿐이다. 원래 파일 이름은 키에 넣지 않는다.

## 2. CORS

브라우저가 presigned 주소로 바로 PUT하고, 필요하면 GET한다. 버킷 → 권한 → CORS에 넣는다.

```json
[
  {
    "AllowedOrigins": ["https://glog-front.vercel.app"],
    "AllowedMethods": ["PUT", "GET"],
    "AllowedHeaders": ["content-type", "if-none-match"],
    "ExposeHeaders": ["ETag"],
    "MaxAgeSeconds": 3600
  }
]
```

- `Content-Length`는 브라우저가 파일 크기로 채우므로 허용 헤더에 넣지 않아도 된다.
- 웹 주소가 바뀌면 `AllowedOrigins`도 바꾼다(`WEB_BASE_URL`과 같은 값).
- 앱(네이티브)은 CORS를 거치지 않는다.

## 3. 인스턴스 역할 권한

EC2에 붙은 인스턴스 역할에 아래 인라인 정책을 더한다(`BUCKET`을 버킷 이름으로 바꾼다).

```json
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Sid": "ChatAttachmentObjects",
      "Effect": "Allow",
      "Action": ["s3:PutObject", "s3:GetObject", "s3:DeleteObject"],
      "Resource": "arn:aws:s3:::BUCKET/chat/*"
    },
    {
      "Sid": "ChatAttachmentList",
      "Effect": "Allow",
      "Action": "s3:ListBucket",
      "Resource": "arn:aws:s3:::BUCKET",
      "Condition": { "StringLike": { "s3:prefix": ["chat/*"] } }
    }
  ]
}
```

- `PutObject`: presigned PUT이 이 역할 이름으로 서명된다.
- `GetObject`: 보낼 때 크기 확인(HeadObject)·앞 16바이트 읽기, 그리고 보기 주소.
- `DeleteObject`: 메시지·채널·팀 삭제와 매일 정리(04:30). 여러 개 지우기(DeleteObjects)도 이 권한을 쓴다.
- `ListBucket`(chat/ 접두사만): 채널·팀 삭제 때 접두사째 지우기.
- 이 정책으로는 없는 객체를 확인하면 404가 아니라 403이 온다. 서버는 이것을 "올리지 않은 파일"로 보고 경고 로그를 남긴다.

## 4. 컨테이너에서 인스턴스 역할 쓰기

앱은 Docker 컨테이너 안에서 돈다. IMDSv2 응답이 컨테이너까지 닿도록 인스턴스 메타데이터 홉 제한을 2로 둔다.

- 콘솔: EC2 → 인스턴스 → 작업 → 인스턴스 설정 → 인스턴스 메타데이터 옵션 수정 → IMDSv2 필수, 홉 제한 **2**
- CLI(참고): `aws ec2 modify-instance-metadata-options --instance-id <id> --http-tokens required --http-put-response-hop-limit 2 --http-endpoint enabled`

## 5. 서버 설정

EC2의 `deploy/.env`에 넣고 앱을 다시 띄운다.

```
CHAT_S3_BUCKET=<버킷 이름>
CHAT_S3_REGION=ap-northeast-2
```

기동 로그에 `채팅 이미지 첨부를 켭니다. (region=ap-northeast-2)`가 나오면 켜진 것이다. 버킷이 비어 있으면 `CHAT_S3_BUCKET이 없어 채팅 이미지 첨부를 끕니다.`가 나온다.

## 6. 프론트 확인 사항

- 업로드: `createChatAttachmentUpload` → 받은 `uploadUrl`에 `requiredHeaders`를 그대로 실어 파일 본문을 PUT(5분 안). 412는 같은 주소로 이미 올라간 것이다.
- 보내기: `sendChatMessage(..., attachmentIds: [...])`, 4장까지.
- 보기 주소 도메인은 `https://<버킷>.s3.ap-northeast-2.amazonaws.com`이다. 웹 CSP에 `img-src`가 있으면 이 도메인을 더한다.
