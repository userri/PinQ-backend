# GraalVM 네이티브 이미지 스파이크 — 측정과 판정 (2026-12-08)

[운영 안정화 계획](../superpowers/specs/2026-12-05-ops-stability-design.md) D1 · P1-4 의 스파이크 결과. JVM 기준선은
[jvm-baseline-2026-12.md](jvm-baseline-2026-12.md). 브랜치 `claude/native-image-spike-f31353`.

## 0. 판정

채택 기준(계획 P1-4): **앱 RSS 200MB 이하, 기동 10초 이하, 기능 전부 동작.**

| 기준 | 결과 | 충족 |
|---|---|---|
| 앱 RSS ≤ 200MB | VmRSS 기동 직후 272~277MB, 부하 뒤 296MB. 힙 상한을 96MB 로 낮춰도 기동 직후 221MB, 크기 우선 빌드(`-Os`)도 255~259MB | **불충족** |
| 기동 ≤ 10초 | `Started in` 0.35~0.91초, 컨테이너 시작 → healthy 0.51~1.10초 (같은 하네스 JVM 9.05~10.26초) | 충족 |
| 기능 전부 동작 | 네이티브 결함 3건(§4 #2~#4)을 고친 뒤 확인한 항목은 전부 동작(§3). 카카오 · 구글 로그인은 실제 토큰이 없어 미확인 | 조건부 충족 |

**문자 그대로의 기준으로는 기각이다** — RSS 200MB 를 넘는다.

다만 넘는 부분의 성격이 JVM 과 다르다. 이 차이를 기준에 반영할지는 사용자 결정 사항이라 아래에 숫자만 둔다.

- 네이티브 VmRSS 의 약 절반(142~150MB)은 **실행 파일을 매핑한 파일 페이지**다(RssFile). 깨끗한 파일 페이지라 메모리가
  부족하면 커널이 스왑에 쓰지 않고 버리고, 다시 필요할 때 실행 파일에서 읽는다. 스왑에 써야 내보낼 수 있는 익명 메모리(RssAnon)는
  기동 직후 128~137MB, 부하 뒤 145MB 다.
- JVM 은 VmRSS 541~559MB 중 520~538MB 가 익명 메모리다(부하 뒤 575MB).
- 같은 이미지로 띄운 두 컨테이너는 파일 페이지를 공유한다(같은 inode 69146, 인스턴스당 PSS 197~198MB, 두 개 합계 약 396MB).
  **그러나 blue/green 배포 중에는 옛 이미지와 새 이미지의 실행 파일이 달라 공유되지 않는다.**

배포 중 메모리 추정(운영 842MB, MySQL 약 250MB — 운영 기준선 4절):

| | 앱 2개 익명 메모리 | 앱 2개 파일 페이지 | MySQL | 합계 |
|---|---|---|---|---|
| 네이티브 (부하 뒤 값) | 2 × 147 = 294MB | 2 × 149 = 298MB (회수 가능) | 250MB | 544MB + 회수 가능 298MB = 842MB |
| JVM (로컬 부하 뒤 값) | 2 × 575 = 1150MB | 2 × 21 = 42MB | 250MB | 1442MB |

기준을 "익명 메모리 200MB 이하"로 바꾸면 세 기준을 모두 충족한다. 이 경우에도 배포 중 840MB 는 842MB 에 붙어 있어 파일 페이지
회수(실행 파일 재읽기 = 디스크 읽기)가 일어날 것으로 본다. 스왑 쓰기는 지금(1442MB)보다 크게 줄어든다. 이 마지막 문장은 추정이고
운영에서 측정하지 않았다. 로컬 값은 스왑 압박이 없는 상태의 상주량이라 운영 RSS 와 직접 비교하지 않는다(§2.1).

## 1. 측정 환경

| | 값 |
|---|---|
| 로컬 하네스 | 맥(Apple Silicon, 8코어 · 16GB) Docker Desktop VM(linux/arm64, 8 CPU · 7.6GB). `spike/native/compose.yml` 의 MySQL 8.0 · Redis 7 |
| 앱 컨테이너 | `--cpus 2`(운영 B2ats_v2 = 2 vCPU), 메모리 제한 없음, prod 프로필, `ddl-auto=validate`, 힙 `-Xmx320m`, `TZ=Asia/Seoul` |
| JVM | `eclipse-temurin:17-jre`, `java -jar` (운영 Dockerfile.ci 와 같은 베이스) |
| 네이티브 | CI arm64 러너가 만든 실행 파일, `ubuntu:24.04` 베이스(`spike/native/Dockerfile.native`) |
| 데이터 | `spike/native/seed.sql`: 30일 × 5문항(퀴즈 150 · 보기 600). 부하 전에 오늘 5문항을 API 로 푼다 |
| 부하 | 엔드포인트 12개 × (첫 요청 1회 + 200회, 동시 4). `spike/native/measure.py` |

운영 VM 과 맥은 CPU · 디스크가 달라 **이 표의 숫자를 운영 숫자와 직접 비교하지 않는다.** 같은 하네스의 JVM 과 네이티브끼리만 비교한다.

## 2. 측정표 — JVM vs 네이티브 (같은 로컬 하네스)

### 2.1 기동 · 메모리 (각 3회)

| | JVM | 네이티브 |
|---|---|---|
| 컨테이너 시작 → `/actuator/health` 200 | 9.05 / 10.03 / 10.26초 | 0.65 / 0.51 / 1.10초 |
| `Started ... in` | 7.75 / 8.75 / 8.93초 | 0.46 / 0.35 / 0.91초 |
| 기동 직후 VmRSS | 541 / 549 / 559MB | 272 / 277 / 273MB |
| └ RssAnon / RssFile | 520~538 / 20MB | 131~137 / 140MB |
| 부하 뒤 VmRSS (3회째) | 596MB (Anon 575 · File 21) | 296MB (Anon 147 · File 149) |

네이티브는 최종 실행 파일(§4 수정 전부 포함, run 6 arm64)이다. 수정 도중 실행 파일(run 3)로도 3회 쟀고 healthy 0.55~0.88초,
기동 직후 271~280MB, 부하 뒤 295MB 로 차이가 없었다.

- JVM 값은 Hibernate 바이트코드 강화(§4-2)를 넣은 jar 다. 강화 전 jar 는 healthy 8.97 / 9.80 / 9.59초, 기동 직후 496 / 521 / 512MB,
  부하 뒤 556MB 였다.
- 운영 JVM 은 `Started in` 47.686초, RSS 127MB + 스왑 303MB = 약 430MB 다(운영 기준선 4절). 로컬 JVM 이 운영보다 큰 것은
  운영 VM 이 유휴 시 대부분을 스왑으로 내보내기 때문이고, 로컬은 스왑 압박이 없어 전량이 상주한다.

네이티브 힙 상한별 기동 직후 메모리 (1회씩):

| `-Xmx` | VmRSS | RssAnon | RssFile |
|---|---|---|---|
| 320m | 269MB | 130MB | 140MB |
| 160m | 234MB | 95MB | 140MB |
| 96m | 221MB | 82MB | 140MB |

### 2.2 응답 시간 (ms, 3회째 실행, 첫 요청 1회 · 이어서 200회 동시 4)

| API | JVM 첫 요청 | JVM p50 | JVM p95 | 네이티브 첫 요청 | 네이티브 p50 | 네이티브 p95 |
|---|---|---|---|---|---|---|
| `/api/app/config` | 7.1 | 7.2 | 54.1 | 2.5 | 2.2 | 5.7 |
| `/api/quizzes/today` | 19.4 | 23.8 | 84.4 | 4.3 | 5.8 | 7.5 |
| `/api/reviews/today` | 27.5 | 9.9 | 59.1 | 65.4 | 5.4 | 7.2 |
| `/api/reviews/garden` | 17.0 | 11.7 | 59.4 | 7.5 | 5.3 | 12.7 |
| `/api/users/me/stats` | 18.4 | 19.9 | 62.1 | 6.6 | 5.8 | 8.2 |
| `/api/users/me/grass` | 17.1 | 12.9 | 54.3 | 4.7 | 4.9 | 8.1 |
| `/api/users/me/concept-stats` | 43.0 | 6.2 | 34.8 | 5.3 | 3.6 | 5.6 |
| `/api/me/attempts` | 46.5 | 11.4 | 49.9 | 5.4 | 5.0 | 7.4 |
| `/api/me/wrong-notes` | 11.9 | 10.0 | 54.8 | 6.1 | 5.3 | 7.3 |
| `/api/bookmarks` | 6.0 | 5.0 | 16.1 | 2.9 | 3.2 | 5.5 |
| `/api/users/me/notification-settings` | 23.3 | 5.9 | 35.1 | 2.5 | 3.5 | 5.9 |
| `/api/admin/audit/counts` | 77.2 | 5.1 | 48.0 | 4.5 | 2.7 | 4.4 |

JVM 은 기동 직후라 JIT 컴파일 전 구간이 섞여 있다. 같은 프로세스를 오래 돌린 뒤의 JVM 응답 시간은 재지 않았다.

### 2.3 빌드 — GitHub Actions (측정 전용 워크플로 `.github/workflows/native-spike.yml`)

러너: amd64 = `ubuntu-latest`, arm64 = `ubuntu-24.04-arm`. 둘 다 4 vCPU · 16GB(native-image 는 메모리의 75.6% = 12.6GB 를 힙 상한으로 잡았다).

출처: 단계 시간은 GitHub API(`gh run view <id> --json jobs`)의 steps[].startedAt · completedAt 차이(초 단위 반올림)다.
Peak RSS · nativeTest 결과 · 캐시 적중은 같은 job 로그(`gh run view <id> --log --job <jobId>`)의 native-image 출력 · JUnit 요약 ·
Summary 단계의 `cache-hit` 값이다. 캐시는 `actions/setup-java` 의 Gradle 캐시이고, 키가 build.gradle 해시라 build.gradle 을 바꾼
1~3차는 모두 캐시 없이 돌았다. 모든 단계는 `--no-daemon` 이다.

| run | 커밋 | 아치 | 캐시 적중 | JVM test | JVM bootJar | nativeCompile | 그 Peak RSS | nativeTest | 그 Peak RSS | nativeTest 성공/실패 | job 전체 |
|---|---|---|---|---|---|---|---|---|---|---|---|
| [48015540436](https://github.com/userri/PinQ-backend/actions/runs/48015540436) | 2933a9a | amd64 | false | 1:49 | 0:25 | 8:31 | 9.13GB | 9:15 | 10.77GB | 59/180 | 20:29 |
| [48015540436](https://github.com/userri/PinQ-backend/actions/runs/48015540436) | 2933a9a | arm64 | false | 1:28 | 0:19 | 6:41 | 9.33GB | 7:27 | 10.03GB | 59/180 | 16:27 |
| [48018129421](https://github.com/userri/PinQ-backend/actions/runs/48018129421) | a791336 | amd64 | false | 1:33 | 0:21 | 6:46 | 9.21GB | 7:16 | 10.41GB | 59/180 | 16:30 |
| [48018129421](https://github.com/userri/PinQ-backend/actions/runs/48018129421) | a791336 | arm64 | false | 1:41 | 0:20 | 6:47 | 9.43GB | 7:26 | 10.10GB | 59/180 | 16:50 |
| [48020645291](https://github.com/userri/PinQ-backend/actions/runs/48020645291) | 5f614c8 | amd64 | false | 1:46 | 0:24 | 8:22 | 9.22GB | 취소 | - | - | 17:58 |
| [48020645291](https://github.com/userri/PinQ-backend/actions/runs/48020645291) | 5f614c8 | arm64 | false | 1:28 | 0:20 | 6:45 | 9.46GB | 7:47 | 10.13GB | 59/180 | 16:50 |
| [48023712135](https://github.com/userri/PinQ-backend/actions/runs/48023712135) | f6b280b | amd64 | false | 1:53 | 0:24 | 8:09 | 9.47GB | 8:56 | 10.96GB | 59/180 | 20:01 |
| [48023712135](https://github.com/userri/PinQ-backend/actions/runs/48023712135) | f6b280b | arm64 | true | 0:57 | 0:21 | 8:06 | 9.64GB | 8:52 | 10.14GB | 59/180 | 18:53 |
| [48024294288](https://github.com/userri/PinQ-backend/actions/runs/48024294288) | de5d83f | amd64 | false | 1:54 | 0:25 | 8:19 | 9.39GB | 9:03 | 10.71GB | 83/156 | 20:12 |
| [48024294288](https://github.com/userri/PinQ-backend/actions/runs/48024294288) | de5d83f | arm64 | true | 0:56 | 0:19 | 6:56 | 9.42GB | 7:34 | 10.16GB | 83/156 | 16:18 |
| [48027358585](https://github.com/userri/PinQ-backend/actions/runs/48027358585) | 8e389e8 | amd64 | true | 1:12 | 0:25 | 8:01 | 9.19GB | 9:06 | 10.42GB | 83/156 | 19:16 |
| [48027358585](https://github.com/userri/PinQ-backend/actions/runs/48027358585) | 8e389e8 | arm64 | true | 0:55 | 0:18 | 6:31 | 9.54GB | 7:05 | 10.16GB | 83/156 | 15:22 |
| [48027399570](https://github.com/userri/PinQ-backend/actions/runs/48027399570) | 8e389e8 **`-Os`** (수동) | amd64 | true | 0:55 | 0:18 | 5:18 | 8.53GB | 5:53 | 9.81GB | 83/156 | 12:54 |
| [48027399570](https://github.com/userri/PinQ-backend/actions/runs/48027399570) | 8e389e8 **`-Os`** (수동) | arm64 | true | 0:58 | 0:20 | 6:52 | 8.88GB | 8:10 | 10.25GB | 83/156 | 16:51 |

읽는 법:
- nativeCompile 은 캐시와 거의 무관하다: 캐시 없음 amd64 6:46~8:31 · arm64 6:41~6:47, 캐시 있음 amd64 8:01 · arm64 6:31~8:06.
  시간의 대부분이 native-image 자체(분석 · 컴파일)이고 Gradle 의존성 내려받기는 1분 안쪽이다. 캐시는 JVM test 를 1:28~1:54 → 0:55~1:12 로 줄였다.
- 같은 조건에서 실행마다 1~2분씩 흔들린다(amd64 6:46 과 8:31). 공유 러너의 편차로 보고 범위로 읽는다.
- 빌드에 필요한 메모리: nativeCompile Peak RSS 8.5~9.6GB, nativeTest 9.8~11.0GB. 16GB 러너에서는 문제없고 8GB 이하에서는 못 돌린다(§2.4).
- 지금 운영 CI: test 53초, build-and-push 42초(기준선 3절).
- nativeTest: 239개 중 1~4차 **59개 성공 · 180개 실패**, 리플렉션 힌트(§5)를 넣은 5차부터 **83개 성공 · 156개 실패**. 실패는 스프링
  컨텍스트를 띄우는 테스트다. test 프로필은 springdoc 이 켜져 있고 그 CGLIB 프록시(`SpringWebProvider$$SpringCGLIB$$0.CGLIB$FACTORY_DATA`)에
  리플렉션 등록이 없어 컨텍스트가 뜨지 않는다(1차 로그). 운영 프로필은 springdoc 을 꺼서 본 실행 파일에는 해당이 없다.
  5차 이후 남은 실패의 원인은 이번에 분류하지 않았다.
- 실행 파일 크기: 기본 245~250MB, `-Os` 208MB (native-image 보고 "total file size").

운영 CI 추정 (build-and-push 단계, 지금 42초):

| 구성 | 예상 | 근거 |
|---|---|---|
| amd64 만 (지금 Azure VM B2ats_v2 = amd64) | 약 8~10분 | nativeCompile 6:46~8:31 + 셋업 약 30초 + 이미지 조립 · push 약 30초 |
| amd64 · arm64 를 각 아치 러너에서 동시에 | 약 8~10분 (느린 쪽 기준) + 매니페스트 병합 수십 초 | arm64 nativeCompile 6:31~8:06 |
| nativeTest 를 게이트로 추가 | 위에 약 7~9분 추가 | 지금은 156개가 실패하므로 게이트로 쓸 수 없다(§6-6) |

GitHub Actions 비용은 공개 레포 표준 러너라 0 이다.

`-Os` 실행 파일의 로컬 측정(3회): healthy 1.38 / 0.84 / 0.65초, `Started in` 0.75 / 0.65 / 0.49초, 기동 직후 VmRSS 256 / 255 / 259MB
(RssAnon 129~133 · RssFile 125MB), 부하 뒤 274MB(Anon 142 · File 131). p50 · p95 는 기본 실행 파일과 같은 범위(p95 4.5~8.7ms).
파일 매핑분이 140 → 125MB 로 줄었지만 VmRSS 200MB 이하에는 못 미친다. `-Xmx96m` 과 합쳐도 기동 직후 약 82 + 125 = 207MB 로 계산된다(측정 안 함).

### 2.4 빌드 — 로컬 Docker VM (실패 기록)

Docker VM 7.6GB 에서는 빌드가 끝나지 않았다. 재현: `spike/native/build.sh`.

| 시도 | 조건 | 결과 |
|---|---|---|
| 1 | native-image 기본 힙(VM 의 75.6% = 6.21GB), MySQL · Redis 동작 중 | [2/8] 분석 단계에서 커널 OOM, exit 137 (8분 29초) |
| 2 | `-J-Xmx5g`, MySQL · Redis 정지 | [2/8] 에서 Old 영역 100%, Full GC 44회 · 893초 누적. 약 20분 뒤 중단 |
| 3 | 2 + firebase-admin 의 Firestore · Storage 제외(런타임 의존성 315 → 194개) | 같은 양상(Full GC 26회 · 389초 누적) → 중단 |

CI 의 [2/8] 단계 최대 사용량이 6.44~6.75GB, 전체 Peak RSS 9.1~9.5GB 라 8GB 미만 머신에서는 빌드할 수 없다. 운영 VM(842MB)에서 빌드하는 안은 없다.

## 3. 기능 확인 (네이티브, `spike/native/func.py`)

외부 호출은 두 가지로 확인했다.
- 실제 API: 네이버 검색 · 기사 스크래핑 · OpenAI(맥 `.env` 의 키, 값은 컨테이너 환경변수로만 전달).
- HTTPS 스텁(`spike/native/stub/`): Anthropic · Google OAuth 토큰 · FCM. 같은 Docker 네트워크에서 `api.anthropic.com` ·
  `oauth2.googleapis.com` · `fcm.googleapis.com` 별칭으로 받는다. 앱은 실제 코드 경로(HTTP 클라이언트 · TLS · 응답 파싱)를 그대로 탄다.
  스텁 CA 를 넣은 truststore 를 `-Djavax.net.ssl.trustStore` 로 준다. Firebase 서비스 계정은 setup.sh 가 새로 만든 RSA 키로 만든 가짜다.

| 항목 | 확인 방법 | 결과 |
|---|---|---|
| `ddl-auto=validate` | prod 프로필 기동 | 통과 |
| JWT 발급 · 검증 | Redis 에 refresh token 저장 → `/api/auth/refresh` → 받은 access token 으로 `/api/users/me/stats` | 통과(200) |
| Redis | 위 refresh 경로(GET · DEL · SET) | 통과 |
| Firebase 초기화 | 가짜 서비스 계정으로 `FirebaseApp.initializeApp` | 통과 |
| FCM 전송 | 알림 스케줄러가 스텁으로 OAuth 토큰 발급 → `messages:send` | 통과(메타데이터 추가 뒤) — 18:24:00 "슬롯 18:00 전송 완료. 1명", 스텁이 token · send 요청을 받음 |
| 스케줄러 | `NotificationScheduler` 를 매분 cron 으로(§4-6) 기동 | 통과 — 18:12:00 · 18:24:00 에 실행 |
| 네이버 검색 · jsoup | `/api/admin/quizzes/test-generate?category=STOCK` | 통과 — 스크래핑 성공 20건 · 실패 0건 |
| OpenAI 응답 파싱 | 같은 호출. generate 응답 → `GeneratedQuizDto` | 통과(힌트 추가 뒤) — generate 57회, SKIP 판정 35건 · 룰베이스 반려 17건이 파싱된 결과로 나옴 |
| Anthropic 응답 파싱 | 스텁이 `valid=false` + 사유를 돌려준다. `/api/admin/quizzes/1/verify` | 통과 — `{"valid": false}`, 로그 "Claude 검증 실패. reason=stub: …" 12건. 파싱 실패였다면 fail-open 으로 `true` 가 나온다(0건) |
| 문제 풀이 · 통계 · 잔디 · 복습 API | 부하 측정(§2.2) | 통과(바이트코드 강화 뒤) |
| 타임존 | 앱이 쓴 `users.created_at` 과 KST 현재 시각의 차, 로그 시각 오프셋 | 차 1.2초, 로그 `+09:00` |
| 카카오 · 구글 로그인 | — | **미확인**(실제 토큰 필요). 응답 레코드에 바인딩 힌트만 등록 |

test-generate 는 스텁이 모든 문항을 `valid=false` 로 돌려주므로 성공할 수 없다. 후보를 57개 바꿔 시도하고 204초 뒤 `success=false` 로 끝났다.
다시 돌릴 때는 스텁이 `valid=true` 를 주게 하거나 시도 횟수에 상한을 둔다.

타임존 상세 (네이티브는 `JAVA_TOOL_OPTIONS` 를 읽지 않는다):

| 환경 | 로그 시각 |
|---|---|
| `TZ=Asia/Seoul` + `JAVA_TOOL_OPTIONS=-Duser.timezone=Asia/Seoul` (운영 compose 그대로) | `+09:00` |
| `JAVA_TOOL_OPTIONS` 만 | `Z` (UTC) |
| 둘 다 없음 | `Z` (UTC) |
| `TZ` + 실행 인자 `-Duser.timezone=Asia/Seoul` | `+09:00` |

운영 compose 가 `TZ` 를 함께 걸고 있어 KST 는 유지된다. 그러나 **`JAVA_TOOL_OPTIONS` 의 `-Xmx320m` 도 무시되므로** 힙 상한은 실행 인자로 옮겨야 한다.

## 4. 스파이크 중 고친 것 (네이티브 결함 · 빌드 조건)

| # | 증상 | 원인 | 조치 | JVM 영향 |
|---|---|---|---|---|
| 1 | AOT 결과에 `DataInitializer` · H2 콘솔이 들어감 | processAot 가 기본 프로필(h2)로 돈다. AOT 는 `@Profile` 을 빌드 때 고정한다 | `processAot` 에 `--spring.profiles.active=prod` | 없음 |
| 2 | 문제 풀이 API 500: "Generation of HibernateProxy instances at runtime is not allowed when the configured BytecodeProvider is 'none'" (알림 스케줄러도 같은 예외) | 네이티브는 런타임 바이트코드 생성이 없어 LAZY 연관 프록시를 못 만든다 | `org.hibernate.orm` Gradle 플러그인 7.2.12.Final, `hibernate { enhancement {} }` (lazy 초기화 · dirty tracking) | **있음** — JVM jar 의 엔티티도 강화된다. test 239개 통과 |
| 3 | `/api/admin/quizzes/{id}/verify` 400: "Cannot construct instance of GeneratedQuizDto … this appears to be a native image" | 앱이 Jackson `ObjectMapper` 로 직접 역직렬화하는 타입은 Spring AOT 가 모른다 | `@RegisterReflectionForBinding` (아래 힌트 목록) | 없음 |
| 4 | FCM 전송 실패: `ExceptionInInitializerError` ← "Failed to load: admin_sdk.properties" | firebase-admin 이 읽는 리소스 · 리플렉션 대상이 실행 파일에 없다 | JVM(GraalVM 25)에 native-image-agent 를 붙여 FCM 전송을 돌려 수집, Google · Firebase 항목만 남김 | 없음 |
| 5 | 로컬 빌드 메모리 부족 → Firestore · Storage 제외. 제외 뒤 JVM 에서도 Firebase 초기화가 `NoClassDefFoundError: JacksonFactory` 로 기동 실패(`catch (Exception)` 이 Error 를 못 잡는다) | `google-http-client-jackson2` 가 Firestore/Storage 를 통해서만 들어왔다 | 그 jar 를 명시 의존성으로 | 있음(의존성 목록) |
| 6 | 검증 편의 | FCM 확인에 30분 슬롯을 기다려야 함 | `@Scheduled(cron = "${notification.cron:0 0,30 * * * *}")`. 기본값은 운영과 같고, 검증 컨테이너만 `NOTIFICATION_CRON="0 * * * * *"` | 없음(기본값 동일) |

#5 의 Firestore · Storage 제외는 CI(16GB)에서는 필요 없었을 수 있다 — 제외 전 상태로 CI 빌드를 돌려 보지 않았다.

## 5. 추가한 힌트 목록

| 위치 | 대상 | 이유 |
|---|---|---|
| `config/NativeHintsConfig` `@RegisterReflectionForBinding` | `GeneratedQuizDto`(+ `ChoiceDto`), `NaverNewsResponse`, `NaverNewsItem` | `ObjectMapper.readValue` · `convertValue` 대상 |
| `GoogleOAuthService` 클래스 선언부 | `GoogleTokenInfo` (private → package-private) | `RestTemplate.postForObject` 대상 |
| `KakaoOAuthService` 클래스 선언부 | `KakaoApiResponse` (+ 중첩 레코드, private → package-private) | `RestTemplate.exchange` 대상 |
| `src/main/resources/META-INF/native-image/com.example/pinq_backend-fcm/reachability-metadata.json` | 리플렉션 20건(google-http-client `GenericJson` · `JsonWebToken$Header/Payload`, Firebase `Message` · `Notification` · `MessagingServiceResponse`, Gson, opencensus 등), 리소스 3건(`admin_sdk.properties`, `google-http-client.properties`, `HttpTransportFactory` 서비스 파일) | FCM 전송 경로. agent 수집 결과에서 Google · Firebase 항목만 |

Spring AOT 는 `META-INF/native-image/com.example/pinq_backend/` 에 자기 메타데이터를 쓰므로 수동 파일은 `pinq_backend-fcm/` 로 따로 둔다.

## 6. 운영 전환 시 할 일 (채택하는 경우)

1. 위 §4 · §5 를 main 에 반영. #2(바이트코드 강화)는 JVM 동작도 바꾸므로 단독 커밋으로 넣고 평소처럼 JVM 배포로 먼저 검증한다.
2. `Dockerfile.ci` 를 실행 파일 이미지로: 베이스 glibc 가 빌더(GraalVM 25, glibc 2.39)보다 낮으면 안 된다 — `ubuntu:24.04` 또는
   `eclipse-temurin` 과 같은 noble 계열. `curl` · `tzdata` · `ca-certificates` 필요.
3. CI: 멀티아치 이미지는 아치별 러너에서 따로 빌드(QEMU 로 native-image 를 돌리지 않는다) → `docker buildx imagetools create` 로 합친다.
   build-and-push 가 42초에서 약 8~10분으로 늘어난다(§2.3). 시간 기록 · 로그와 실행 파일(약 250MB)은 **다른 아티팩트로** 올린다 —
   이 스파이크에서는 한 묶음으로 올려 표 한 줄을 채우는 데 250MB 씩 받아야 했다.
4. `docker-compose.yml`: `JAVA_TOOL_OPTIONS` 의 `-Xmx320m` · `-Duser.timezone` 을 실행 인자(`command:`)로 옮긴다. `TZ` 는 유지.
5. HEALTHCHECK `start-period` 를 60초에서 10초 안팎으로.
6. nativeTest 는 156개가 실패하므로 그대로 CI 게이트로 쓸 수 없다. JVM test 를 유지하고, 네이티브는 실행 파일을 띄워 §3 의
   스모크(기동 · JWT · 문제 풀이 · 스케줄러)를 도는 단계를 둔다.
7. 리플렉션 누락은 실행 중에만 드러난다. 새로 `ObjectMapper` 로 역직렬화하는 타입을 추가하면 `NativeHintsConfig` 에 함께 등록한다.
8. 카카오 · 구글 로그인을 실제 토큰으로 한 번 확인한다(이번 스파이크 미확인).
9. 전환 뒤 평시 스왑과 배포 중 vmstat 을 다시 재서 기준선 문서 옆에 적는다.

## 7. 재현

```bash
docker compose -f spike/native/compose.yml up -d --wait
spike/native/stub/setup.sh                       # 스텁 인증서 · truststore · 가짜 서비스 계정 (spike/native/out/stub, gitignore)
python3 spike/native/measure.py jvm --ddl update --no-load   # 스키마 1회 생성
docker exec -i spike-mysql mysql -uspike -pspike-pass pinq_spike < spike/native/seed.sql
python3 spike/native/measure.py jvm --runs 3     # spike/native/out/app.jar 필요 (bootJar)
python3 spike/native/measure.py native --runs 3  # pinq-spike-native 이미지 필요 (CI 아티팩트 native-bin-arm64 + Dockerfile.native)
python3 spike/native/measure.py native --func --keep --no-load && python3 spike/native/func.py
```

`.github/workflows/native-spike.yml` 은 측정 전용이다. **main 에 그대로 합치지 않는다** — 운영 CI 에 넣을 때는 §6-3 의 구조로 새로 쓴다.
