# Pick-Off App

픽오프는 축구·NBA·NFL·NHL 경기 결과를 포인트로 예측하는 웹 서비스입니다. 카카오나 Google 계정으로 처음 가입하면 1,000P를 받습니다. 경기 결과가 확정되면 홈의 **내 예측**에서 정산 내역을 확인합니다.

## 경기 예측과 운영

홈(`/`)의 경기 일정은 한국 시간 기준입니다. 기간·종목·리그·경기 상태를 골라 볼 수 있습니다. StatPal은 축구 6개 대회와 NBA·NFL·NHL의 일정과 결과를 제공합니다. NBA·NFL·NHL은 공급자가 제공하는 프리시즌 경기도 포함합니다. 자료가 있으면 축구 경기 상세 화면에 순위·맞대결·선발 명단을 표시합니다. 경기 상세에서 팀 로고와 게시된 배당도 확인합니다.

배당이 확인된 경기에서 예측을 받습니다. 기본 접수 시간은 경기 예정 시각 24시간 전부터 5분 전까지입니다.

| 경기 | 예측 기준 |
|---|---|
| 축구 | 정규시간의 홈 승·무승부·원정 승 |
| NBA | 연장을 포함한 최종 승자 |
| NFL | 연장을 포함한 최종 승자. 공식 최종 무승부면 투입 포인트 전액 반환 |
| NHL | 연장과 승부치기를 포함한 최종 승자 |

50P 지원은 사용 가능 포인트와 실제 정산·환불 전 투입 포인트의 합이 10P 이하인 회원에게 24시간마다 한 번 제공됩니다.

운영자는 `/ops`에서 수동 경기와 배당을 관리합니다. 빅매치 예약 기능에서는 접속이 몰릴 경기의 트래픽을 AWS EKS로 보낼 시간을 정합니다. 온프레미스와 EKS에서 예약 내역을 확인할 수 있으며 등록과 변경은 예약 기능을 켠 EKS 앱이 처리합니다. 홈과 운영자 화면 하단에서 응답한 환경(`APP_SITE`)과 앱 버전(`APP_VERSION`)을 확인할 수 있습니다. [운영자 API](src/main/java/io/pickoff/app/operations/controller/OperationsController.java)

## 로컬 실행

### 준비할 것

| 준비물 | 필요한 이유 |
|---|---|
| Eclipse Temurin `21.0.13.1+2` | 로컬에서 앱을 빌드·실행하고 Gradle 테스트를 돌릴 때 사용합니다. `JAVA_HOME`을 이 JDK로 지정합니다. |
| MySQL 8.4 | 회원·경기·예측·포인트를 저장합니다. 로컬에 `pickoff` 데이터베이스와 접속 계정을 준비합니다. 이관 계정에는 스키마 변경과 임시 테이블 생성 권한이 필요합니다. |
| Valkey 8.1 | 로그인 세션과 조회 캐시를 저장하고 경기 수집 작업을 조정합니다. |
| StatPal API 키 | 서버가 경기 일정·배당·결과를 수집할 때 사용합니다. |
| 소셜 로그인 자격 증명 | 서버를 띄우려면 카카오 자격 증명이 필요합니다. Google 로그인도 기본으로 켜져 있습니다. |
| Docker | MySQL·Valkey 통합 테스트를 돌리거나 앱을 컨테이너 이미지로 빌드할 때 사용합니다. |

저장소의 Gradle Wrapper(`./gradlew`)가 Gradle 9.7.0과 Java 라이브러리를 준비합니다. 홈과 운영자 화면의 HTML·CSS·JavaScript도 같은 실행 JAR에 들어갑니다. [Gradle Wrapper 설정](gradle/wrapper/gradle-wrapper.properties)

### 설정하고 시작하기

1. 저장소 루트에 `.env`가 없으면 `.env.example`을 복사해 만듭니다. `APP_SITE=onprem`을 지정하고 MySQL·Valkey 접속 정보, StatPal 키와 계정 별칭, 로그인 자격 증명, 내부 점검용 토큰을 채웁니다. 캐시·세션·수집 키를 구분하는 `*_EPOCH`에도 로컬 값을 넣습니다. [환경 변수 예제](.env.example)

   - `DB_JDBC_URL`에는 `jdbc:mysql://127.0.0.1:3306/pickoff`처럼 MySQL 접속 주소를 넣습니다.
   - `PUBLIC_ORIGIN`에는 경로 없는 HTTPS 주소를 넣습니다. 카카오만 쓸 때는 `GOOGLE_LOGIN_ENABLED=false`를 추가합니다.
   - TLS 없이 실행한 로컬 Valkey에는 `SPRING_DATA_REDIS_SSL_ENABLED=false`를 지정합니다.

2. 아래 명령을 저장소 루트에서 실행합니다. `migrate`가 Flyway SQL을 적용해 MySQL 스키마를 준비합니다. 이관이 끝나면 `serve`가 웹 서버와 수집·정산 작업을 시작합니다.

   ```sh
   set -a
   . ./.env
   set +a

   ./gradlew bootJar &&
     APP_MODE=migrate "$JAVA_HOME/bin/java" -jar build/libs/pickoff-app-0.0.1-SNAPSHOT.jar &&
     APP_MODE=serve "$JAVA_HOME/bin/java" -jar build/libs/pickoff-app-0.0.1-SNAPSHOT.jar
   ```

3. 다른 터미널에서 `curl -i http://localhost:8080/readyz`를 실행합니다. `200`이 나오면 브라우저에서 [로컬 홈](http://localhost:8080/)을 엽니다.

로그인까지 확인할 때는 `PUBLIC_ORIGIN`과 같은 HTTPS 주소로 접속합니다. 로그인 제공자에는 그 주소 뒤에 `/api/v1/auth/{provider}/callback`을 붙인 전체 주소를 등록합니다.

컨테이너 이미지는 `docker build -t pickoff-app:local .`로 만듭니다. 컨테이너가 접속할 수 있는 MySQL·Valkey 주소를 지정하고 같은 이미지로 `migrate`와 `serve`를 순서대로 실행합니다. [Dockerfile](Dockerfile)

## 주요 라이브러리

| 라이브러리 | 앱에서 쓰는 곳 |
|---|---|
| Spring Boot 4.1.3 · Spring MVC | 웹 화면과 `/api/v1`의 REST API를 제공합니다. |
| Spring Security OAuth2 Client | 카카오·Google 소셜 로그인을 연결합니다. |
| Spring JDBC · MySQL Connector/J · Flyway | MySQL 데이터를 읽고 씁니다. Flyway는 `migrate` 실행 시 스키마를 갱신합니다. |
| Spring Data Redis | Valkey에서 로그인 세션과 캐시를 읽고 씁니다. |
| Spring RestClient · Apache HttpClient 5 | StatPal의 경기 일정·배당·결과를 가져옵니다. |
| Spring Boot Actuator · Micrometer | 준비 상태를 확인할 HTTP 엔드포인트와 Prometheus 지표를 제공합니다. |
| AWS SDK for Java | EKS에서 빅매치 예약 기능을 켜면 DynamoDB에 예약을 반영하고 EventBridge Scheduler에 전환 일정을 등록합니다. |

의존성과 버전은 [build.gradle](build.gradle)과 [gradle.lockfile](gradle.lockfile)에서 확인할 수 있습니다.

## 코드 위치

| 찾는 기능 | 위치 |
|---|---|
| 홈·운영자 화면 | [정적 화면 파일](src/main/resources/static/) |
| 경기 수집과 결과 판정 | [feed](src/main/java/io/pickoff/app/feed/) · [match](src/main/java/io/pickoff/app/match/) |
| 예측 접수·정산과 포인트 | [prediction](src/main/java/io/pickoff/app/prediction/) · [points](src/main/java/io/pickoff/app/points/) |
| 운영자 업무 | [operations](src/main/java/io/pickoff/app/operations/) |
| MySQL 스키마 변경 | [Flyway 이관 SQL](src/main/resources/db/migration/) |

테스트에서는 `contract` 프로필로 springdoc의 OpenAPI 문서를 생성해 API 요청·응답 형식을 확인합니다. [API 계약 테스트](src/test/java/io/pickoff/app/BusinessHttpContractTest.java)

## 테스트와 배포

| 확인할 내용 | 실행 명령 | 준비물 |
|---|---|---|
| 기본 JUnit 테스트 | `./gradlew test` | Temurin JDK |
| DB 이관·앱 기동 통합 테스트 | `./gradlew mysqlIntegrationTest` | Temurin JDK와 Docker. Testcontainers가 테스트용 MySQL과 Valkey를 띄웁니다. |
| 브라우저 화면 회귀 테스트 | `node --test src/test/frontend/home.test.mjs` | Node.js 22 이상과 Chrome 또는 Chromium |

PR에서는 `./gradlew --no-daemon clean test mysqlIntegrationTest bootJar`를 실행합니다. `main` 대상 PR에서는 Docker 이미지 빌드도 확인합니다. 테스트와 이미지 빌드의 제한 시간은 각각 30분입니다. [CI 워크플로](.github/workflows/ci.yml)

온프레미스 Kubernetes와 AWS EKS는 같은 앱을 실행합니다. 두 환경은 MySQL과 Valkey를 공유하므로 요청이 EKS로 넘어가도 같은 경기·포인트와 로그인 세션을 사용합니다.

`DEPLOY_ENABLED`가 `true`이면 `main`에 푸시할 때 GitHub Actions가 Amazon ECR에 이미지를 준비하고 매니페스트의 앱 버전을 바꿉니다. Argo CD는 각 환경에 변경을 반영합니다. EKS에서는 새 앱을 띄우기 전에 DB 이관 Job이 먼저 실행됩니다. [배포 워크플로](.github/workflows/deployment.yml) · [Kubernetes 매니페스트](https://github.com/<github_org>/project3-team02-pickoff-manifests) · [AWS 인프라](https://github.com/<github_org>/project3-team02-pickoff-infra)

포인트 지원의 기본값은 `true`입니다. 공유 DB의 V17 이관을 마치고 온프레미스와 EKS가 모두 `REPLENISHMENT` 원장 유형을 읽을 수 있을 때 기능을 켭니다. 두 조건을 충족하기 전에는 두 환경에 `POINTS_REPLENISHMENT_ENABLED=false`를 설정합니다. 지급 기록을 남긴 뒤 이전 앱으로 되돌릴 때는 해당 유형을 읽을 수 있는 V17 호환 버전을 사용합니다.

5분 빅매치 예약을 운영에서 받으려면 전환 Lambda가 먼저 5분 구간을 읽을 수 있어야 합니다. Lambda를 갱신한 뒤 공유 DB에 V18을 이관하고 앱을 배포합니다. [V18 이관 SQL](src/main/resources/db/migration/V18__big_match_five_minute_window.sql)

홈 화면은 Pretendard 1.3.9와 Alex Simpson의 경기장 사진을 사용합니다. [글꼴 라이선스](src/main/resources/static/assets/pickoff/PRETENDARD-LICENSE.txt) · [사진 출처](https://unsplash.com/photos/a-stadium-filled-with-lots-of-people-watching-a-soccer-game-bs2YWzTjD98)
