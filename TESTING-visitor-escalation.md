# TESTING-visitor-escalation — 방문자의 질문도 Claude 로(자동 넘김의 방문자 한도)

기준: 명세 `docs/cross-cutting/plans/2026-12-03/chat-visitor-escalation/requirement-spec.md`(study-note 저장소 — 합의 12-03) **2절 불변식 1~7 · 9 · 11 · 12 와 7절(기본으로 정한 것)**. backend main `253383d` 위.
테스트는 명세에서 썼다(구현을 보지 않았다 — 이 작업의 구현은 아직 없다). 뼈대는 테스트가 컴파일되는 데 필요한 공개 표면뿐이고 동작은 **늘 닫는다**(방문자를 넘기지 않는다) — **뼈대로는 새 테스트가 빨강**이다.

## 돌리는 법

```sh
docker build --target test .                                        # 단위(새 테스트 포함 — 계수의 계약은 원자 증가를 지키는 가짜 Redis 로)
bash scripts/engine-test.sh                                         # 엔진(@Tag("engine") — 실제 PostgreSQL + 실제 Redis)
bash scripts/engine-test.sh --tests '*RedisVisitorQuotaEngineTest'  # 계수의 계약만 실제 Redis 로
```

`scripts/engine-test.sh` 는 이 작업에서 Redis 컨테이너(`redis:7-alpine`)를 하나 더 띄우고 `BACKEND_TEST_REDIS_URL=redis://<컨테이너>:6379` 를 넘기게 고쳤다(새 의존성 없음 — Spring Data Redis · Lettuce 는 이미 있다). 값이 없으면 `RedisVisitorQuotaEngineTest` 는 **실패한다**(건너뛰지 않는다).
이 PC 의 java 는 1.8 이라 `./gradlew` 를 직접 돌리지 않는다.

## 테스트 목록 — 각각이 지키는 명세의 줄

| 클래스 | 수 | 지키는 줄 |
|---|---|---|
| `chat/domain/VisitorAddressTest` | 7 | 7절 "한 주소 = IPv4 그대로 · IPv6 앞 64비트" · 불변식 4 "꼴이 틀리면 → 넘기지 않는다" — 머리글 이름 · IPv4 그대로 · IPv6 의 정규 꼴(아래) · 뒤 64비트만 다르면 한 주소 · IPv4 를 담은 IPv6(`::ffff:a.b.c.d`)는 그 IPv4 · 꼴이 틀린 것 29가지 → null · 이름을 풀지 않음(DNS) |
| `chat/usecase/VisitorEscalationTest` | 18 + 1 | 불변식 1 · 2 · 3 · 4 · 7 · 11 — 한도 안의 방문자는 넘어감(이벤트 escalated → token → done · 계수에 주소 그대로) · 마감 170초 · **조건의 표**(로컬 실패 4 × 부를 곳 3 × 시간 2 × 주소 2 × 한도 2 = 96칸: 실행 자리 호출 수 · 계수를 물은 수 · 이벤트) · 한도 밖 셋 → 호출 0 · `llm_unreachable` · 이벤트 없음 · 주소 없음 → 계수를 묻지 않음 · 계수가 던지면 닫음 · 실제 계수로 저장소 실패 · 설정 0 · 열쇠 없음 → 닫음 · **주인은 주소 · 계수 · 설정과 무관하게 넘어가고 계수를 쓰지 않음** · 주인의 넘김은 계수를 올리지 않음 · **센 뒤에 부름**(가짜 · 실제 계수 둘 다) · 다섯 번 뒤 여섯째 · 일곱째는 부르지 않음 · 이력(출처 `claude` · 주소 없음 · 넘기지 않으면 0줄) · 로그 낱말 여섯 경우 한 줄씩 · 조건이 안 맞으면 `visitor escalation` 줄 없음 · 주소 · 해시가 어느 로그에도 없음(계수의 예외 글에 주소가 있어도) · 로컬이 살아 있으면 계수를 묻지 않고 이벤트가 같음 · (리뷰 1차) `counter_unavailable` 줄은 WARN(답 · 던짐 · 실제 계수의 저장소 실패 · 열쇠 없음) · 다른 낱말은 INFO |
| `shared/infra/VisitorQuotaContract`(추상) → `shared/infra/RedisVisitorQuotaTest`(가짜 Redis · 단위) | 15 + 3 | 불변식 2 · 3 · 4 · 5 · 6 · 7 — 한 주소 5/6 · 전체 20/21 · **한 주소의 한도를 넘은 요청은 전체를 올리지 않음** · 키의 꼴과 값 · IPv6 도 해시로만 · TTL 이틀 · **서울 자정이 경계**(23:59:59 → 00:00:00) · UTC 자정은 경계가 아님 · 저장소 실패 → `counter_unavailable`(던지지 않음) · 한도 0 이하 → 허락하지 않고 쓰지 않음 · 열쇠 없음 → `counter_unavailable` · 쓰지 않음 · **동시에 30 주소 → 정확히 20** · 한 주소가 동시에 30 → 5 · **채팅 서비스로 30 방문자가 한꺼번에 → 실행 자리 호출 ≤ 20(= 20)** · 거절 6가지 · 끊김 → 계수를 되돌리지 않음 / (단위만) 해시 열쇠의 가르기 셋 |
| `chat/engine/RedisVisitorQuotaEngineTest` | 15 | 위 계약 전부를 **실제 Redis** 로 — `@Tag("engine")` |
| `chat/api/ChatVisitorEscalationControllerTest` | 10 | 불변식 1 · 4 · 7 · 9 · 11 · 10(한도라는 것을 알리지 않음) — 머리글이 있고 한도 안이면 SSE 로 넘어감 · IPv6 머리글 → 64비트로 계수에 · 머리글 없음 · 빈 값 · 글자 · 범위 밖 · 목록 · 포트 · **머리글 둘** → 넘기지 않음 · 계수를 묻지 않음 · `no_address` 한 줄 · 한도 밖 → SSE 가 정확히 `event:error data:{"code":"llm_unreachable"}` 하나 · 옛 글자 흐름은 넘기지 않음 · **머리글로 주인이 되지 않음**(값이 주인 쿠키의 값이어도 · 판정 로그 `owner=false`) · 주인은 머리글이 있어도 계수를 쓰지 않음 · **단추는 머리글이 있어도 403 `owner_only`** · **로컬이 살아 있으면 머리글이 있어도 SSE 가 바이트까지 같음** · 주소 · 해시가 응답(몸 · 머리) · 이력 · 로그에 없음 + 이력에 출처 `claude` |
| `shared/infra/VisitorQuotaConfigurationTest` | 5 + 6 | 7절 설정 — 설정 없음 · 0 → 꺼짐(저장소에 안 씀) · 설정한 한도대로 · 해시 열쇠는 `CLAUDE_RUNNER_SECRET` 에서 · 그 비밀값이 없거나 비면 닫음 / (리뷰 1차) 뜰 때의 한 줄 — `on` 은 넷이 모두 맞을 때만 · `off (limit_zero)` · `off (no_secret)` · `off (no_runner)` · 까닭이 여럿이면 차례대로 하나 · 비밀값 없음 |
| `chat/VisitorQuotaWiringTest` | 1 | 앱이 뜨면 `VisitorQuotaPort` 빈은 하나(`RedisVisitorQuota` · 설정의 20 · 5) · **`ChatService` 가 그 빈을 쓴다**(계수 없이 만든 생성자 — 늘 닫힘 — 가 주입되면 운영에서 방문자가 넘어가지 않는다) |

### 뜻이 좁혀진 기존 테스트(명세 5절)

| 파일 | 고친 것 |
|---|---|
| `chat/usecase/ChatAutoEscalateTest` | 머리 KDoc 의 조건 문장 · 조건의 표 테스트 이름 `넘기는 것은 주인과 첫 시도의 연결 단계 실패와 실행 자리가 모두 맞을 때뿐이다` → `주소 없는 방문자는 넘기지 않고 주인은 첫 시도의 연결 단계 실패와 실행 자리가 모두 맞을 때만 넘긴다` · 그 표의 칸마다 **열린 한도**(`FakeVisitorQuota` → ALLOWED)를 주고 "주소 없이 계수를 물었다"를 더 본다(막는 것이 주소 없음뿐임을 보이려고) · `service()` 에 계수 인자(기본 `CLOSED`) |
| `chat/api/ChatClaudeControllerTest` | 머리 KDoc · `주인이 아닌 요청은 Claude 쪽을 부르지 않고 llm_unreachable 그대로다` → `방문자 주소가 없는 방문자의 요청은 한도가 열려 있어도 Claude 쪽을 부르지 않고 llm_unreachable 그대로다`(열린 한도를 주고 계수를 묻지 않음을 더 본다) · `streamingService()` 에 계수 인자(기본 `CLOSED`) |
| `chat/api/ChatEscalateOwnerTest` | 머리 KDoc 만("어떤 경우에도" → "단추로는 어떤 경우에도") — 테스트는 그대로 |

### 시그니처를 따라 고친 줄(뜻은 그대로)

`chatService.chat(...)` 에 인자가 하나 늘어 mockk 의 `any()` 가 7개 → 8개: `chat/api/ChatControllerSseTest`(4줄) · `chat/api/ChatPracticePathTest`(1줄) · `content/api/HiddenDocumentPathTest`(1줄). 기본값 있는 인자를 사이에 넣었으므로 7개로 두면 **컴파일이 깨진다**(조용히 다른 겹침을 보는 일이 없다).

## 정한 것 (명세가 정하지 않은 것 — 구현 워커는 이 절을 계약으로 읽는다)

### 이름과 자리 — 뼈대에 있는 그대로(바꾸지 않는다)

| 자리 | 이름 · 꼴 |
|---|---|
| `chat/usecase/ports.kt` | `enum class VisitorQuotaResult(val word: String) { ALLOWED("allowed"), PER_ADDRESS_LIMIT("per_address_limit"), TOTAL_LIMIT("total_limit"), COUNTER_UNAVAILABLE("counter_unavailable") }` · `interface VisitorQuotaPort { fun tryUse(visitorAddress: String): VisitorQuotaResult }` + `VisitorQuotaPort.CLOSED`(늘 `COUNTER_UNAVAILABLE`) |
| `chat/domain/VisitorAddress.kt` | `object VisitorAddress { const val HEADER = "X-Visitor-Address"; fun normalize(raw: String?): String? }` |
| `chat/usecase/ChatService.kt` | 주 생성자 끝에 `private val visitorQuota: VisitorQuotaPort = VisitorQuotaPort.CLOSED`(**이 이름 — 배선 테스트가 리플렉션으로 본다**) · `@Autowired` 생성자 = `(source, chatStream, escalate, redis, requestLog, objectMapper, visitorQuota)` · 계수 없는 6인자 생성자(테스트용 — 늘 닫힘)는 남긴다 · `chat(requestId, sessionId, docPath, question, owner = false, receivedAt = null, visitorAddress: String? = null, companionDocPath: String? = null, onEvent)` — **`visitorAddress` 는 정규화를 거친 값**(서비스는 다시 정규화하지 않는다) |
| `shared/infra/RedisVisitorQuota.kt` | `class RedisVisitorQuota(redis: StringRedisTemplate, val totalPerDay: Int, val perAddressPerDay: Int, hashKey: ByteArray?, clock: Clock) : VisitorQuotaPort` · `companion fun deriveHashKey(secret: String?): ByteArray?` |
| `shared/infra/VisitorQuotaConfiguration.kt` | `@Configuration` 의 `@Bean fun visitorQuotaPort(redis, escalatePort: EscalatePort, @Value CLAUDE_VISITOR_DAILY_TOTAL:0, @Value CLAUDE_VISITOR_DAILY_PER_ADDRESS:0, @Value CLAUDE_RUNNER_SECRET:)` → `RedisVisitorQuota(redis, total, perAddress, deriveHashKey(secret), Clock.systemUTC())` — **`escalatePort` 는 리뷰 1차에서 더함**: 앱의 `EscalatePort` 빈(`EscalateConfiguration.escalatePort`)을 빈 인자로 받는다. 뜰 때의 줄에만 쓰고 계수는 그대로다 |

### 컨트롤러 — 머리글을 읽는 자리

- `POST /api/chat` 의 **SSE 길에서만** 머리글 `X-Visitor-Address` 를 읽어 `VisitorAddress.normalize` 를 거쳐 `chatService.chat(…, visitorAddress, ::send)` 로 넘긴다. 옛 글자 흐름 · `/escalate` · `/history` 는 머리글을 보지 않는다.
- 머리글이 **둘 이상**이면 주소 없음(null). 하나면 그 값을 정규화(꼴이 틀리면 null).
- 머리글은 `OwnerJudge` 에 닿지 않는다(주인 판정은 지금 그대로 쿠키 `study_owner` 하나).

### 서비스 — 넘김의 차례

로컬의 `LlmUnreachable` 를 받은 뒤:
1. 지금의 조건 셋(①`neverConnected` ②`escalate.autoEscalation` ③마감까지 20초 이상)이 아니면 지금처럼 던진다 — **계수를 묻지 않고 로그도 없다**.
2. 주인이면 지금처럼 넘긴다 — **계수를 묻지 않는다**(주소가 있어도 · 한도와 무관).
3. 방문자면: 주소가 null → 로그 `visitor escalation: no_address` 후 던진다(계수를 묻지 않는다). 주소가 있으면 `visitorQuota.tryUse(주소)` — **던지면 `COUNTER_UNAVAILABLE` 로 본다**(예외의 글은 로그에 싣지 않는다 — 주소가 섞일 수 있다). 결과의 낱말로 로그 `visitor escalation: <word>` 한 줄. `ALLOWED` 면 그 뒤에 `escalateInStream`(주인과 같은 이벤트 · 이력 · `claude run:` 로그) · 아니면 던진다(`llm_unreachable`).
- 로그 줄은 **`visitor escalation: <낱말>` 로 끝난다**(뒤에 칸을 붙이지 않는다 — 테스트가 `endsWith` 로 본다). 수준(리뷰 1차): `counter_unavailable` 만 **warning**(`requestLog.log(…, "warning")` — 로거의 WARN) · 다른 낱말(`allowed` · `per_address_limit` · `total_limit` · `no_address`)은 info 그대로. 낱말 · 줄의 꼴은 바꾸지 않는다.
- 계수를 되돌리는 길(감소 · 지우기)을 만들지 않는다.

### 방문자 주소의 꼴(`VisitorAddress.normalize`)

- null · 45글자 초과 → null.
- **IPv4**: 점 넷 · 마디마다 10진 0~255 · **앞의 0 금지**(`07` → null) · ASCII 숫자만 → **그대로** 돌려준다.
- **IPv6**: 16진 마디(1~4글자 · 대소문자 무관) 여덟, `::` 는 많아야 한 번(마디 0개 이상을 메움), 끝 마디 자리에 점 IPv4 를 허용. 대괄호 · 포트 · `%zone` · `/prefix` · 공백 · 쉼표 → null.
  - 앞 다섯 마디가 0 이고 여섯째가 `ffff`(**IPv4 를 담은 IPv6**) → 그 IPv4 의 점 꼴(모든 IPv4 방문자가 `0:0:0:0::/64` 하나로 묶이지 않게).
  - 그 밖에는 **앞 네 마디를 소문자 · 앞의 0 없이 `:` 로 잇고 `::/64` 를 붙인다**: `2001:0DB8:0001:0002:…` → `2001:db8:1:2::/64` · `2001:db8::1` → `2001:db8:0:0::/64`.
- 이름을 풀지 않는다(`InetAddress.getByName` 처럼 DNS 를 부를 수 있는 것을 쓰지 않는다).

### 계수(`RedisVisitorQuota.tryUse`)

- 열쇠(`hashKey`)가 null → `COUNTER_UNAVAILABLE`, 저장소에 닿지 않는다.
- `totalPerDay <= 0` 또는 `perAddressPerDay <= 0` → 허락하지 않고(낱말은 아래 "명세에 물을 것" — 테스트는 `ALLOWED` 가 아니고 다섯 낱말 안이면 받는다) 저장소에 닿지 않는다.
- 날짜 = `clock.instant()` 를 **`Asia/Seoul`** 로 바꾼 날(`LocalDate.now(clock)` 를 쓰지 않는다 — 시계의 zone 은 UTC 다) · `yyyy-MM-dd`.
- 키: `claude-visitor:<날짜>:address:<HMAC-SHA256(hashKey, 주소의 UTF-8) 의 소문자 16진수 64글자>` · `claude-visitor:<날짜>:total`. 주소 글자는 키에 넣지 않는다.
- 차례: ① 주소 키 `INCR` → `EXPIRE 2일` → 값이 `perAddressPerDay` 보다 크면 `PER_ADDRESS_LIMIT`(**전체 키에 닿지 않는다**) ② 전체 키 `INCR` → `EXPIRE 2일` → `totalPerDay` 보다 크면 `TOTAL_LIMIT` ③ 아니면 `ALLOWED`. 넘친 증가는 그대로 둔다(되돌리지 않는다).
- 쓰는 명령은 `redis.opsForValue().increment(key)` 와 `redis.expire(key, Duration)` 뿐 — 단위 테스트의 가짜 Redis 가 이것만 원자적으로 흉내 낸다(스크립트 · 파이프라인 · 트랜잭션 · `execute` 를 쓰면 단위 테스트가 그 동작을 보지 못한다). `increment` 가 null 이면 `COUNTER_UNAVAILABLE`.
- Redis 의 어떤 예외도 던지지 않고 `COUNTER_UNAVAILABLE`.

### 해시 열쇠의 출처 — `CLAUDE_RUNNER_SECRET` 에서 가른다

- `deriveHashKey(secret) = HMAC-SHA256(열쇠 = secret 의 UTF-8, 글 = "visitor-quota-v1" 의 UTF-8)`(32바이트) · null · 빈 · 공백뿐 → null(→ 계수가 닫힌다).
- 까닭: 그때 backend 의 비밀값 넷(`.env.example` · `docker-compose.yml`) 가운데 `CLAUDE_RUNNER_SECRET` 은 **실행 자리가 있을 때만 있고, 실행 자리가 없으면 자동 넘김 자체가 없다** — 열쇠가 없어 닫히는 경우가 "어차피 넘기지 않는 경우"와 겹친다. `OWNER_COOKIE_SECRET` 은 주인 판정과 묶여 있고(비면 방문자 계수까지 닫힌다 — 다른 기능이 엮인다) · `SYNC_SECRET` 은 동기화 호출의 인증이고 · `BRIDGE_SECRET` 은 옛 통로의 것이었다(지금은 옛 통로와 함께 지워져 compose 에 없다). 비밀값 원문은 쓰지 않고 가른 값을 쓴다(실행 자리에 같은 비밀값이 있어도 키의 해시를 거꾸로 맞춰 보려면 Redis 도 있어야 한다).
- 한계: `CLAUDE_RUNNER_SECRET` 을 바꾸면 그날의 계수가 새 키로 다시 시작된다(전체 20 · 실행 자리의 상한은 남는다).

### 설정

뜰 때의 한 줄(리뷰 1차 — `VisitorQuotaConfiguration` 이 INFO 로 꼭 한 줄):
- `visitor escalation quota: on (total=<전체> per_address=<한 주소>)` — 방문자가 **실제로 넘어갈 수 있을 때만**: 두 한도 > 0 · 해시 열쇠 있음(`deriveHashKey(CLAUDE_RUNNER_SECRET) != null`) · 받은 `EscalatePort.autoEscalation` 참.
- 아니면 `visitor escalation quota: off (<까닭>)` — `limit_zero`(한도 하나라도 0 이하 · 없음) → `no_secret`(열쇠 없음) → `no_runner`(자동 넘김을 하는 실행 자리 없음) 의 차례로 먼저 걸리는 하나.
- 값은 한도의 수뿐 — 비밀값 · 실행 자리의 주소는 싣지 않는다.

`CLAUDE_VISITOR_DAILY_TOTAL` · `CLAUDE_VISITOR_DAILY_PER_ADDRESS` — 코드의 기본 0(끔). compose 의 기본값 20 · 5(명세 7절)는 **이 테스트가 보지 않는다**(Docker 의 test 단계에 compose 파일이 없다) — 구현 워커가 `docker-compose.yml` 의 `x-app.environment` 에 `${CLAUDE_VISITOR_DAILY_TOTAL:-20}` · `${CLAUDE_VISITOR_DAILY_PER_ADDRESS:-5}` 로 더하고 `.env.example` 에 줄을 단다.

## 고장 내기(테스트 워커가 저장소 밖 참조 구현으로 — 12-03)

저장소 밖에 참조 구현을 써서 단위 797개 · 실제 Redis 계약 15개가 모두 초록인 것을 본 뒤, 한 줄씩 고장 내 빨개지는 테스트를 적었다(참조 구현은 지웠다 — 구현 워커는 자기 구현에서 다시 해 본다).

| 고장 | 빨개진 테스트(대표) |
|---|---|
| 한도 검사 빼기(전체 비교 없이 ALLOWED) | 전체는 스무 번까지 · 한 주소의 한도를 넘은 요청은 전체를 올리지 않는다 · 서른 주소 동시 · 서른 방문자 동시(호출 30) · 설정이 있으면 그 한도대로 |
| 부른 뒤에 세기 | Claude 를 부르기 전에 센다 · 실제 계수로 부르는 순간 이미 두 계수 · 다섯 조건의 표 · 한도 밖이면 부르지 않는다 · 계수가 던지면 닫는다 · 서른 방문자 동시 · 머리글로는 주인이 되지 않는다 외 5 (12개) |
| 주소 없이 넘기기 | 주소를 모르면 계수를 묻지 않고 넘기지 않는다 · 다섯 조건의 표 · 머리글이 없거나 꼴이 틀리면 · (좁힌) ChatAutoEscalateTest 조건의 표 · ChatClaudeControllerTest 의 주소 없는 방문자 · 옛 글자 흐름 외 (9개) |
| 저장소 실패에 열기 | 저장소가 답하지 않으면 counter_unavailable · 실제 계수로도 저장소가 답하지 않으면 넘기지 않는다 |
| 주소를 로그에 싣기 | 주소도 해시도 어느 로그에도 없다 · 응답과 이력과 로그에 없다 · 낱말 한 줄(endsWith) · no_address 한 줄 |
| 한 주소 초과에 전체를 올리기(전체 먼저 INCR) | 한 주소의 한도를 넘은 요청은 전체를 올리지 않는다 · 키의 값 · 서울 자정 · 한 주소 동시 서른 외 (단위 10 · 실제 Redis 8) |
| 읽고 나서 올리기(GET 후 INCR — 경합) | 서른 주소 동시 · 서른 방문자 동시(호출 23) — 가짜 · 실제 Redis 둘 다. 경합이라 확률적이다(한 번씩 돌려 둘 다 잡았다) |
| 주인도 계수를 쓰기 | 주인은 주소와 계수와 설정에 무관하게 넘어가고 계수를 쓰지 않는다 · 주인의 넘김은 계수를 올리지 않는다 · 주인은 머리글이 있어도 계수를 쓰지 않는다 |

## 명세에 물을 것

1. **한도 설정이 0 일 때의 로그 낱말** — 명세의 낱말 다섯에 "꺼짐"이 없다. 지금 계약은 `total_limit`/`per_address_limit`(테스트는 낱말을 고정하지 않는다). 운영에서 "꺼져 있음"과 "다 씀"을 가르려면 낱말을 하나 더해야 한다.
2. **해시 열쇠의 출처** — `CLAUDE_RUNNER_SECRET` 에서 가르기로 정했다(위 까닭). 다른 값(새 비밀값 `CLAUDE_VISITOR_HASH_SECRET` 등)을 원하면 바꿔야 한다.
