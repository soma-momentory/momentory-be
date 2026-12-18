<div align="center">

# 모멘토리 백엔드

**AI 친구 바바와 대화하며 쓰는 일기 앱, 모멘토리의 API 서버입니다.**

[![서비스 소개](https://img.shields.io/badge/서비스_소개-momentory.co.kr-4F6F52?style=flat-square)](https://momentory.co.kr)
[![App Store](https://img.shields.io/badge/App_Store-다운로드-0D96F6?style=flat-square&logo=apple&logoColor=white)](https://apps.apple.com/kr/app/id6804971733)
[![Google Play](https://img.shields.io/badge/Google_Play-다운로드-34A853?style=flat-square&logo=googleplay&logoColor=white)](https://play.google.com/store/apps/details?id=kr.momentory.app)

![Java 21](https://img.shields.io/badge/Java-21-E76F00?style=flat-square&logo=openjdk&logoColor=white)
![Spring Boot 4.1](https://img.shields.io/badge/Spring_Boot-4.1-6DB33F?style=flat-square&logo=springboot&logoColor=white)
![PostgreSQL 18](https://img.shields.io/badge/PostgreSQL-18-4169E1?style=flat-square&logo=postgresql&logoColor=white)
![Raspberry Pi 5](https://img.shields.io/badge/Raspberry_Pi-5-A22846?style=flat-square&logo=raspberrypi&logoColor=white)

![모멘토리 하루 사용 흐름. 밤에는 바바와 나눈 대화가 일기가 되고 감정에 맞는 쉼터로 이어지며, 다음 날 아침에는 바바의 답장 편지가 도착합니다.](docs/images/momentory-diary-flow.jpg)

[주요 기능](#주요-기능) | [문제 해결 사례](#문제-해결-사례) | [서버 구조](#서버-구조) | [팀](#팀) | [로컬 실행](#로컬-실행)

</div>

무엇부터 써야 할지 막막한 날에는 바바의 질문에 답하는 것부터 시작합니다. 바바가 대화를 일기 초안으로 정리하면 사용자가 고쳐 저장하고, 다음 날 아침에는 그 일기에 바바가 쓴 답장이 도착합니다.

| 가입자 | AI 일기 | 회고 완료율 |
| :---: | :---: | :---: |
| **422명** | **747편** | **85.2%** |
| 2026년 9월 3일 ~ 11월 21일 | 11월 22일까지 누적 | 시작한 회고 447건 중 381건 |

## 주요 기능

| 기능 | 앱에서 하는 일 | 코드 |
| --- | --- | --- |
| 바바와&nbsp;회고 | 오늘 있었던 일을 이야기하면 바바가 답에 맞춰 다음 질문을 건넵니다. 캘린더를 연동하면 일정도 참고하고, 앱을 닫았다 돌아와도 대화가 이어집니다. | [`retrospect`](src/main/java/com/momentory/retrospect) |
| 일기와&nbsp;보관함 | 대화로 만든 초안을 고치거나 처음부터 직접 씁니다. 지난 일기와 그날의 감정을 보관함에서 다시 보고 수정합니다. | [`diary`](src/main/java/com/momentory/diary) |
| 쉼터 | 일기에 남긴 감정에 맞춰 쉬는 방법을 추천받습니다. 걱정을 적어 맡겨 두거나 간직하고 싶은 순간을 남깁니다. | [`restrecord`](src/main/java/com/momentory/restrecord), [`worry`](src/main/java/com/momentory/worry), [`treasure`](src/main/java/com/momentory/treasure) |
| 다음&nbsp;날&nbsp;편지 | 아침에 어제 쓴 일기에 바바가 쓴 답장을 읽습니다. | [`letter`](src/main/java/com/momentory/letter) |
| 주간&nbsp;리포트 | 한 주의 기록과 감정 변화를 돌아봅니다. | [`report`](src/main/java/com/momentory/report) |

## 문제 해결 사례

| 문제 | 바꾼 점 | 확인한 결과 |
| --- | --- | --- |
| 회고 10건이 AI 응답을 기다리면 다른 사용자의 프로필 조회까지 밀렸습니다. | 외부 AI 호출을 DB 트랜잭션 밖으로 옮겼습니다. | 로컬 k6 시험에서 프로필 조회 p95가 **4,509ms에서 12.9ms**로 줄었습니다. |
| 저장한 일기를 같은 본문으로 다시 보내도 감정 분석과 편지 생성이 반복됐습니다. | 본문이 실제로 바뀔 때만 후속 작업을 예약합니다. | 재저장 한 번에 일어나던 테스트 AI 호출이 직접 일기는 **1회에서 0회**, 미열람 편지가 있는 회고 일기는 **3회에서 0회**로 줄었습니다. |
| 운영 DB를 복사하는 동안 사용자가 일기를 쓰면 사본에서 빠질 수 있었습니다. | 진행 중인 쓰기가 끝난 뒤 최종 사본을 만들어 두 장비에 각각 복원했습니다. | 일기와 그림의 소유 관계를 대조한 뒤 **기존 앱 주소를 유지한 채** Raspberry Pi로 전환했습니다. |

<details>
<summary><b>회고 트랜잭션을 나눈 뒤, 늦게 도착한 답변은 어떻게 처리할까?</b></summary>
<br>

이전에는 회고를 읽을 때 시작한 트랜잭션을 AI 응답이 올 때까지 유지했습니다. 지금은 회고 상태를 읽으면 연결을 반환하고, AI가 답한 뒤 새 트랜잭션에서 회고 행을 잠그고 상태를 다시 읽습니다. 그사이 다른 요청이 회고를 바꿨다면 늦게 도착한 답변은 저장하지 않습니다.

두 버전 모두 DB 연결 10개, AI 대역 응답 5초로 설정하고 동시 회고 10건을 두 차례 재현했습니다. 프로필 조회 36건 중 1초를 넘긴 요청은 16건에서 0건으로, DB 연결을 기다리는 요청의 최댓값은 10건에서 0건으로 줄었습니다. 회고 요청 자체의 p95는 약 5초였습니다.

구현과 테스트는 [PR #139](https://github.com/soma-momentory/momentory-be/pull/139)에 있습니다.

</details>

<details>
<summary><b>같은 사용자가 일기 저장을 두 번 누르면 어떻게 될까?</b></summary>
<br>

저장된 본문과 새 본문이 같으면 사용자가 고친 감정과 기존 편지를 그대로 둡니다. 같은 회고 일기에 동일한 수정 요청이 동시에 들어오면 해당 행을 잠근 뒤 본문을 비교합니다. 시험에서 두 요청이 예약하던 편지 작업은 2건에서 1건으로 줄었습니다. 수정 이벤트가 다시 도착해도 이미 재생성한 편지를 덮어쓰지 않습니다.

첫 저장이 끝나기 전에 겹친 직접 일기 요청에는 중복 호출이 남아 있습니다. 위 수치는 테스트용 AI 호출 횟수이며 실제 청구액은 측정하지 않았습니다.

재저장 처리는 [PR #138](https://github.com/soma-momentory/momentory-be/pull/138), 동시 수정과 이벤트 재전달은 [PR #140](https://github.com/soma-momentory/momentory-be/pull/140)에 있습니다.

</details>

<details>
<summary><b>이전 후에도 어제 쓴 일기와 그림이 그대로 있는지 어떻게 확인했을까?</b></summary>
<br>

먼저 개발 DB를 복원하고 기존 소셜 계정으로 로그인해 과거 일기를 확인했습니다. 운영 전환 때는 새 요청을 잠시 막고 쓰기와 비동기 작업이 끝난 뒤 최종 사본을 만들었습니다. Pi와 별도 장비에 복원한 두 DB에서 테이블 39개, 시퀀스 26개, 외래 키 55개를 대조했습니다. 행 수만으로는 알 수 없는 그림과 일기의 연결도 확인한 뒤 기존 주소의 트래픽을 Pi로 보냈습니다.

전환 후 새 일기는 Pi DB에 쌓입니다. 후속 배포에서 문제가 생기면 같은 DB를 유지하고 앱만 호환되는 직전 버전으로 되돌립니다. 운영 DB는 매시간 암호화해 백업하고, 별도 장비에도 6시간마다 사본을 받아 둡니다.

</details>

## 서버 구조

2026년 12월에 AWS ECS Fargate와 Amazon RDS에서 Raspberry Pi 5 한 대로 개발과 운영 환경을 옮겼습니다. 두 환경은 같은 장비를 쓰지만 앱 컨테이너, DB 볼륨, 내부망은 따로 둡니다.

**운영 요청 경로**

```mermaid
flowchart LR
    App["iOS, Android 앱"] --> CF["Cloudflare"]
    subgraph Pi["Raspberry Pi 5, 외장 SSD"]
        Tunnel["운영 Tunnel"] --> Nginx["Nginx"] --> API["Spring Boot API"]
        API --> DB[("PostgreSQL 18")]
    end
    CF --> Tunnel
    API -->|회고, 일기, 편지 생성| Gemini["Gemini API"]
```

**배포 경로**

```mermaid
flowchart LR
    Merge["PR 병합"] --> CI["GitHub Actions 테스트"]
    CI -->|ARM64 이미지 발행| Registry["GHCR"]
    Registry -->|Pi가 이미지 Pull| Deploy["Pi 배포기"]
    Deploy -->|dev| Dev["개발 앱"]
    Deploy -->|main| Prod["운영 앱"]
```

`dev`에서 먼저 검증하고 `dev → main` PR로 운영에 올립니다. Pi는 병합 커밋과 이미지 digest가 맞는지 확인한 뒤 앱을 교체하며, 운영 앱을 바꿀 때는 새 요청을 잠시 막고 진행 중인 작업이 끝났는지 확인합니다. 이미지 발행 과정은 [워크플로](.github/workflows)에 있습니다.

| 구분 | 사용 기술 |
| --- | --- |
| API, 인증 | Java 21, Spring Boot 4.1, Spring Security |
| 데이터 | Spring Data JPA, PostgreSQL 18, pgvector, Flyway |
| AI | Gemini API |
| 배포 | GitHub Actions, GHCR, Docker, Cloudflare Tunnel, Nginx |
| 모니터링 | Grafana Alloy가 수집한 지표로 Grafana Cloud에서 API와 DB 상태, 백업 지연을 확인합니다. |

## 팀

AI·SW마에스트로 17기 **대추노노**

| 팀원 | 역할 | 담당 |
| --- | --- | --- |
| 이상현 | 팀장, 백엔드, 인프라 | 프로젝트 일정 조율, 인증과 일기, 일정, 리포트 API, 캘린더 연동 서버 처리, DB 설계, 배포 자동화와 모니터링 |
| 정지은 | AI, 데이터 | 회고 질문과 프롬프트 설계, 감정과 주제 분석, 안전 필터링, 리포트 분석 로직 |
| 김정현 | 프론트엔드, UX | React Native 앱과 디자인 시스템, 온보딩과 회고 화면, 캘린더 동기화, 사용자 이용 데이터 분석 |

## 로컬 실행

JDK 21과 Docker가 필요합니다.

```sh
# 1. 로컬 설정 파일을 만들고 POSTGRES_PASSWORD와 JWT_SECRET을 채웁니다.
#    JWT 서명 키는 openssl rand -base64 32 로 만듭니다.
cp -n .env.local.example .env.local

# 2. 로컬 DB를 띄웁니다. 기본 포트는 5432입니다.
docker compose --env-file .env.local -f compose.local.yml up -d --wait

# 3. 서버를 실행합니다.
./gradlew bootRun
```

서버가 뜨면 [Swagger UI](http://localhost:8080/swagger-ui/index.html)에서 API를 확인합니다. 실제 소셜 로그인이나 Gemini 호출을 시험하려면 해당 서비스의 개발용 설정이 더 필요합니다.

전체 테스트는 `./gradlew clean check`로 실행하며, 통합 테스트에서는 Testcontainers가 별도 PostgreSQL을 띄웁니다. 관련 파일은 [빌드 설정](build.gradle.kts), [로컬 DB 구성](compose.local.yml), [테스트 코드](src/test/java/com/momentory)입니다.
