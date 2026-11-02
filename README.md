# 친구 관리 API

친구 신청·수락·거절과 친구/받은 신청 목록을 제공하는 Spring Boot 애플리케이션입니다. 이 문서는 `refactor/backend-quality` 브랜치의 현재 구현을 기준으로 작성했습니다. 단계별 리팩토링 이력과 결정은 [상태 기록](agent-context/STATE.json), [결정 기록](agent-context/DECISIONS.md)에서 확인할 수 있습니다.

**인증 기능은 구현되어 있지 않습니다.** 두 목록 API는 사용자 ID `1`을 조회하고, 변경 API는 호출자가 전달한 `X-user-Id`를 행위자 ID로 사용합니다. 헤더 검증과 수신자 검사는 로그인 인증을 대신하지 않습니다.

## 기술 스택

| 구분 | 사용 기술 |
|---|---|
| 언어·프레임워크 | Java 21, Spring Boot 3.5.9 |
| 저장소 | PostgreSQL 16, Spring Data JPA / Hibernate |
| 요청 제한·보조 잠금 | Redis 7.4.2, Redisson 3.23.5 |
| 빌드·검사 | Gradle 8.14.3 Wrapper, Checkstyle, JUnit 5, Testcontainers |
| API 문서 | springdoc-openapi 2.8.15 |

## 아키텍처와 핵심 흐름

![친구 관리 API의 핵심 기능과 저장소 흐름](architecture.png)

- **신청:** 사용자별 요청 제한 → Controller 입력 검증 → Facade의 Redis 보조 잠금 → 서비스 트랜잭션에서 참여 사용자 잠금·중복 검사 → 신청 생성 또는 재신청.
- **수락·거절:** Controller → 서비스 트랜잭션에서 행위자 존재·수신자 권한 확인 → 참여 사용자 잠금 → 최신 상태 확인 → 상태 변경. 수락은 양쪽 친구 수를 추가 검사합니다.
- **조회:** Controller → 읽기 전용 서비스 → PostgreSQL에서 상태·기간·정렬·페이지 조건으로 조회 → 공통 응답 반환.

Redis는 요청 제한과 신청 보조 잠금에 사용하며 친구 데이터의 원본은 PostgreSQL입니다. 수락·거절과 목록 조회는 신청용 Redis 잠금/요청 제한을 거치지 않습니다.

원 기능 요구사항의 H2 구성은 현재 PostgreSQL로 변경되었습니다. 거절은 행을 삭제하는 대신 `REJECTED`로 보존하고 받은 신청 목록에서 제외합니다. 아래 설명은 이 현재 동작을 따릅니다.

### 코드 책임

기준 경로: `src/main/java/com/apr/aprbackendassignment/`

| 패키지 | 책임 |
|---|---|
| `friendship.presentation` | HTTP 입력·UUID·페이지·정렬 검증, API 응답 |
| `friendship.application` | 유스케이스, 트랜잭션, 잠금 순서, 친구 수 제한, 조회 DTO·기간 계산 |
| `friendship.domain` | `Friendship`의 신청·재신청·수락·거절 상태 전이와 업무 오류 |
| `friendship.infrastructure` | JPA 조회, Redis 신청 잠금 제공 |
| `user.domain`, `user.infrastructure` | 사용자 엔티티와 사용자 조회·행 잠금 |
| `ratelimit` | 신청 횟수 제한, Redis 장애 시 로컬 제한 |
| `common`, `config` | 공통 응답·예외 매핑·감사 필드, MVC·Clock 설정 |

### 상태와 동시성 규칙

| 행위 | 상태 변경 | 주요 조건 |
|---|---|---|
| 최초 신청 | 새 행 → `REQUESTED` | 자기 신청 금지, 양방향 활성 관계 없음 |
| 수락 | `REQUESTED` → `ACCEPTED` | 수신자만 가능, 양쪽 친구 수가 각각 상한 미만 |
| 거절 | `REQUESTED` → `REJECTED` | 수신자만 가능 |
| 같은 방향 재신청 | `REJECTED` → `REQUESTED` | 기존 행·UUID 재사용, 신청 시각 갱신 |
| 반대 방향 신청 | 새 방향의 신청 생성/재사용 | 기존 반대 방향 거절 이력 보존; 해당 방향의 거절 행이 있으면 그 행 재사용 |

신청·수락·거절은 두 사용자 행을 ID 오름차순으로 잠그고 상태 변경의 커밋까지 유지합니다. 수락 시 친구 수 검사도 같은 트랜잭션에서 수행해 공통 사용자를 포함한 동시 수락을 직렬화합니다. 기본 친구 수 상한은 사용자당 **10,000명**입니다.

PostgreSQL은 방향별 유일 제약과 `ux_friendship_active_pair` 부분 유일 인덱스로 `REQUESTED`·`ACCEPTED` 관계를 방향과 무관하게 사용자 쌍당 하나로 제한합니다. 신청 Facade의 Redis 잠금은 최대 5초 대기·10초 lease이며 서비스 트랜잭션 바깥에서 관리합니다. 실행 중 Redis 장애나 lease 만료 시에도 DB 잠금과 제약을 적용합니다.

신청 횟수는 기본 **사용자별 1초당 10회**로 제한합니다. 정상 시 Redisson `RRateLimiter`의 `OVERALL` 설정으로 Redis 카운트를 공유합니다. Redis 장애 시 JVM별 로컬 시간 창으로 전환하며 최대 10,000개 사용자 창을 보관합니다. 만료 창을 정리해도 공간이 없으면 신규 사용자 ID의 신청은 429로 거절합니다. 로컬 카운트는 인스턴스 간 공유되지 않고 Redis 카운트와 합산되지 않으므로 장애 전환 중 전역 한도를 동일하게 보장하지는 않습니다. 기존 Redis 제한 키에는 최초 설정이 유지되므로 설정 파일 변경만으로 기존 키의 예산이 갱신되지는 않습니다.

## API 계약

기본 주소: `http://localhost:8080`

| 기능 | 메서드·경로 | 입력 |
|---|---|---|
| 친구 목록 | `GET /api/friends` | 페이지·정렬 쿼리 |
| 받은 신청 목록 | `GET /api/friends/requests` | 페이지·정렬 쿼리, 필수 `window` |
| 신청 | `POST /api/friends/request` | 필수 `X-user-Id`, JSON `{"targetUserId": 2}` |
| 수락 | `POST /api/friends/accept/{requestId}` | 필수 `X-user-Id`, 요청 UUID |
| 거절 | `POST /api/friends/reject/{requestId}` | 필수 `X-user-Id`, 요청 UUID |

변경 API의 사용자 ID는 양수여야 합니다. 수락·거절 헤더는 해당 신청의 수신자 ID여야 합니다. 성공은 모두 HTTP 200이며, 변경 API는 요청 UUID를 응답하지 않습니다. 사용자 1이 받은 요청 UUID는 받은 신청 목록에서 확인할 수 있습니다.

### 목록 조건

| 파라미터 | 규약 |
|---|---|
| `page` | 0부터 시작, 기본 `0` |
| `maxSize` | 1~100, 기본 `10` |
| `sort` | 필수. `approvedAt,asc` / `approvedAt,desc` / `requestedAt,asc` / `requestedAt,desc` |
| `window` | 받은 신청 목록에서 필수. `1d`, `7d`, `30d`, `90d`, `over` |

친구 목록은 `ACCEPTED` 관계를 양방향으로 조회합니다. 받은 신청 목록은 사용자 1이 수신자인 `REQUESTED` 관계만 조회합니다. `1d`~`90d`는 **현재 시각 − N일 이상, 현재 시각 미만**이며 누적 기간입니다. `over`는 **현재 시각 − 90일 미만**으로, 정확히 90일 전은 `90d`에 포함되고 `over`에서는 제외됩니다.

`requestedAt`은 최초/재신청 시각이며 기존 행에 값이 없으면 `created_time`을 사용합니다. `approvedAt`은 실제 수락 시각으로, 감사용 수정 시각 `updatedTime`과 별개입니다. 정렬도 이 업무 시각을 사용합니다.

### 응답 예시

공통 응답은 `code`, `message`, `status`, `data`입니다. `null` 필드는 JSON에서 생략합니다. 다음은 예시 값입니다.

친구 목록 (`GET /api/friends?sort=approvedAt,desc`):

```json
{
  "code": "SUCCESS",
  "message": "Success",
  "status": 200,
  "data": {
    "totalPages": 1,
    "totalCount": 1,
    "items": [{"user_id": 2, "from_user_id": 2, "to_user_id": 1, "approvedAt": "2026-11-02T10:00:00"}]
  }
}
```

`user_id`는 상대 친구, `from_user_id`와 `to_user_id`는 각각 신청자·수신자입니다.

받은 신청 목록 (`GET /api/friends/requests?window=7d&sort=requestedAt,desc`):

```json
{
  "code": "SUCCESS",
  "message": "Success",
  "status": 200,
  "data": {
    "window": "7d",
    "totalCount": 1,
    "items": [{"request_id": "550e8400-e29b-41d4-a716-446655440000", "request_user_id": 2, "requestedAt": "2026-11-02T09:00:00"}]
  }
}
```

`totalCount`는 필터에 맞는 전체 건수, `items`는 요청한 페이지입니다. 받은 신청 응답에는 `totalPages`가 없습니다. 변경 성공 응답은 `{"code":"SUCCESS","message":"Success","status":200}`입니다.

### 오류

오류 응답 예: `{"code":"BAD_REQUEST","message":"잘못된 요청입니다.","status":400}`

| HTTP | 코드 | 조건 |
|---|---|---|
| 400 | `BAD_REQUEST` | 필수 입력 누락 또는 헤더·본문·UUID·페이지·정렬·기간 값 오류 |
| 400 | `SELF_FRIEND_REQUEST` | 자기 자신에게 신청 |
| 400 | `ALREADY_REQUESTED_FRIENDSHIP` | 양방향으로 처리 대기 중인 신청 존재 |
| 400 | `REQUEST_STATUS_ERROR` | 이미 처리된 신청 수락·거절 |
| 400 | `FRIEND_LIMIT_EXCEEDED_FOR_ACCEPTOR` / `FRIEND_LIMIT_EXCEEDED_REQUESTER` | 수신자/신청자의 친구 수 상한 도달 |
| 403 | `ONLY_RECEIVER_CAN_PROCESS` | 수신자가 아닌 사용자의 수락·거절 |
| 404 | `NOT_FOUND_USER` / `NOT_FOUND_FRIENDSHIP` | 사용자/요청 없음 |
| 409 | `ALREADY_REQUESTED_FRIEND` | 이미 친구인 사용자에게 신청 |
| 409 | `FRIEND_REQUEST_CONFLICT` | 알려진 친구 관계 유일 제약 충돌 |
| 423 | `CONCURRENT_FRIEND_REQUEST` | Redis 신청 잠금을 대기 시간 내 얻지 못함 |
| 429 | `TOO_MANY_REQUEST` | 신청 횟수 초과 또는 로컬 제한 슬롯 포화 |
| 503 | `DATABASE_UNAVAILABLE` | DB 연결·자원·잠금 대기 등 처리 불가 |
| 500 | `LOCK_INTERRUPTED` / `INTERNAL_SERVER_ERROR` | 잠금 대기 중단 또는 기타 서버 오류 |

5xx 공개 메시지는 `서버에 문제가 생겼습니다. 잠시 후 다시 시도해주세요.`입니다. 모든 무결성 오류를 중복 신청으로 취급하지 않으며, 지정된 관계 유일 제약의 위반만 409로 매핑합니다.

## 로컬 실행

Java 21과 Docker가 필요합니다. 프로젝트 루트에서 PostgreSQL·Redis를 시작합니다.

```powershell
docker compose up -d --wait
docker compose ps
.\gradlew.bat bootRun
```

macOS/Linux에서는 `.\gradlew.bat` 대신 `./gradlew`를 사용합니다. Compose는 DB·Redis만 실행하며 애플리케이션은 별도로 실행합니다.

| 설정 | 기본값 |
|---|---|
| PostgreSQL | `localhost:5432`, DB/사용자 `apr`, 비밀번호 `apr_local_password` |
| Redis | `localhost:6379` |
| 애플리케이션 | `localhost:8080` |
| `limit.max-friend` | `10000` |
| `limit.max-requests` / `limit.window-milli-seconds` | `10` / `1000` |
| `limit.paths` | `/api/friends/request` |

DB 연결은 `POSTGRES_HOST`, `POSTGRES_PORT`, `POSTGRES_DB`, `POSTGRES_USER`, `POSTGRES_PASSWORD`로 변경할 수 있습니다. 기본 비밀번호는 로컬 개발용입니다. Compose의 `.env`를 애플리케이션이 자동으로 읽지는 않으므로 변경값을 실행 환경에도 전달해야 합니다. DB 이름·계정은 볼륨 최초 초기화 시 적용됩니다. 데이터는 `postgres-data` 볼륨에 저장되며 `docker compose down` 후에도 유지됩니다.

애플리케이션은 `ddl-auto: update`로 테이블을 준비한 뒤 [런타임 증분 SQL](src/main/resources/schema.sql)을 실행해 업무 시각 열과 활성 쌍 유일 인덱스를 설치합니다. [전체 PostgreSQL DDL](sql/postgresql-schema.sql)은 **새 빈 DB를 수동 준비하는 용도**이며 자동 실행하거나 기존 DB를 이관하는 스크립트가 아닙니다. 기존 활성 중복 관계가 있으면 인덱스 생성과 앱 시작이 실패하며 데이터를 자동 삭제·병합하지 않습니다.

- Swagger UI: http://localhost:8080/swagger-ui.html
- OpenAPI JSON: http://localhost:8080/v3/api-docs

### 샘플 데이터와 시연

사용자 생성 API는 없습니다. 새로 초기화한 빈 DB에서 다음 명령을 실행하면 첫 수신자가 ID `1`을 받아 목록 API로 조회할 수 있습니다.

```powershell
.\gradlew.bat seedSampleData --args='100'
```

기본 100건, 허용 범위 1~10,000건입니다. 요청 시각을 0·6·29·89·120일 전으로 나누어 모두 `REQUESTED` 상태로 생성합니다. 반복 실행은 기존 데이터를 삭제하지 않고 새 사용자·요청을 추가하며, 새 수신자 ID는 실행 로그에 표시됩니다. 이 수신자가 ID `1`이 아니면 현재 목록 API에서는 해당 수신자의 데이터를 조회할 수 없습니다. 기존 DB나 identity가 진행된 DB에서도 ID `1`을 받는다고 가정하지 마세요.

1. `GET /api/friends/requests?window=7d&sort=requestedAt,desc`로 요청 UUID를 확인합니다.
2. `X-user-Id: 1`로 `POST /api/friends/accept/{requestId}`를 호출합니다.
3. `GET /api/friends?sort=approvedAt,desc`에서 수락 결과를 확인합니다.

시딩 직후 친구 목록은 비어 있습니다. 시딩하지 않은 빈 DB에서 정상 형식의 목록 요청은 `NOT_FOUND_USER`가 됩니다. 잘못된 입력이나 자기 신청 등은 사용자 조회보다 먼저 다른 오류로 거절될 수 있습니다.

## 검증

```powershell
.\gradlew.bat lint --rerun-tasks
.\gradlew.bat test sampleDataClasses
```

전체 테스트는 Docker가 필요하며 Testcontainers의 PostgreSQL 16·Redis 7.4.2를 사용합니다. 개발 Compose 데이터와 분리된 임의 포트·테스트 DB에서 실행하고, 컨테이너 시작 실패 시 개발 DB로 대체 접속하지 않습니다. 공유 테스트 데이터 정리를 위해 순차 실행합니다. `sampleDataClasses`는 생성기를 컴파일할 뿐 데이터를 넣지 않습니다.

Docker 없이 도메인·기간 계산 테스트를 실행하려면:

```powershell
.\gradlew.bat test --tests '*FriendshipTest' --tests '*RequestWindowTest' --tests '*FriendRequestWindowBoundaryTest'
```

테스트에는 재신청·입력/권한·기간 경계·동시 신청과 수락/거절·친구 수 상한·Redis 장애/lease 만료·DB 제약과 오류 응답 검증이 포함됩니다. 실행 결과는 `build/reports/tests/test/index.html`에서 확인합니다. 과거 통과 기록은 현재 작업 트리의 실행 결과를 대신하지 않습니다.

## 개발 작업 규칙

[코드 컨벤션](codeConvention.md)과 [AGENTS.md](AGENTS.md)를 따릅니다. 리팩토링 절차·검증·게시 기준은 [WORKFLOW](agent-context/WORKFLOW.md)에 있습니다. 새 체크아웃에서는 Git 훅을 설치합니다.

```powershell
powershell -NoProfile -File scripts/install-git-hooks.ps1
```

pre-commit 훅은 매 커밋 전에 실제 lint를 실행합니다. 자동 게시는 `scripts/publish-reviewed.ps1`에서 검토 대상 tree, 독립 리뷰 및 lint/test 결과를 확인합니다.
