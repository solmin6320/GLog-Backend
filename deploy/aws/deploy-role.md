# 배포 역할과 SSM 문서

자동 배포(`.github/workflows/cd.yml`)가 쓰는 AWS 설정의 사본이다. 비밀값은 없다. 계정 ID와 인스턴스 ID는 적지 않는다.

## SSM 문서 `GLog-Deploy`

- 원본은 `glog-deploy-ssm.json`이다. 종류는 Command, 이름은 `GLog-Deploy`, 리전은 서울이다.
- EC2에서 돌 스크립트를 문서 안에 고정했다. 입력은 main에 있는 커밋 SHA 하나다.
- 저장소의 JSON을 고쳐도 AWS에는 반영되지 않는다. AWS 콘솔에서 새 버전을 만들고 기본 버전으로 지정한다.

## GitHub에 둔 값

`production` 환경에 둔다. 저장소 전체 설정에는 없다.

| 이름 | 종류 | 내용 |
|---|---|---|
| `AWS_DEPLOY_ROLE_ARN` | 비밀값(없으면 같은 이름의 변수) | 배포 역할 주소. 계정 번호가 들어 있어 비밀값으로 두면 공개 로그에서 가려진다 |
| `EC2_INSTANCE_ID` | 변수 | 배포할 EC2 |
| `DEPLOY_DOMAIN` | 변수 | 헬스체크할 주소 |

## 배포 역할의 신뢰 정책

GitHub Actions의 `production` 환경만 역할을 받는다. `sub`는 소유자·저장소 숫자 id가 들어간 형태 하나만 둔다.

```json
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Effect": "Allow",
      "Principal": {
        "Federated": "arn:aws:iam::<계정 ID>:oidc-provider/token.actions.githubusercontent.com"
      },
      "Action": "sts:AssumeRoleWithWebIdentity",
      "Condition": {
        "StringEquals": {
          "token.actions.githubusercontent.com:aud": "sts.amazonaws.com",
          "token.actions.githubusercontent.com:sub": "repo:solmin6320@282091421/GLog-Backend@1382889148:environment:production"
        }
      }
    }
  ]
}
```

## 배포 역할의 권한 정책

`AWS-RunShellScript`는 주지 않는다. 주면 역할을 받은 쪽이 EC2에서 아무 명령이나 root로 돌릴 수 있다.

```json
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Effect": "Allow",
      "Action": "ssm:SendCommand",
      "Resource": [
        "arn:aws:ssm:ap-northeast-2:<계정 ID>:document/GLog-Deploy",
        "arn:aws:ec2:ap-northeast-2:<계정 ID>:instance/<인스턴스 ID>"
      ]
    },
    {
      "Effect": "Allow",
      "Action": "ssm:GetCommandInvocation",
      "Resource": "*"
    }
  ]
}
```
