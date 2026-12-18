# 구매 내역 수집기 (수집 전용 중고 폰) 설계

집에 두는 안드로이드 중고 폰(수집 전용, 이하 수집 폰)이 쇼핑 앱의 영수증·주문 상세를 대신 열어 읽고, 공동생활비 장부의 그 결제 밑에 품목을 붙입니다.
그림 설명은 AI-Shared `projects/shared-budget/guides/2026-12-15-tablet-collector-plan.html`에 있습니다.

## 1. 범위

| 부분 | 위치 | 이번 단계 |
| --- | --- | --- |
| 장부 변경 (표·권한·함수) | `supabase/schema.sql`, `tests/` | 만든다 |
| 웹앱 데이터 함수 | `docs/js/api.js`, `tests/api.test.mjs` | 만든다 (화면은 Claude가 따로) |
| 수집기 앱 | `collector/` (새 안드로이드 앱) | 만든다 |
| 가게별 읽기 | 롯데마트 스마트영수증, 네이버페이 주문 상세 | 시험용 화면(`collector/fixtures`)으로 만든다 |
| 가게별 읽기 | 쿠팡, G마켓, 11번가, 옥션 | 화면 샘플을 받은 뒤 추가. 지금은 "준비 중"으로 꺼 둔다 |
| 가게별 읽기 (배달) | 배달의민족(`com.sampleapp`), 쿠팡이츠(`com.coupang.mobile.eats`) | 2026-12-15 실제 갤럭시 화면을 보고 길찾기·파서를 만든다 (시험용 화면 `collector/fixtures/baemin-*`, `coupangeats-*`). 수집 폰에서 실제로 돌려 보는 확인은 아직 |

## 2. 장부(Supabase) 변경

`schema.sql`은 다시 실행해도 기존 장부가 보존되어야 합니다 (`if not exists`, `add column if not exists`, 함수는 `create or replace`/필요 시 `drop function if exists` 후 재생성).

### 2.1 기존 표

- `transactions.paid_at timestamptz` (null 허용) 추가. `ingest_card_payment`가 받은 `p_paid_at`을 그대로 저장합니다. 지금은 날짜(`paid_on`)만 저장되어 1시간 안 짝 맞추기를 할 수 없습니다.
- `devices.kind text not null default 'card' check (kind in ('card', 'collector'))`, `devices.status jsonb`, `devices.status_at timestamptz` 추가.
- `create_device(p_label text, p_kind text default 'card')`. 기존 1인자 호출(`{p_label}`)이 그대로 동작해야 합니다. 옛 `create_device(text)`는 지우고 권한을 다시 줍니다.
- `ingest_card_payment`는 `kind = 'card'`인 기기만 받습니다. 수집기 코드로 부르면 지금과 같은 `invalid device code`(28000)입니다.
- 웹앱이 기기 목록에서 `kind, status, status_at`도 읽을 수 있게 열 권한을 줍니다.

### 2.2 새 표

`purchase_receipts` — 결제 한 건에 영수증·주문 하나.

| 칸 | 형식 | 규칙 |
| --- | --- | --- |
| transaction_id | uuid, 기본 키 | `transactions(id)` 참조, 결제가 지워지면 같이 지움 |
| device_id | uuid | `devices(id)`, 기기가 지워지면 null |
| source | text | `lottemart`, `coupang`, `naverpay`, `11st`, `gmarket`, `auction`, `baemin`, `coupangeats` 중 하나 |
| store_label | text | 1~100자. 예: `롯데마트 테스트점`, `테스트 브랜드스토어` |
| purchased_at | timestamptz | 영수증·주문 화면에 적힌 결제 시각 |
| items_total | integer ≥ 0 | 품목 금액 합 |
| discount_total | integer ≥ 0 | 할인 합 (양수로 저장) |
| delivery_fee | integer ≥ 0 | 배송비 |
| adjust_total | integer | 끝전 할인, 포인트·머니 사용 등 (음수 가능) |
| paid_amount | integer > 0 | 카드로 낸 금액 |
| receipt_key | text, unique | 64자 소문자 16진수. 기기가 `sha256("<source>:<영수증·주문 번호>")`로 만든 값. 원래 번호는 보내지 않음 |
| dismissed_at | timestamptz | 사람이 "품목 지우기"를 누르면 채움. 다시 수집하지 않음 |
| created_at | timestamptz | 기본 now() |

`purchase_items` — 영수증 한 장의 줄.

| 칸 | 형식 | 규칙 |
| --- | --- | --- |
| transaction_id | uuid | `purchase_receipts(transaction_id)` 참조, 같이 지움 |
| line_no | integer 1~200 | `(transaction_id, line_no)` unique |
| kind | text | `item`, `discount`, `delivery`, `adjust` |
| name | text 1~200자 | 품목·할인 이름 |
| unit_price | integer | item만, null 가능 |
| quantity | integer 1~9999 | item만, null 가능 |
| amount | integer | item·delivery ≥ 0, discount ≤ 0, adjust 부호 자유 |
| applies_to | integer | 특정 품목에 붙은 할인이면 그 품목의 line_no |

합계 규칙: 모든 줄 `amount`의 합 = `paid_amount`. 그리고 `items_total` = item 합, `discount_total` = −(discount 합), `delivery_fee` = delivery 합, `adjust_total` = adjust 합.

권한: 두 표 모두 RLS를 켜고 `is_member()`인 로그인 사용자만 읽습니다. 사용자가 바꿀 수 있는 것은 `purchase_receipts.dismissed_at`뿐입니다. 쓰기는 아래 함수로만 합니다.

### 2.3 새 함수 (anon·authenticated에 실행 권한, 기기 코드로 확인)

모두 `ingest_card_payment`처럼 `security definer`, `search_path = ''`, 토큰 해시로 기기를 찾고 `revoked_at is null and kind = 'collector'`가 아니면 28000 오류입니다. 성공하면 `devices.last_used_at`을 갱신합니다.

1. `collector_pending_payments(p_token text) returns json`
   - 대상: `source = 'auto'`, `amount > 0`, `paid_at`이 있고 최근 3일 안, `purchase_receipts`에 줄이 없는(지운 것 포함) 결제.
   - 돌려주는 값: `[{id, amount, merchant, paid_at}]`, `paid_at` 오래된 순, 최대 50건.
2. `collector_submit_purchase(p_token text, p_transaction_id uuid, p_receipt jsonb) returns json`
   - `p_receipt`: `{source, store_label, purchased_at, items_total, discount_total, delivery_fee, adjust_total, paid_amount, receipt_key, lines: [{line_no, kind, name, unit_price, quantity, amount, applies_to}]}`.
   - 서버에서 다시 검사: 결제가 위 대상 조건을 만족, `paid_amount = transactions.amount`, `|purchased_at − paid_at| ≤ 60분`, 줄 1~200개, 각 칸 규칙, 2.2의 합계 규칙.
   - 결과: `{"status": "added"}`, 이미 있으면 `duplicate`, 검사 실패면 `mismatch`, 대상 결제가 없으면 `not_found`. 오류 메시지·결과에 영수증 원문을 넣지 않습니다.
3. `collector_report_status(p_token text, p_status jsonb) returns json`
   - 4KB 이하 JSON만 받아 `devices.status`, `status_at`에 저장합니다.
   - 모양: `{app_version, pending, unreadable, stores: {lottemart: {enabled, state, last_ok_at, note}}}`. `state`는 `ok`, `login_required`, `blocked`, `layout_changed`, `not_ready`, `disabled`.

### 2.4 웹앱 데이터 함수 (`docs/js/api.js`, 화면은 건드리지 않음)

- 결제 id 목록으로 영수증과 줄을 가져오는 함수 (지운 것 제외, 줄은 `line_no` 순).
- 영수증 "품목 지우기" (`dismissed_at = now()`).
- 기기 만들기에 종류(`card`/`collector`) 인자 추가, 기기 목록에 `kind`, `status`, `status_at` 포함.

## 3. 수집기 앱 (`collector/`)

### 3.1 기본

- 별도 앱: 패키지 `com.taxioo.budgetcollector`, 이름 "구매 내역 수집기", minSdk 26, compile/target 35.
- 빌드 도구는 내 자산 앱과 같은 판(AGP 8.7.3, Kotlin 2.0.21, Gradle 래퍼 동일). **새 라이브러리를 넣지 않습니다** (오프라인 캐시로 빌드). 시험용으로 `junit:junit:4.13.2`, `org.json:json:20240303`만.
- 빌드: `cd collector && JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home ./gradlew testDebugUnitTest assembleDebug`
- 권한: `INTERNET`, `WAKE_LOCK`, `RECEIVE_BOOT_COMPLETED`. SMS·알림 읽기·모든 앱 목록 권한은 쓰지 않습니다. `allowBackup=false`.
- 연결 코드: 웹앱이 만든 `SB1.<base64url JSON {u, k, t}>` 형식 그대로 (내 자산 앱 `SharedBudgetConnection.parse`와 같은 검사). 앱 저장소에만 두고 화면·로그에 표시하지 않습니다.

### 3.2 한 바퀴

1. `AlarmManager.setAndAllowWhileIdle(RTC_WAKEUP)`로 약 15분마다 깨어납니다. 부팅 후 다시 예약합니다.
2. `collector_pending_payments`를 부릅니다. 화면은 아직 켜지 않습니다.
3. 결제마다 가게를 정합니다 (가맹점 이름에서 공백 제거, 소문자):
   `롯데마트`→lottemart, `쿠팡이츠`·`coupangeats`→coupangeats (쿠팡보다 먼저 본다), `쿠팡`·`coupang`→coupang, `배달의민족`·`우아한형제들`·`배민`·`baemin`·`woowa`→baemin, `네이버`·`naver`·`npay`→naverpay, `11번가`·`11st`→11st, `지마켓`·`g마켓`·`gmarket`→gmarket, `옥션`·`auction`→auction. 그 밖은 건너뜁니다.
4. 시도 조건: 결제 시각 + 10분이 지났고, 같은 결제의 마지막 시도에서 1시간이 지났고, 그 가게가 켜져 있고 쉬는 중이 아니며, 오늘 그 가게를 연 횟수가 12번 미만.
5. 할 일이 있으면 화면을 켜고(투명 액티비티 `setTurnScreenOn`/`setShowWhenLocked` 또는 wake lock), 접근성 서비스가 그 가게의 "길찾기 순서"를 실행합니다.
6. 상세 화면 글자를 메모리에서 읽어 파서에 넘기고, 합계 검사가 맞고 짝이 맞으면 `collector_submit_purchase`.
7. 끝나면 `GLOBAL_ACTION_HOME`, 이어서 `GLOBAL_ACTION_LOCK_SCREEN`(API 28+)으로 화면을 끕니다.
8. `collector_report_status`로 상태를 보냅니다.

### 3.3 길찾기 순서 (가게별, 데이터로 정의)

단계 종류: `launch(package)`, `tapLabel(text)`, `waitFor(text, timeoutMs)`, `findRow(amount, paidAt)`, `scrollForward(max)`, `readDetail(untilText)`, `back`.
화면을 기다릴 때는 최대 15초, 탭 사이에는 0.8~2.0초 무작위로 쉽니다.

| 가게 | 순서 (기기에서 다시 확인 필요) |
| --- | --- |
| 롯데마트 `com.lottemart.lmscp` | launch → 아래 탭 `스마트영수증` → `구매내역` 기다림 → 행 찾기: `71,290원` 같은 금액 + `2026.01.10(토) 18:30:12` 형식 시각이 결제 ±60분 (이번 달에 없으면 `이전달` 한 번) → 행 누름 → `결제금액` 기다림 → 읽기 |
| 네이버페이 `com.naverfin.payapp` | launch → 아래 탭 `결제` → `전체 결제내역` → 행 찾기: `01. 10. 20:15 결제`(연도는 결제 연도) + `11,950원` → 그 행의 상품명 글자를 누름 → `주문 상세정보` 기다림 → 읽기 |

행 찾기는 금액 글자와 시각 글자를 모두 담은 가장 작은 "누를 수 있는" 묶음을 고르고, 그 안의 상품명·가게명 글자를 눌러 상세로 갑니다.

### 3.4 안전장치 (반드시 시험)

- 누르기는 접근성 `ACTION_CLICK`(또는 그 칸 중앙 탭)만 씁니다. 글자 입력(`ACTION_SET_TEXT`), 스위치·체크박스(`checkable`), 입력칸(`editable`)은 절대 누르지 않습니다.
- 누를 칸의 글자와, 그 칸 안의 "따로 누를 수 없는" 자식 글자에 아래 말이 있으면 누르지 않습니다:
  `삭제`, `취소`, `로그아웃`, `탈퇴`, `구매확정`, `반품`, `교환`, `환불`, `결제하기`, `구매하기`, `바로구매`, `주문하기`, `장바구니`, `담기`, `동의`, `받기`, `송금`, `충전`, `선물`, `신청`, `해지`, `변경`, `설정`, `등록`, `발급`.
  예: 롯데마트 `스마트영수증만 받기`, `개인정보 (CI) 수집 및 이용 동의`, 네이버 `삭제`, `구매확정하고 597원 받기`, `로그아웃`은 거부되어야 합니다.
- 팝업 닫기로는 `닫기`, `창닫기`, `오늘 하루 보지 않기`, `다시 보지 않기`만 허용합니다.
- 화면에 `로그인`이 보이고 기대한 화면이 아니면 그 가게를 `login_required`로 두고 6시간 쉽니다. `보안문자`, `자동입력`, `비정상`, `인증`이 보이면 `blocked`로 24시간 쉽니다. 기대한 글자를 못 찾으면 `layout_changed`.

### 3.5 개인정보

- 화면 원문은 메모리에서만 다루고 파일·로그·서버에 남기지 않습니다. `Log`에는 가게·단계·결과 코드만.
- 서버로는 2.3의 허용 칸만 보냅니다. 배송지, 받는 사람, 연락처, 카드 번호, 포인트 번호·잔액, 상품 바코드는 파서가 읽지 않습니다.
- 영수증·주문 번호는 `receipt_key` 해시로만 보냅니다.

### 3.6 파서 (가게별, 입력 = 화면 트리를 깊이 우선으로 훑은 글자 목록)

공통 결과: `Receipt(source, storeLabel, purchasedAt, lines, itemsTotal, discountTotal, deliveryFee, adjustTotal, paidAmount, rawKey)`. 2.2의 합계 규칙이 맞지 않으면 실패로 돌려줍니다.

**롯데마트 스마트영수증** (`fixtures/lottemart-detail.json`)
- `롯데쇼핑(주) 롯데마트 OO점` → storeLabel `롯데마트 OO점`. `[등록] YYYY-MM-DD HH:MM` → purchasedAt(서울 시간).
- `NNN 상품명`이 품목 시작. 앞의 `*`(면세 표시)는 이름에서 뺍니다. 이어지는 줄에서 숫자 3개(단가·수량·금액)를 찾습니다. 바코드가 여러 줄로 나뉘어 숫자만 있는 줄(예: `00004`)이 끼어도 됩니다.
- `[라벨] … -금액`은 바로 앞 품목에 붙은 할인. 금액이 없는 `[M+N] 1+1덤` 줄은 버립니다.
- `합    계` = itemsTotal, `자사할인` = discountTotal, `결제금액` = paidAmount, 할인 상세의 `단수할인 -N` = adjust 줄.
- 26자리 숫자 줄(처음 나온 것) = rawKey. 카드·L.POINT 구역은 읽지 않습니다.
- 기대 결과: 품목 7개(합 94,960), 할인 3줄(−10,320 → 3번, −3,447 → 5번, −9,900 → 8번), adjust −3, paidAmount 71,290, purchasedAt 2026-01-10T18:30+09:00, storeLabel `롯데마트 테스트점`.

**네이버페이 주문 상세** (`fixtures/naverpay-detail.json`)
- 맨 위 `YYYY.MM.DD. HH:MM:SS` → purchasedAt. `주문번호` 다음 숫자 → rawKey. `판매자명 X` → storeLabel X.
- `주문상품`과 `결제정보` 사이: `상품명 X`(같은 이름의 중복 칸은 하나로) → 품목, `수량` 다음 `N개`, `상품가격` 다음 숫자는 할인된 값이고 바로 뒤 원래 가격(`16,610`)이 있으면 그것을 품목 금액으로 씁니다.
- `결제정보` 구역: `상품금액` = itemsTotal, `쿠폰할인`·`…할인` = discount 줄, `배송비` = delivery(0이면 줄 생략), `포인트`·`머니` 사용 = adjust 줄, `카드 간편결제` 다음 금액 = paidAmount.
- `포인트 혜택` 이후와 `광고`가 붙은 묶음은 무시합니다 (광고 가격을 품목으로 읽으면 안 됨).
- 기대 결과: 품목 1개 `테스트 라면 묶음(120g X 20개)` 16,610원 × 1, 할인 `쿠폰할인` −4,660, 배송비 0, paidAmount 11,950, purchasedAt 2026-01-10T20:15:30+09:00, storeLabel `테스트 브랜드스토어`, rawKey `2026011000000001`.

### 3.7 짝 맞추기

`receipt.paidAmount == payment.amount` 이고 `|receipt.purchasedAt − payment.paid_at| ≤ 60분`. 둘 다 맞을 때만 보냅니다.

### 3.8 화면 (기능 위주로 단순하게, 모양은 Claude가 나중에 다듬음)

- 연결 코드 넣기/바꾸기, 접근성 권한 상태와 설정 열기, 배터리 최적화 제외 요청.
- 가게별 스위치와 상태(마지막 성공 시각, 쉬는 이유). 쿠팡·G마켓·11번가·옥션은 "준비 중"으로 꺼져 있음.
- "지금 한 번 확인", "길찾기 시험(보내지 않음)": 단계별 성공·실패만 보여 주고 글자 원문은 보여 주지 않음.

## 4. 시험

- 파서: 위 기대 결과를 그대로 확인. 합계가 1원이라도 다르면 실패하는지.
- 안전장치: `fixtures/lottemart-list.json`, `fixtures/naverpay-list.json`에서 거부되어야 할 칸이 모두 거부되는지, 행 찾기가 올바른 행(롯데마트 71,290원 1월 10일, 네이버 11,950원 1월 10일)을 고르는지.
- 짝 맞추기와 가게 고르기, 시도 간격·하루 횟수 제한.
- 장부: `tests/`의 기존 방식으로 새 표·함수·권한(다른 종류 코드 거부, 합계 불일치 거부, 중복, 3일 지난 결제 제외, 일반 사용자 쓰기 불가)을 확인.

## 5. 기기에서 확인할 것 (수집 폰이 생긴 뒤)

1. 같은 계정으로 수집 폰에도 로그인되는지 (특히 네이버페이, 롯데마트 L.POINT).
2. 길찾기 순서의 실제 글자와 누를 칸.
3. 화면 잠금이 없을 때 앱이 스스로 화면을 켜고 끄는지.
4. 쿠팡·G마켓·11번가·옥션 화면 샘플을 받아 파서 추가.

## 6. 수집 폰 고르기·준비 (2026-12-15 태블릿에서 중고 폰으로 변경)

- 기기: **갤럭시 점프3** (중고, 2026-12-15 사용자 결정). 수집기는 안드로이드 8 이상이면 돌아가므로 그대로 쓴다. 메모리는 4GB면 충분(쇼핑 앱을 한 번에 하나만 연다).
- 설치는 USB 연결(adb)로 한다. APK 파일을 폰에서 직접 열어 설치하면 안드로이드 13부터 생긴 '제한된 설정' 때문에 접근성 스위치가 잠길 수 있다. 그때는 설정 → 애플리케이션 → 구매 내역 수집기 → 오른쪽 위 ⋮ → '제한된 설정 허용'.
- 화면 크기: 파서와 시험 화면은 휴대폰 화면에서 받았으므로 폰이 태블릿보다 잘 맞는다.
- 유심 없이 와이파이로 쓴다. 충전기를 늘 꽂아 두고, 갤럭시 배터리 보호(최대 85%)를 켠다.
- 화면 잠금은 '없음' 또는 '밀어서 잠금 해제'. PIN·패턴·지문은 수집기가 풀지 않는다(자동 해제는 만들지 않음). 잠금 때문에 못 열면 가게 상태는 그대로 두고 `status.screen_locked = true`를 보내며, 웹앱 설정 카드가 경고를 띄운다. 한 시간 뒤 다시 시도.
- 잠금이 없는 폰에 쇼핑 앱이 로그인돼 있으므로: 비밀번호 없는 결제는 끄고, 쇼핑 앱 자동 업데이트를 끄고, 집 밖으로 가져가지 않는다.
- 배터리 최적화에서 수집기를 빼고, 갤럭시 '절전 앱' 목록에 들어가지 않게 한다.

## 7. 배달 앱 (배달의민족·쿠팡이츠)

2026-12-15 사용자 갤럭시(안드로이드 17)에서 두 앱의 화면 글자를 읽어 확인했다. 실제 화면 글자·사진은 맥의 임시 폴더에만 두었고, `collector/fixtures`의 배달 앱 예시는 구조만 따르고 가게·메뉴·금액·주소·전화번호는 모두 지어낸 값이다.

### 7.1 배달의민족

- 길: 앱 열기 → 아래 탭 '주문내역'(화면 설명 글자는 '하단탭바 주문내역탭', 스스로 눌리는 칸이 아니라 좌표로 누름) → 주문 목록 → 그 주문의 '주문상세' → 상세 화면.
- 목록은 웹 화면이고, 한 주문의 글자들이 묶음 없이 형제로 이어진다. 날짜는 '1. 10 (토)'처럼 월·일만 있고 시각이 없다. '결제금액' 뒤에 할인 전 금액과 실제 결제금액이 차례로 나온다.
- 짝 맞추기: 월·일이 결제일과 같고 실제 결제금액이 카드 금액과 같은 주문이 딱 하나일 때만 연다. '함께주문'은 내 몫만 카드로 내므로 건너뛴다. 상세의 '주문일시'(분까지)가 카드 결제 시각 ±60분 안이어야 보낸다.
- 상세: 메뉴 한 줄이 '이름가격:  (단가)합계원수량개'로 한 칸에 붙어 나온다. 결제 정보는 메뉴금액·배달팁·총 할인받은 금액(아래에 할인 항목들)·결제금액 순서다. 결제금액 뒤의 '배달팁 0원!·할인' 요약과 배달 정보(전화번호·주소)는 읽지 않는다.
- 카드영수증의 가맹점 상호는 '(주)우아한형제들'로 확인했다. 카드 알림에 같은 이름이 오는지는 첫 실제 결제 때 다시 본다.

### 7.2 쿠팡이츠

- 길: 앱 열기 → 아래 탭 '주문내역' → '과거 주문 내역' 카드 → 그 카드의 '영수증' → 영수증 창.
- 카드 한 장에 가게·시각(분까지)·금액·'영수증'이 있다. 이 금액은 쿠팡캐시까지 합친 총 결제금액이라 카드로 나간 돈보다 클 수 있다.
- 짝 맞추기: 시각이 카드 결제 ±10분이고 목록 금액이 카드 금액 이상인 카드가 딱 하나일 때만 연다.
- 영수증 창은 화면 id로 나뉜다: 가게(storeName), 주문번호(pickupId, 짧은 번호라 시각과 묶어 구분), 시각(createdTime), 메뉴·옵션, 금액 줄(title/content). 'OO 카드 결제'가 장부의 카드 금액이고, '쿠팡캐시 결제'는 adjust(−)로 적는다.
- 카드 알림의 가맹점 이름은 아직 못 봤다. 쿠팡이츠가 그냥 '쿠팡'으로 오면 쇼핑 쿠팡과 섞이므로 규칙을 고친다.

### 7.3 공통

- 앱을 그냥 열면 지난번에 열어 둔 상세 화면에서 다시 시작해 길을 잃는다(배민에서 실제로 확인). 그래서 모든 가게 앱을 매번 첫 화면부터 연다.
- 누르면 안 되는 말: '재주문', '다시 주문', '같은 메뉴', '바로 주문', '찜', '리뷰', '문의'를 더했다. 목록의 각 주문 옆에 '같은 메뉴 담기'·'바로 주문'·'재주문하기' 버튼이 붙어 있기 때문이다.
- '만나서 결제'는 카드 결제가 아니라 장부에 안 들어오므로 대상이 아니다.
- 메뉴·옵션은 `item`, 배달팁·배달비는 `delivery`, 쿠폰·즉시할인·배민클럽 할인은 `discount`, 포인트·쿠팡캐시 사용은 `adjust`로 받는다.

## 8. flex 근무 기록 읽기 (2026-12-15 추가)

목적: 내 자산 앱의 규칙 9 "근무 중 매장 결제 → 개인"에 쓸 그날 근무 시간을 수집 폰이 flex 앱(`team.flex.app`)에서 읽어 장부의 `work_days`에 넣는다. 약속(표·함수 모양)은 `notes/CONTRACT.md` 5장을 따른다. 설계 그림은 AI-Shared `projects/shared-budget/guides/2026-12-15-shared-rules-plan.html`.

2026-12-15 사용자 갤럭시(flex 2.153.0)에서 화면 글자를 읽어 확인했다. 실제 화면 기록은 맥의 임시 폴더에서만 보고 지웠고, `collector/fixtures/flex-*.json`은 구조만 따르고 날짜·시각·이름은 모두 지어낸 값이다. 이 예시에는 칸 위치 `b: [left, top, right, bottom]`이 들어 있다(좌표로 누르는 칸 때문).

### 8.1 언제

- 매일 20:30에 한 번(21:00 저녁 확인보다 먼저). 실패하면 20:45, 21:00에 다시. 쇼핑 앱 바퀴와 겹치지 않게 한 바퀴 안에서 차례로 한다.
- 수집 폰은 집에만 두고 flex에는 회사 계정으로 로그인해 둔다. 로그인이 풀리면 `stores.flex.state = 'login_required'`.

### 8.2 길

1. flex를 첫 화면부터 연다(7.3과 같은 이유).
2. 아래 탭 '일정'(화면 설명 글자 `일정`, 아래 탭 줄 안의 칸)을 누른다. 첫 화면 가운데 '일정' 묶음이 아니라 아래 탭이다.
3. 일정 화면에서 '내 일정' 칸 아래의 항목만 읽는다. 항목은 `value`='휴가' + 옆 글자 '하루 종일' 또는 '오후 2:00 - 오후 6:00'. **'동료 일정' 제목 아래는 남의 이름·휴가라 읽지도 저장하지도 않는다.** '내 일정 0'이면 '일정이 없는 날이에요.'가 나온다.
   flex는 화면에 보이는 접근성 노드만 읽고, 화면 밖에 있는 이전·다음 날짜 페이지는 통째로 건너뛴다.
4. 같은 화면 맨 위 근무 줄(누를 수 있는 묶음, '근무중'·'근무 내역이 없어요.'·'근무 8시간' 등)을 누른다.
   '내 일정' 위의 상태 줄에는 '근무중'·'휴가중'·'휴게중' 등이 표시된다.
   근무 줄은 `ACTION_CLICK`으로 누르고, 거절되면 줄 중앙이 화면과 목록 안에서 '내 일정' 제목보다 위에 있을 때만 그 지점을 한 번 터치한다.
5. 근무 기록 목록(제목 '12. 27 - 1. 26' 같은 주기)이 열린다. 날짜마다 한 묶음이고, 끝난 날은 `8시간`, 출퇴근 `오전 9:05 - 오후 6:05`, `9시간 · 근무` 또는 `9시간 · 재택근무`, 점심 `오후 12:00 - 1:00`이 나온다. 오늘은 진행 중이라 `3시간 30분` 같은 흐른 시간만 있다. 주말·기록 없는 날·앞날은 날짜와 요일만 있다.
6. 오늘 날짜가 보일 때까지 아래로 넘기며 읽는다(최대 8번). 주기 첫날부터 오늘까지 모은다.
7. 뒤로 두 번, 이어서 홈으로 나간다.

### 8.3 읽은 것을 하루 기록으로 바꾸기

| flex에서 본 것 | `kind` | 시각 |
|---|---|---|
| 출퇴근 범위 + `· 근무` | `office` | 범위 그대로(오후 12시는 정오, 오전 12시는 자정) |
| 출퇴근 범위 + `· 재택근무` | `remote` | 범위 그대로 |
| 오늘, 흐른 시간만 | `in_progress` | `start_at` = 읽은 시각 − 흐른 시간(분 단위) |
| 날짜·요일만 | `none` | 없음 |

- 휴가는 오늘 것만 일정 화면에서 읽어 `leaves`에 넣는다. 지난날의 휴가는 다음 날 목록에서 다시 확인하지 못하므로 그날 저녁에 읽은 것이 기록으로 남는다.
- 사용자는 퇴근을 찍지 않는다. flex가 출근 + 9시간으로 퇴근을 채우므로 끝 시각은 실제 퇴근이 아닐 수 있다. 내 자산 앱은 출근부터 19시까지(적힌 끝이 더 늦으면 그때까지)를 근무로 본다.
- 같은 날짜는 덮어쓴다. 다음 날 저녁에 읽으면 어제의 `in_progress`가 `office`로 바뀐다.
- 화면 글자 원문은 메모리에서만 다루고, 장부로는 날짜·종류·시각·휴가 시간만 보낸다.

### 8.4 누르면 안 되는 것 (flex)

- 금지 말 더하기: `출근`, `퇴근`, `정시`, `근무등록`, `휴가등록`, `미팅`, `추가`, `수정`, `요청`, `승인`, `저장`, `제출`, `보내기`. (기존 목록의 `등록`, `신청`, `취소`, `삭제`, `변경`, `설정`도 그대로.)
- 첫 화면과 일정 화면 아래쪽 카드의 **'정시 퇴근' 버튼**은 누르면 회사 근무 기록이 바뀐다. 이 버튼이 들어 있는 카드 전체를 누르지 않는다.
- 근무 기록 목록의 날짜마다 붙은 **이름 없는 버튼**(근무 추가로 보임), 오른쪽 위 '더보기'·'period work setting', 일정 화면 오른쪽 위 아이콘 셋(그중 '+')은 누르지 않는다.
- flex에서 누르는 칸은 셋뿐이다: 아래 탭 '일정', 일정 화면의 근무 줄, 뒤로 가기. 글자도 설명 글자도 없는 칸은 flex에서 누르지 않는다.
- 주간 날짜 줄(`weeklyViewPager`)은 숫자가 그림으로만 그려져 글자로 읽히지 않는다. 날짜를 골라 누르지 않고 위 길(근무 기록 목록)로 여러 날을 한 번에 읽는다.
