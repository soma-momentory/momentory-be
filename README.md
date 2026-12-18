<div align="center">

<img src="docs/images/app-icon.png" width="96" alt="모멘토리 앱 아이콘">

# 모멘토리

**AI 친구 바바와 대화하며 쓰는 일기 앱**

이 저장소는 iOS, Android 앱이 사용하는 Spring Boot API 서버입니다.

[![서비스 소개](https://img.shields.io/badge/서비스_소개-4F6F52?style=for-the-badge&logo=googlechrome&logoColor=white)](https://momentory.co.kr)
[![App Store](https://img.shields.io/badge/App_Store-0D96F6?style=for-the-badge&logo=apple&logoColor=white)](https://apps.apple.com/kr/app/id6804971733)
[![Google Play](https://img.shields.io/badge/Google_Play-34A853?style=for-the-badge&logo=googleplay&logoColor=white)](https://play.google.com/store/apps/details?id=kr.momentory.app)

[서비스 소개](#서비스-소개) | [주요 기능](#주요-기능) | [문제 해결 경험](#문제-해결-경험) | [서버 구조](#서버-구조) | [팀](#팀) | [로컬 실행](#로컬-실행)

</div>

<br>

## 서비스 소개

![모멘토리 하루 사용 흐름. 밤에는 바바와 나눈 대화가 일기가 되고 감정에 맞는 쉼터로 이어지며, 다음 날 아침에는 바바의 답장 편지가 도착합니다.](docs/images/momentory-diary-flow.jpg)

무엇부터 써야 할지 막막한 날에는 바바의 질문에 답하는 것부터 시작합니다. 바바가 대화를 일기 초안으로 정리하면 사용자가 고쳐 저장하고, 다음 날 아침에는 그 일기에 바바가 쓴 답장이 도착합니다.

<div align="center">

| 가입자 | AI 일기 | 회고 완료율 |
| :---: | :---: | :---: |
| **422명** | **747편** | **85.2%** |
| 2026년 9월 3일 ~ 11월 21일 | 11월 22일까지 누적 | 시작한 회고 447건 중 381건 |

</div>

## 주요 기능

### 바바와 회고

오늘 있었던 일을 이야기하면 바바가 답에 맞춰 다음 질문을 건넵니다. 캘린더를 연동하면 그날의 일정도 참고하고, 앱을 닫았다 돌아와도 대화가 이어집니다.

![바바와 회고 화면. 오늘 일정을 고르고 바바의 질문에 답하면서 감정과 바람을 차례로 고릅니다.](docs/images/feature-retrospect.jpg)

코드: [`retrospect`](src/main/java/com/momentory/retrospect), [`schedule`](src/main/java/com/momentory/schedule)

### 일기와 보관함

대화로 만든 초안을 고치거나 처음부터 직접 씁니다. 지난 일기와 그날의 감정은 보관함에서 다시 보고 수정합니다.

<p>
  <img src="docs/images/feature-diary.jpg" width="39.5%" alt="일기 화면. 대화로 정리된 일기와 직접 쓰는 일기입니다.">
  <img src="docs/images/feature-archive.jpg" width="59.5%" alt="보관함 화면. 달력과 목록, 감정 필터, 일기 상세입니다.">
</p>

코드: [`diary`](src/main/java/com/momentory/diary)

### 쉼터

일기에 남긴 감정에 맞춰 쉬는 방법을 추천받습니다. 명상이나 감각연못처럼 짧게 쉬는 활동과, 걱정을 맡기거나 간직하고 싶은 순간을 남기는 활동이 있습니다.

<p>
  <img src="docs/images/feature-rest-recommend.jpg" width="49.5%" alt="감정에 맞춘 쉼 추천 시트와 쉼터 목록입니다.">
  <img src="docs/images/feature-rest-records.jpg" width="49.5%" alt="오늘의 보물함, 주간 행복, 소원 연꽃 화면입니다.">
</p>

![쉼터 활동 화면. 3분 명상, 감각연못, 걱정상자, 몸에 힘 빼기입니다.](docs/images/feature-rest-activities.jpg)

코드: [`restrecord`](src/main/java/com/momentory/restrecord), [`worry`](src/main/java/com/momentory/worry), [`treasure`](src/main/java/com/momentory/treasure), [`weeklyhappiness`](src/main/java/com/momentory/weeklyhappiness), [`wish`](src/main/java/com/momentory/wish)

### 다음 날 편지

아침에 어제 쓴 일기에 바바가 쓴 답장을 읽습니다.

<img src="docs/images/feature-letter.jpg" width="39.5%" alt="편지함과 다음 날 편지 화면입니다.">

코드: [`letter`](src/main/java/com/momentory/letter)

### 주간 리포트

한 주의 기록과 감정 변화, 괜찮았던 순간, 해낸 일을 공책처럼 넘기며 돌아봅니다.

![주간 리포트 화면. 표지, 바바가 본 한 주, 내가 남겼던 말, 감정과 있었던 일, 괜찮았던 순간, 해낸 일입니다.](docs/images/feature-report.jpg)

코드: [`report`](src/main/java/com/momentory/report)

### 바바 꾸미기

출석과 기록으로 모은 귤로 바바의 모자와 옷을 고릅니다. 꾸민 바바는 홈 화면에 나옵니다.

<img src="docs/images/feature-wardrobe.jpg" width="59.5%" alt="바바 꾸미기 화면. 첫 선물로 받은 귤, 모자와 옷 착용, 꾸민 바바가 나오는 홈입니다.">

코드: [`wardrobe`](src/main/java/com/momentory/wardrobe)

## 문제 해결 경험

| | 문제 | 결과 |
| :---: | --- | --- |
| [1](#1-외부-ai-호출을-트랜잭션에서-분리해-조회-p95를-4509ms에서-129ms로-단축) | AI 응답을 기다리는 회고가 DB 연결을 붙잡았습니다. | 프로필 조회 p95 **4,509ms → 12.9ms** |
| [2](#2-본문-변경-감지로-재저장-시-중복-ai-호출을-3회에서-0회로-제거) | 같은 일기를 다시 저장해도 AI 작업이 반복됐습니다. | 재저장 한 번에 AI 호출 **3회 → 0회** |
| [3](#3-쓰기-정지와-사본-대조로-데이터-유실-없이-aws에서-raspberry-pi로-이전) | DB를 복사하는 동안 쓴 일기가 사본에서 빠질 수 있었습니다. | **앱 주소를 유지한 채** AWS에서 Raspberry Pi로 이전 |

### 1. 외부 AI 호출을 트랜잭션에서 분리해 조회 p95를 4,509ms에서 12.9ms로 단축

외부 AI 호출을 DB 트랜잭션 밖으로 옮겨, 로컬 k6 시험에서 프로필 조회 p95를 **4,509ms에서 12.9ms**로 줄였습니다.

- **문제**: 회고를 읽을 때 시작한 트랜잭션을 AI 응답이 올 때까지 유지했습니다. 회고 10건이 동시에 AI를 기다리면 DB 연결 10개가 모두 묶여 다른 사용자의 프로필 조회까지 밀렸습니다.
- **해결**: 외부 AI 호출을 DB 트랜잭션 밖으로 옮겼습니다. 회고 상태를 읽으면 연결을 반환하고, AI가 답한 뒤 새 트랜잭션에서 회고 행을 잠그고 상태를 다시 읽습니다. 그사이 다른 요청이 회고를 바꿨다면 늦게 도착한 답변은 저장하지 않습니다.

<details>
<summary>시험 조건과 수치</summary>
<br>

두 버전 모두 DB 연결 10개, AI 대역 응답 5초로 설정하고 동시 회고 10건을 두 차례 재현했습니다.

| 지표 | 이전 | 이후 |
| --- | :---: | :---: |
| 프로필 조회 p95 | 4,509ms | 12.9ms |
| 프로필 조회 36건 중 1초를 넘긴 요청 | 16건 | 0건 |
| DB 연결을 기다리는 요청의 최댓값 | 10건 | 0건 |

회고 요청 자체의 p95는 AI 대역 응답 시간과 같은 약 5초였습니다.

</details>

구현과 테스트: [PR #139](https://github.com/soma-momentory/momentory-be/pull/139)

### 2. 본문 변경 감지로 재저장 시 중복 AI 호출을 3회에서 0회로 제거

본문이 실제로 바뀔 때만 후속 작업을 예약하도록 바꿔, 재저장 한 번에 일어나던 테스트 AI 호출을 직접 일기는 **1회에서 0회**, 미열람 편지가 있는 회고 일기는 **3회에서 0회**로 줄였습니다.

- **문제**: 저장한 일기를 같은 본문으로 다시 보내도 감정 분석과 편지 생성이 반복됐고, 사용자가 고친 감정도 덮어썼습니다.
- **해결**: 저장된 본문과 새 본문을 비교해 같으면 감정 분석과 편지 생성을 건너뜁니다. 같은 회고 일기에 동일한 수정 요청이 동시에 들어오면 해당 행을 잠근 뒤 본문을 비교하고, 수정 이벤트가 다시 도착해도 이미 재생성한 편지를 덮어쓰지 않습니다.

<details>
<summary>동시 요청 시험과 남은 한계</summary>
<br>

같은 수정 요청 두 건을 동시에 보낸 시험에서 예약되는 편지 작업이 2건에서 1건으로 줄었습니다.

첫 저장이 끝나기 전에 겹친 직접 일기 요청에는 중복 호출이 남아 있습니다. 위 수치는 테스트용 AI 호출 횟수이며 실제 청구액은 측정하지 않았습니다.

</details>

구현과 테스트: [PR #138](https://github.com/soma-momentory/momentory-be/pull/138) (재저장 처리), [PR #140](https://github.com/soma-momentory/momentory-be/pull/140) (동시 수정과 이벤트 재전달)

### 3. 쓰기 정지와 사본 대조로 데이터 유실 없이 AWS에서 Raspberry Pi로 이전

새 요청을 막은 뒤 만든 최종 사본을 두 장비에서 대조해, 일기를 한 편도 잃지 않고 **기존 앱 주소를 유지한 채** AWS에서 Raspberry Pi로 운영 환경을 옮겼습니다.

- **문제**: AWS에서 Raspberry Pi로 옮길 때, 운영 DB를 복사하는 동안 사용자가 일기를 쓰면 그 일기가 사본에서 빠질 수 있었습니다.
- **해결**: 새 요청을 잠시 막고 진행 중인 쓰기와 비동기 작업이 끝난 뒤 최종 사본을 만들었습니다. 이 사본을 Pi와 별도 장비에 각각 복원해 서로 대조했고, 일기와 그림의 소유 관계까지 확인한 뒤 트래픽을 Pi로 보냈습니다.

<details>
<summary>대조한 항목과 전환 뒤 운영</summary>
<br>

먼저 개발 DB를 복원하고 기존 소셜 계정으로 로그인해 과거 일기가 보이는지 확인했습니다. 운영 전환 때는 복원한 두 DB에서 테이블 39개, 시퀀스 26개, 외래 키 55개를 대조했고, 행 수만으로는 알 수 없는 그림과 일기의 연결도 따로 확인했습니다.

전환 후 새 일기는 Pi DB에 쌓입니다. 후속 배포에서 문제가 생기면 같은 DB를 유지하고 앱만 호환되는 직전 버전으로 되돌립니다. 운영 DB는 매시간 암호화해 백업하고, 별도 장비에도 6시간마다 사본을 받아 둡니다.

</details>

## 서버 구조

2026년 12월에 AWS ECS Fargate와 Amazon RDS에서 Raspberry Pi 5 한 대로 개발과 운영 환경을 옮겼습니다. 두 환경은 같은 장비를 쓰지만 앱 컨테이너, DB 볼륨, 내부망은 따로 둡니다.

### 운영 요청 경로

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

### 배포 경로

```mermaid
flowchart LR
    Merge["PR 병합"] --> CI["GitHub Actions 테스트"]
    CI -->|ARM64 이미지 발행| Registry["GHCR"]
    Registry -->|Pi가 이미지 Pull| Deploy["Pi 배포기"]
    Deploy -->|dev| Dev["개발 앱"]
    Deploy -->|main| Prod["운영 앱"]
```

`dev`에서 먼저 검증하고 `dev → main` PR로 운영에 올립니다. Pi는 병합 커밋과 이미지 digest가 맞는지 확인한 뒤 앱을 교체하며, 운영 앱을 바꿀 때는 새 요청을 잠시 막고 진행 중인 작업이 끝났는지 확인합니다. 이미지 발행 과정은 [워크플로](.github/workflows)에 있습니다.

### 기술 스택

| 구분 | 사용 기술 |
| --- | --- |
| API, 인증 | ![Java 21](https://img.shields.io/badge/Java_21-E76F00?style=flat-square&logo=openjdk&logoColor=white) ![Spring Boot 4.1](https://img.shields.io/badge/Spring_Boot_4.1-6DB33F?style=flat-square&logo=springboot&logoColor=white) ![Spring Security](https://img.shields.io/badge/Spring_Security-6DB33F?style=flat-square&logo=springsecurity&logoColor=white) |
| 데이터 | ![PostgreSQL 18](https://img.shields.io/badge/PostgreSQL_18-4169E1?style=flat-square&logo=postgresql&logoColor=white) ![pgvector](https://img.shields.io/badge/pgvector-4169E1?style=flat-square) ![Spring Data JPA](https://img.shields.io/badge/Spring_Data_JPA-6DB33F?style=flat-square&logo=spring&logoColor=white) ![Flyway](https://img.shields.io/badge/Flyway-CC0200?style=flat-square&logo=flyway&logoColor=white) |
| AI | ![Gemini API](https://img.shields.io/badge/Gemini_API-8E75B2?style=flat-square&logo=googlegemini&logoColor=white) |
| 배포 | ![GitHub Actions](https://img.shields.io/badge/GitHub_Actions-2088FF?style=flat-square&logo=githubactions&logoColor=white) ![Docker](https://img.shields.io/badge/Docker-2496ED?style=flat-square&logo=docker&logoColor=white) ![Raspberry Pi 5](https://img.shields.io/badge/Raspberry_Pi_5-A22846?style=flat-square&logo=raspberrypi&logoColor=white) ![Cloudflare Tunnel](https://img.shields.io/badge/Cloudflare_Tunnel-F38020?style=flat-square&logo=cloudflare&logoColor=white) ![Nginx](https://img.shields.io/badge/Nginx-009639?style=flat-square&logo=nginx&logoColor=white) |
| 모니터링 | ![Grafana Alloy](https://img.shields.io/badge/Grafana_Alloy-F46800?style=flat-square&logo=grafana&logoColor=white) ![Grafana Cloud](https://img.shields.io/badge/Grafana_Cloud-F46800?style=flat-square&logo=grafana&logoColor=white) |
| 테스트 | ![JUnit 5](https://img.shields.io/badge/JUnit_5-25A162?style=flat-square&logo=junit5&logoColor=white) ![Testcontainers](https://img.shields.io/badge/Testcontainers-17A6B2?style=flat-square) ![k6](https://img.shields.io/badge/k6-7D64FF?style=flat-square&logo=k6&logoColor=white) |

## 팀

AI·SW마에스트로 17기 **대추노노**

<div align="center">

| <img src="https://github.com/sanghyeon1225.png?size=200" width="120" alt="이상현"> | <img src="https://github.com/geun95.png?size=200" width="120" alt="정지은"> | <img src="https://github.com/hyeon0907.png?size=200" width="120" alt="김정현"> |
| :---: | :---: | :---: |
| **이상현**<br>[@sanghyeon1225](https://github.com/sanghyeon1225) | **정지은**<br>[@geun95](https://github.com/geun95) | **김정현**<br>[@hyeon0907](https://github.com/hyeon0907) |
| 팀장, 백엔드, 인프라 | AI, 데이터 | 프론트엔드, UX |
| 인증과 일기, 일정, 리포트 API<br>DB 설계와 캘린더 연동<br>배포 자동화와 모니터링 | 회고 질문과 프롬프트 설계<br>감정과 주제 분석<br>안전 필터링 | React Native 앱과 디자인 시스템<br>온보딩과 회고 화면<br>사용자 이용 데이터 분석 |

</div>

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
