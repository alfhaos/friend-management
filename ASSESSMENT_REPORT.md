# 코드 리뷰 및 완성도 평가 리포트 (rev.4)

- **평가 대상**: `refactor/backend-quality` — `3995d21` + 본 리포트에서 적용한 정리 작업
- **기준 문서**: `기능요구사항.pdf` (에이피알 백엔드 직무 과제)
- **평가 관점**: 백엔드 5년차 과제전형 레벨의 완성도
- **검증 실적**:
  - `./gradlew test` → **92건 전부 통과, 실패 0 / 스킵 0** (실제 PostgreSQL 16 + Redis 7.4.2 컨테이너 기동)
  - `./gradlew lint` (Checkstyle `maxWarnings = 0`) → **통과**
  - 순수 코드 증감 `src` 기준 **+12 / −77 (순 −65줄)**

> **이력**: rev.1·rev.2는 작업 트리를 잘못 읽어 HEAD가 이미 고친 항목을 결함으로 보고했고(6건 철회), rev.2는 `main`을 제출본으로 오인했다. rev.3에서 현재 브랜치 기준으로 전면 재작성했고, rev.4는 **거기서 지적한 리스크·고아 코드를 실제로 제거한 뒤의 재평가**다.

---

## 0. 종합

| 항목 | 비중 | rev.3 | **rev.4** |
|---|---|---|---|
| 기능 요구사항 | 40% | 35 | **35** |
| 비기능 요구사항 | 40% | 30 | **32** |
| 코드 품질 / 테스트 | 5% | 4.5 | **4.75** |
| 문서화 | 15% | 11 | **13** |
| **합계** | 100% | ≈ 80 | **≈ 85 / 100** |

정리 작업으로 **조용히 깨질 수 있던 실버그 1건이 제거**되고, **신규 clone에서 전 엔드포인트가 404를 반환하던 문제가 문서로 해소**됐다. 기능 점수는 변동 없다 — 설계 결정(고정 사용자)을 바꾸지 않았기 때문이다.

---

## 1. 이번에 적용한 변경

### 1.1 🔴 리스크 제거 — Hibernate 자동 생성 제약명 하드코딩

**문제**: `CommExceptionControllerAdvice`가 유니크 충돌을 409로 변환할 때 `"uk8pnm9rovglqfddxo47d2afm35"` 라는 Hibernate 자동 생성 해시를 문자열 비교했다. 엔티티의 유니크 제약이 바뀌면 해시가 달라지는데, **컴파일도 테스트도 통과한 채 409가 조용히 500으로 변한다.**

**수정**: 제약에 이름을 붙여 해시 의존을 끊었다. 새 이름을 만들지 않고 `sql/postgresql-schema.sql`이 이미 쓰던 이름으로 맞춰, 두 DDL 경로(Hibernate `ddl-auto` / 참조 스크립트)가 **하나의 이름으로 수렴**하게 했다.

```java
// Friendship.java — 이름을 붙여 advice가 해시 없이 위반을 식별한다.
@UniqueConstraint(name = "friendship_requester_id_receiver_id_key",
        columnNames = {"requester_id", "receiver_id"})
```
```java
// CommExceptionControllerAdvice.java — 매직 스트링 제거
return "ux_friendship_active_pair".equals(constraintName)
        || "friendship_requester_id_receiver_id_key".equals(constraintName);
```

해시 전용으로 존재하던 테스트 `returnsConflictForDevelopmentDatabaseDirectionalConstraint`는 삭제했다 — 바로 앞 테스트가 명시적 이름으로 같은 경로를 이미 덮는다.

> **⚠️ 적용 시 주의**: `ddl-auto: update`는 **기존 DB의 제약을 개명하지 않는다.** 이전에 만들어진 개발 DB에는 여전히 `uk8pnm9...` 이름이 남아 있어, 그 DB에서는 유니크 충돌이 409가 아니라 500으로 떨어진다. `docker compose down -v` 후 재생성하면 해소된다. 테스트는 `create-drop` 컨테이너라 영향 없다.

### 1.2 고아 코드 삭제

| 대상 | 근거 |
|---|---|
| `CommException.java` + `handleBaseException` 핸들러 | 프로덕션에서 **한 번도 throw되지 않음**. `FriendshipException` 체계로 대체된 구버전 잔재 |
| `FriendshipJPARepository.findByReceiverIdAndStatus` | main·test **어디서도 호출되지 않음**. 제거된 `getFriendsReceiveList` 기본 메서드의 잔재 |
| `requestAccept`/`requestReject`의 수신자 재검사 | `findLockedRequest`가 잠금 **전에** 이미 `ONLY_RECEIVER_CAN_PROCESS`를 던진다. 도달 불가 분기 |
| `FRIENDSHIP_STATUS.BLOCKED` | 어떤 코드 경로도 이 상태를 설정하지 않는 **도달 불가 도메인 상태**. DDL `CHECK` 제약과 스키마 테스트까지 연쇄 정리 |
| `FRIENDSHIP_STATUS`의 `@Getter @AllArgsConstructor` | 필드 없는 enum에 붙은 무의미한 어노테이션 |
| `sql/schema.sql` | PostgreSQL로 전환된 뒤 실행되지 않는 **H2 시절 스키마**. 현재 엔티티와 불일치(`requested_at`/`approved_at` 누락)해 읽는 사람을 오도 |

**부수 효과 1건 — 테스트가 실제 경로를 검증하게 됐다.** `FriendFailureApiTest.returnsGenericServerMessageForInterruptedLock`이 `CommException(LOCK_INTERRUPTED)`를 던지고 있었는데, 프로덕션(`FriendRequestFacade:53`)은 `FriendshipException(LOCK_INTERRUPTED)`를 던진다. **존재하지 않는 경로를 검증하던 테스트**였다. 실제 예외 타입으로 교체했고 기대 응답은 동일하게 통과한다.

### 1.3 README — 신규 clone 실행 불가 해소

`users` 테이블이 비면 `getUserOrThrow(1L)`이 막아 **조회뿐 아니라 신청까지 전 엔드포인트가 404**인데, 그 원인 단계가 `3. 개발 데이터 생성 (선택)`으로 적혀 있었다. 또 *"고정 사용자 ID나 기존 데이터에 의존하지 않습니다"* 는 사실과 반대였다 — 시더가 수신자를 **가장 먼저** 저장해 빈 시퀀스에서만 `user_id = 1`이 된다.

- `(선택)` → **`(필수)`**, 건너뛰면 404가 난다는 결과를 명시
- "고정 ID에 의존하지 않는다"는 거짓 문장을 **"빈 DB에서 1회만 실행해야 하는 이유"**로 교체, `docker compose down -v` 복구 절차 추가
- 시딩 직후 관계는 전부 `REQUESTED`라 `GET /api/friends`는 **여전히 비어 있다**는 사실과 수락 선행 안내 추가
- 오류 규약표에 누락돼 있던 **404 `NOT_FOUND_USER`** (평가자가 가장 먼저 만나는 오류)와 **429 `TOO_MANY_REQUEST`** (간판 기능) 추가

---

## 2. 기능 요구사항 (40%) — 35/40

### 2.1 ✅ 명세 계약 적합성 — 최대 강점

명세 응답 예시를 문자 단위로 맞췄고, **어긋나지 못하도록 테스트로 고정**했다.

- **필드명**: `user_id`/`from_user_id`/`to_user_id`/`request_id`/`request_user_id`. 명세가 snake_case와 camelCase(`approvedAt`)를 의도적으로 섞은 것까지 반영. 전역 네이밍 전략이 아니라 DTO별 `@JsonProperty`를 쓴 것이 정확한 판단.
- 테스트가 snake_case 키 존재뿐 아니라 **camelCase 별칭의 부재를 부정 단언**한다. 계약이 되돌아가는 걸 막는 장치다.
- **`window` 필드**: `$.data.window == "1d"`와 함께 `$.data.totalPages`의 **부재**까지 단언 — 두 조회 API의 응답 형태를 의도적으로 분리했다는 증거.
- **슬라이딩 윈도우**: `Clock`을 `2025-08-22T12:00:00Z`로 고정하고 질의 경계가 **자정이 아니라 12:00**임을 단언. 명세가 유일하게 숫자로 준 예시를 그대로 테스트로 옮겼다.
- **`over`**: `requestedAt < now-90d` — *"90일 초과"*의 문자 그대로 해석, strict `<` 경계까지 고정.

### 2.2 ✅ 그 외

필수 API 5종, Pageable + 정렬, 자기 자신(400)·없는 사용자(404)·중복(400)·이미 친구(409) 분기, 거절 후 **방향성을 구분한** 재요청, 친구 수 10,000 제한을 **양쪽** 검증(명세는 수락자만 요구 — 초과 달성), 초당 10회 → 429 + 사용자별 격리. 거절을 물리 삭제 대신 상태 전이로 둔 것은 *"거절 시 재요청 가능"*을 만족시키기 위한 옳은 트레이드오프.

### 2.3 🟠 남은 유일한 기능 결함 — 조회 API의 고정 사용자

`FriendServiceImpl:41` `CURRENT_USER_ID = 1L`. 명세 4-1·4-2에 `X-user-Id` 요구가 없고 모호 영역의 임의 보완이 허용됐으므로 **규칙 위반은 아니다.** 이번 작업으로 **문서화 리스크는 해소**됐지만(1.3), 기능적 대가는 남아 있다:

- 다중 사용자 시연이 불가능하다. A·B로 친구를 맺은 뒤 **B의 목록을 확인할 방법이 없다.** 잘 만든 기능을 증명할 수단이 없다.
- 시딩 2회차나 기존 볼륨 재사용 시 데이터가 조회 불가 상태가 된다(README에 경고는 넣었으나 구조적 취약성은 그대로).

변경 API 3종이 이미 `@RequestHeader("X-user-Id")`를 받으므로, 조회 2종에 **선택적 헤더(미지정 시 1L 폴백)** 로 받으면 보안 구현 없이 파라미터 2개로 해소된다. **설계 결정 변경이라 이번 정리 범위에서 제외했다.**

---

## 3. 비기능 요구사항 (40%) — 32/40 *(rev.3 대비 +2)*

### 3.1 ✅ 동시성 설계 — 과제전형 수준 상회

1. **데드락 구조적 차단**: `lockUsers()`가 항상 ID 오름차순으로 두 사용자 행을 비관적 잠금. 교차 요청이 서로를 기다리는 경우가 발생할 수 없다.
2. **락 키 정규화**: `min:max`로 A→B와 B→A가 같은 분산 락 공유.
3. **락 생명주기가 트랜잭션 바깥**: `FriendRequestFacade`가 `[락 획득 → 트랜잭션 → 커밋 → 락 해제]`를 보장. README Troubleshooting에 이 경쟁 조건을 직접 발견해 고친 서사가 있다 — **겪어보지 않으면 설계 단계에서 잘 안 보이는 문제**라 5년차 이상의 신호다.
4. **3중 방어**: Redis 락 → DB 행 잠금 → 부분 유니크 인덱스. Redis 장애 시 facade가 락 없이 진행하되 인덱스가 최후 방어선이고, `23505`를 409로 변환한다 — **이번에 그 변환 경로의 취약점을 제거했다(1.1).**
5. 상한 검사와 수락이 동일 잠금 구간 안에 있어 동시 수락으로 상한이 깨지지 않는다.

### 3.2 ✅ 요청 제한기

Redisson `RRateLimiter` + Redis 장애 시 **bounded 지역 폴백**: `MAX_LOCAL_USERS=10_000` 상한, 슬롯 소진 시 **fail-closed**, 만료 스윕 지연으로 O(n) 반복 순회 방지, 복구 프로브를 CAS로 단일 스레드 제한해 커넥션 폭주 차단. 장애를 전제로 설계한 코드다.

### 3.3 ✅ 계층 구조

`presentation` / `application` / `domain` / `infrastructure` 4계층 + 패키지 바이 피처. 도메인이 Spring·HTTP에 의존하지 않고(`FriendshipException`이 enum만 들고 advice가 HTTP로 매핑), 명세가 요구한 Controller/Service/Repository를 만족하면서 책임 분리를 얹었다.

**경계 누수 1건**: 응답 DTO가 `application`에 있으면서 컨트롤러 시그니처에 직접 노출되고, `fromEntityPage`가 `Friendship` 엔티티를 직접 받아 application DTO가 domain에 결합돼 있다.

### 3.4 🟠 남은 비기능 이슈

| 항목 | 내용 |
|---|---|
| **Docker 필수** | 앱도 테스트도. `IntegrationTestSupport`가 **static 초기화 블록**에서 Testcontainers를 띄워 클래스 로드 시점에 Docker를 요구한다. 92건 중 약 72건이 Docker 없이는 실패하고, `test`/`integrationTest` 태스크 분리가 없어 한 번에 전부 돌아간다. **단위 테스트만 돌릴 경로가 없다.** |
| 423 Locked | `CONCURRENT_FRIEND_REQUEST`가 WebDAV 상태 코드. REST에서는 409가 관례 |
| 검증 메시지 | 모든 입력 오류가 `"잘못된 요청입니다."` 한 줄로 수렴. 명세는 *"상황에 맞는 메시지"*를 요구했는데 어떤 필드가 왜 틀렸는지 알 수 없다 |
| 암묵적 최적화 | `FriendsResponse.fromEntityPage`가 LAZY 프록시의 ID만 접근해 추가 쿼리를 피한다. Hibernate 구현 세부 의존이라 1만 건 규모 API면 fetch join 명시가 안전 |
| 인덱스 | `sql/postgresql-schema.sql`에 `requester_id`/`receiver_id` 단독 인덱스가 없다. Postgres는 FK를 자동 인덱싱하지 않는데 두 조회 질의가 이 컬럼으로 필터한다 |

H2 → PostgreSQL 전환은 저자의 의도적 리팩토링 선택이므로 명세 위반으로 계산하지 않았다. 다만 명세가 **"H2 (in-memory)"** 라고 명시한 의도가 "clone 후 바로 실행"이었음을 감안하면 그 속성을 잃은 비용은 실재한다.

---

## 4. 코드 품질 / 테스트 (5%) — 4.75/5

### 4.1 ✅ 테스트 — 선택 항목인데 완성도가 높다

**92건 전부 통과, 실패·스킵 0** (실제 컨테이너 기동으로 확인).

- **단언이 실질적이다.** DB 재조회 행의 상태·행 수·타임스탬프를 검증하고, 부정 공간("필드가 없어야", "행이 생기지 않아야")까지 단언한다.
- **동시성 테스트가 진짜다.** 2단 `CountDownLatch`로 양쪽 스레드를 동시 출발시키고 `ConcurrentResults.collect`가 `ExecutionException`/`TimeoutException`을 삼키지 않는다. `FriendshipAuthorizationLockTest`는 실제 `SELECT ... FOR UPDATE`로 경합을 만들어 **권한 검사가 락 경합보다 먼저** 일어남을 증명하고, `FriendRequestLockExpiryTest`는 Redis 리스 만료 레이스를 재현한다.
- **시간 의존성 제거**: 주입된 `Clock`/`nanoTime`, 요청 제한 테스트는 창을 60초로 넓혀 벽시계 경쟁 제거.
- 매 테스트 전후 `TRUNCATE ... RESTART IDENTITY CASCADE` + Redis flush, 메서드 순서 랜덤화.
- `PostgreSqlSchemaScriptTest`가 권위 DDL을 실제 PG16에 적용해 테이블·제약·부분 인덱스·잘못된 status 거부·역방향 중복 거부·고아 FK 거부를 검증한다. **스키마를 테스트하는 발상 자체가 좋다.**
- Checkstyle `maxWarnings = 0` **통과**.

**남은 갭 2건**: 자기 자신 요청·없는 사용자 오류가 서비스 레이어에만 있고 HTTP 레벨 테스트가 없다(중복·한도는 양쪽 다 있음). 10,000이라는 **실제 상수가 end-to-end로 검증되지 않는다** — `limit.max-friend=1`/`2`로 대체해 enforcement 경로만 증명한다.

### 4.2 ✅ 고아 코드 — 해소

rev.3에서 지적한 사장 코드가 전부 제거됐다(1.2). 잔존 항목:

| 항목 | 판단 |
|---|---|
| `FRIENDSHIP_STATUS` 클래스명 | `SCREAMING_SNAKE_CASE`는 Java 규약 위반이고 본인 `codeConvention.md`와 충돌. **다만 개명은 DB `CHECK` 제약·DDL·테스트에 연쇄되는 리네이밍이라 이번 정리에서 제외** |
| `findByRequesterIdAndReceiverId` | 프로덕션 리포지토리에 선언돼 **테스트 5개 파일에서만** 사용. 제거하려면 테스트 5개를 다시 써야 해 **비용 대비 이득이 없어 유지** |
| `lockUsers`의 `Users[]` 반환 | 호출부가 ID 비교로 되풀어낸다. record 2필드가 명확하나 동작에는 문제없어 유지 |
| `FriendSort` 교차 허용 | `/api/friends`에 `sort=requestedAt,desc`도 통과. 엔드포인트별 허용 필드 제한 없음 |
| `=====` 장식 주석 | 모든 클래스에 반복되나 내용이 클래스명 재진술이라 정보량 0 |

---

## 5. 문서화 (15%) — 13/15 *(rev.3 대비 +2)*

### 5.1 ✅ 강점

- 핵심 로직 설명(동시성·요청 제한·데이터 모델)이 코드와 일치하고 밀도가 높다. Mermaid 다이어그램, API 요약표, 오류 규약표, Troubleshooting 포함.
- **설정 기술이 정확하다.** 포트·DB명·계정·환경변수 오버라이드·볼륨 유지·요청 제한 기본값·Swagger 경로를 `compose.yaml`/`application.yaml`과 대조한 결과 전부 일치.
- **권위 있는 DDL**: `sql/postgresql-schema.sql`이 엔티티와 일치하는 완본이고, **테스트로 검증되는 유일한 스키마 산출물**이다. 이번에 모순되던 H2 잔재(`sql/schema.sql`)를 제거해 스키마 산출물이 하나로 정리됐다.
- **실행 절차가 정직해졌다**(1.3). 404의 원인·조건·복구 절차·시연 선행 단계가 모두 명시됐다.
- 저장소 위생 양호: `build/`·`.gradle/`·`.idea/`·`logs/` 모두 미추적.

### 5.2 🟠 남은 문서 이슈

- **Swagger에 `@ApiResponse`가 0건.** 모든 오퍼레이션이 기본 200만 보여준다. README가 정의한 400/403/404/409/423/429/503 계약이 **Swagger에는 전혀 없다.** happy path(구체 제네릭 덕에 DTO 스키마 렌더링, `window`의 `allowableValues` 드롭다운, `X-user-Id` 필수 헤더 노출)는 충실하다.
- POST 3종이 `CommResponse<CommResponseStatus>`로 선언돼 Swagger가 `data`를 **오류 코드 enum**으로 표시한다. 실제로는 `null`이라 `non_null`이 제거하므로 **문서가 실제 응답과 다르다.** `CommResponse<Void>`가 맞다.
- `X-user-Id`에 설명이 없어, 수락/거절 시 **수신자여야 한다**는 핵심 제약을 Swagger만 보고는 알 수 없다.
- `architecture.png`(864KB)는 H2 시절 그림이고 README가 무효를 명시(공개된 부채). 코드가 아니라 이번 정리 범위에서 제외.
- `.gitignore`의 `.md`/`.pdf`는 그 이름의 파일만 매칭하는 no-op(의도가 `*.md`/`*.pdf`였다면 동작한 적 없음).

---

## 6. 남은 권고 (비용 대비 효과순)

1. **`@ApiResponse` 5개 메서드에 추가 + POST 반환형 `CommResponse<Void>` 교정** — 문서화 잔여 감점의 전부. README에 이미 쓴 내용을 어노테이션으로 옮기는 작업이다.
2. **조회 2종에 `X-user-Id` 선택적 수신**(미지정 시 1L 폴백) — 파라미터 2개로 다중 사용자 시연이 열린다. 보안 구현 불필요. **기능 점수를 올릴 유일한 항목.**
3. **`test` / `integrationTest` 태스크 분리** — Docker 없이 단위 테스트 20건이라도 돌게.
4. `@Parameter(description = ...)`로 `X-user-Id`에 "수락·거절은 수신자만" 명시.
5. `requester_id`/`receiver_id` 인덱스 추가.
6. `FRIENDSHIP_STATUS` → `FriendshipStatus` 개명(DDL·테스트 연쇄 포함).

---

## 7. 총평

**현재 ≈ 85점. 5년차 기대치를 충족하며, 정리 전보다 "신뢰할 수 있는 코드베이스"에 가까워졌다.**

가장 인상적인 지점은 그대로다 — **명세 계약을 테스트로 고정했다.** snake_case 키 존재가 아니라 camelCase 별칭의 **부재**를, `window` 필드와 함께 `totalPages`의 **부재**를, 윈도우 경계를 고정 `Clock`으로 **12:00임**을 단언한다. "명세대로 구현했다"를 넘어 **"명세가 코드에서 다시 이탈하지 못하게 막았다"**는 뜻이고, 리팩토링을 계속할 코드베이스에서 정확히 필요한 태도다.

이번 정리의 실익은 두 가지다. 첫째, **조용히 실패하는 종류의 버그**를 하나 없앴다 — Hibernate 해시 의존은 테스트도 컴파일러도 잡아주지 않는 유형이라, 발견 비용이 가장 비싼 부류였다. 둘째, **평가자의 첫 5분**을 복구했다. clone → `compose up` → `bootRun` → 아무 API나 호출 → 404라는 흐름은 코드 품질과 무관하게 모든 걸 가리는데, README 몇 줄로 해소됐다.

부수적으로 드러난 사실 하나가 시사적이다. `FriendFailureApiTest`가 **프로덕션에 존재하지 않는 예외 경로**(`CommException`)를 검증하고 있었다. 테스트가 녹색이어도 실제 경로를 짚지 않을 수 있다는 사례이고, 죽은 코드를 지우자 드러났다. 고아 코드 삭제가 단순한 미화가 아니라 **검증의 정확도를 올리는 작업**인 이유다.

남은 15점은 구조가 아니라 **마감**에 있다. Swagger가 README에 이미 쓰여 있는 오류 계약을 담지 못하고 있고, 고정 사용자 결정이 "만든 기능을 증명할 수 없는" 상태를 남긴다. 둘 다 설계를 바꾸지 않고 어노테이션과 선택적 파라미터로 닫히는 거리다.
