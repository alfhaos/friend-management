# 친구 관리 시스템

친구 신청·수락·거절과 친구 목록 조회를 구현한 Java/Spring Boot 개인 프로젝트입니다. 서로 교차하는 친구 신청은 동일한 Redis 락으로 처리합니다.

[대표 시나리오](#1-대표-시나리오) · [핵심 설계와 검증](#3-핵심-설계와-검증) · [실행 및 테스트](#4-실행-및-테스트)

## 1. 대표 시나리오

1. **신청** — 사용자 1이 사용자 2에게 친구를 신청하면 관계가 `REQUESTED`로 저장됩니다.

2. **수락** — 사용자 2가 요청 ID로 수락하면 관계가 `ACCEPTED`로 바뀝니다.

3. **조회** — 수락한 관계는 친구 목록 조회 대상이 됩니다.

```http
POST /api/friends/request
X-User-Id: 1
Content-Type: application/json

{"targetUserId": 2}
```

아래 예시는 시나리오의 요청 형식입니다. 현재 기본 브랜치의 빌드 상태는 [실행 및 테스트](#4-실행-및-테스트)를 참고하세요.

## 2. 구조와 처리 흐름

![아키텍처 구성도](portfolio-architecture.png)

기술 아이콘 출처 [Devicon](https://github.com/devicons/devicon) · [H2](https://github.com/h2database/h2database)

1. `LimitInterceptor`가 요청 제한을 확인합니다.

2. `FriendController`가 신청을 `FriendRequestFacade`에 전달합니다.

3. `FriendRequestFacade`가 락을 획득한 뒤 `FriendService`를 호출합니다.

4. `FriendService`가 JPA를 통해 H2의 친구 관계를 조회하고 변경 내용을 저장합니다.

목록 조회와 수락·거절은 컨트롤러가 서비스를 직접 호출합니다.

**기술 스택**

Java 21, Spring Boot 3.5.9, Gradle, Spring Data JPA, H2, Redis/Redisson, springdoc, JUnit 5/MockMvc

## 3. 핵심 설계와 검증

### 사용자 쌍 단위 분산 락

초기 구조에서는 서비스 트랜잭션이 커밋되기 전에 락이 해제될 수 있었습니다.

DB 유니크 제약의 대상은 `(requester_id, receiver_id)`입니다. A→B와 B→A는 컬럼 값의 순서가 다르므로 이 제약만으로 두 방향을 하나의 관계로 취급하기 어렵습니다.

[RedisLockUtil.java](src/main/java/com/apr/aprbackendassignment/util/RedisLockUtil.java)은 작은 ID를 앞에 둔 `lock:friendship:{minId}:{maxId}` 키를 만들고, 서비스는 두 방향에서 기존 관계를 조회합니다.

[FriendRequestFacade.java](src/main/java/com/apr/aprbackendassignment/util/FriendRequestFacade.java)는 트랜잭션 서비스 호출 전에 락을 획득하고, 호출이 반환되면 `finally`에서 소유 중인 락을 해제합니다. 신청 트랜잭션의 커밋·롤백을 락 해제보다 앞에 두는 구조입니다. 락 대기 시간은 5초, 임대 시간은 10초입니다.

[동시 신청 테스트](src/test/java/com/apr/aprbackendassignment/service/impl/FriendServiceImplTest.java)는 A→B와 B→A 요청을 동시에 보낸 뒤, 사용자 A가 보냈거나 받은 대기 요청이 총 1건인지 확인합니다.

### 요청 제한과 관계 상태

- 신청 경로에만 Redisson `RRateLimiter`를 적용합니다. 기본값은 같은 요청자 기준 1초에 10회이며 초과하면 HTTP 429를 반환합니다.
- 관계 한 행에 요청자·수신자·상태를 저장합니다. 현재 서비스의 상태 변경은 `REQUESTED → ACCEPTED` 또는 `REQUESTED → REJECTED`입니다.
- 수락 전에 두 사용자의 수락된 친구 수를 조회합니다. 사용자 쌍 락의 적용 범위는 신청 API입니다.

## 4. 실행 및 테스트

**현재 빌드 상태**  
[FriendServiceImpl.java](src/main/java/com/apr/aprbackendassignment/service/impl/FriendServiceImpl.java)의 `requestFriend`에 선언되지 않은 `currentUserId`, `targetUserId` 참조가 있습니다. 아래는 컴파일 문제를 해결한 뒤 사용할 기본 실행 환경입니다.

1. JDK 21, H2 TCP 서버, Redis를 준비합니다. 기본 연결은 H2 `jdbc:h2:tcp://localhost/~/apr`, Redis `localhost:6379`입니다.

2. [애플리케이션 설정](src/main/resources/application.yaml)을 로컬 환경에 맞추고, 조회에 사용할 ID 1과 요청 대상 사용자를 H2에 준비합니다. [H2 스키마 참고](sql/schema.sql)

3. 애플리케이션을 실행합니다.

   ```bash
   ./gradlew bootRun
   ```

4. [Swagger UI](http://localhost:8080/swagger-ui.html)를 엽니다.

Windows PowerShell에서는 `.\gradlew.bat bootRun`을 사용합니다.

컴파일 문제를 해결하고 위 의존성을 준비한 뒤 `./gradlew test`로 테스트를 실행합니다. Windows에서는 `.\gradlew.bat test`를 사용합니다.

- [FriendServiceImplTest.java](src/test/java/com/apr/aprbackendassignment/service/impl/FriendServiceImplTest.java)에 목록 조회, 신청·수락·거절, 요청 제한, A→B/B→A 동시 신청 시나리오가 있습니다. 테스트는 H2·Redis와 일부 고정 사용자·요청 데이터에 의존합니다.
- 기존 관계를 발견하면 먼저 예외를 던지므로 거절 후 재신청을 처리하는 하위 분기에는 도달하지 않습니다.

## 5. 상세 자료

### API

| 메서드 | 경로 | 입력 |
| --- | --- | --- |
| GET | `/api/friends` | 페이지·정렬 조건 |
| GET | `/api/friends/requests` | `window` 1d / 7d / 30d / 90d / over, 페이지·정렬 조건 |
| POST | `/api/friends/request` | `X-User-Id` 헤더, JSON `targetUserId` |
| POST | `/api/friends/accept/{requestId}` | `X-User-Id` 헤더, 요청 UUID |
| POST | `/api/friends/reject/{requestId}` | `X-User-Id` 헤더, 요청 UUID |

목록 API는 사용자 ID 1을 기준으로 조회합니다. 변경 API의 `X-User-Id`는 로컬 예제의 사용자 식별값입니다.

<details>
<summary>기존 아키텍처 구성도</summary>

![기존 친구 관리 아키텍처](architecture.png)

</details>
