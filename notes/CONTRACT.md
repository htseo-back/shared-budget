# 화면 ↔ 기능 약속 (Contract)

두 사람이 함께 쓰는 공동생활비 가계부. 이 문서는 파일 담당을 나누고,
서로 부르는 함수·데이터 모양을 고정한다. 바꿀 때는 이 문서를 먼저 고친다.

## 파일 담당

| 경로 | 담당 | 내용 |
|---|---|---|
| `docs/index.html`, `docs/css/app.css`, `docs/js/ui.js`, `docs/manifest.webmanifest`, `docs/icons/*` | Claude (화면) | 모양·배치·DOM 그리기. Supabase를 직접 부르지 않는다 |
| `docs/js/config.js` | Codex가 빈 틀 작성, 값은 사용자 정보로 Claude가 채움 | Supabase 주소·공개 키 |
| `docs/js/budget.js` | Codex | 기간·남은 돈 계산 (순수 함수, DOM·네트워크 없음) |
| `docs/js/api.js` | Codex | Supabase 호출 |
| `docs/js/main.js` | Codex | 로그인 흐름, 데이터 읽기, 계산 → `ui.render`, 이벤트 처리 |
| `supabase/*.sql` | Codex | 표·접근 규칙·함수 |
| `tests/*`, `package.json` | Codex | `node --test` |

GitHub Pages는 `docs/` 폴더를 그대로 보여 준다 (`docs/.nojekyll` 포함).
외부 라이브러리는 `https://cdn.jsdelivr.net/npm/@supabase/supabase-js@2/+esm` 하나만 쓴다. 빌드 단계 없음.

## 1. `docs/js/config.js`

```js
export const SUPABASE_URL = '';        // 예: https://abcd1234.supabase.co
export const SUPABASE_KEY = '';        // publishable(anon) 키. 공개돼도 되는 키
export const TIME_ZONE = 'Asia/Seoul';
```

둘 중 하나라도 비어 있으면 `main.js`는 `ui.showConfigMissing()`을 부른다.

## 2. `docs/js/ui.js` (Claude) — main.js가 부르는 쪽

```js
import { createUI } from './ui.js';
const ui = createUI(document.getElementById('app'), handlers);
```

### handlers (main.js가 만들어 넘김, 모두 Promise를 돌려줌)

| 이름 | 인자 | 돌려주는 값 |
|---|---|---|
| `signIn` | `{ email, password }` | 없음. 실패하면 한국어 `Error` throw |
| `signOut` | 없음 | 없음 |
| `addTransaction` | `{ amount, merchant, category, payerId, paidOn }` | 없음 |
| `updateTransaction` | `(id, { amount, merchant, category, payerId, paidOn })` | 없음 |
| `deleteTransaction` | `(id)` | 없음 |
| `saveSettings` | `{ totalBudget, groceryBudget, monthStartDay }` | 없음 |
| `createDeviceCode` | `{ label, kind }` — `kind`: `'card'`(갤럭시 카드 알림, 기본) 또는 `'collector'`(품목 수집 폰) | `string` 연결 코드 (한 번만 보여 줌) |
| `revokeDevice` | `(id)` | 없음 |
| `dismissReceipt` | `(transactionId)` 그 결제에 붙은 품목 지우기. 결제는 남고 수집 폰이 다시 가져오지 않음 | 없음 |
| `changeMonth` | `(offset)` -1 이전 기간 / +1 다음 기간 / 0 이번 기간 | 없음 (끝나면 main.js가 `ui.render` 다시 부름) |
| `refresh` | 없음 | 없음 |

- `amount`: 원 단위 정수. 지출은 양수, 환불·취소는 음수.
- `category`: `'grocery'`(장보기) 또는 `'other'`(그 밖의 생활비).
- `paidOn`: `'YYYY-MM-DD'` (한국 날짜).
- handler가 throw한 `Error.message`는 사용자에게 그대로 보여 줄 한국어 문장이다.
- 데이터를 바꾸는 handler가 끝나면 main.js가 다시 읽어 `ui.render(view)`를 부른다. ui.js는 스스로 목록을 고치지 않는다.

### ui 메서드 (ui.js가 제공)

| 메서드 | 뜻 |
|---|---|
| `ui.showLoading()` | 처음 불러오는 중 |
| `ui.showConfigMissing()` | config.js가 비어 있음 |
| `ui.showLogin({ error } = {})` | 로그인 화면. `error`는 한국어 문장 또는 없음 |
| `ui.showNotMember({ email })` | 로그인은 됐지만 두 사람 명단(members)에 없음 |
| `ui.render(view)` | 메인 화면 그리기 (아래 view 모양) |
| `ui.toast(message, kind)` | 짧은 안내. `kind`: `'info'` 또는 `'error'` |

### view 모양

```js
{
  me: { id, name },                    // id = auth user id (uuid)
  members: [{ id, name }],             // 가입 순서. 색은 ui.js가 순서로 정함 (0번 남색, 1번 주황)
  period: {
    label,                             // '12월' 또는 '12월 25일 ~ 1월 24일'
    start, end,                        // 'YYYY-MM-DD', end는 그 기간의 마지막 날(포함)
    today,                             // 'YYYY-MM-DD'
    isCurrent,                         // 오늘이 이 기간 안인가
    daysLeft,                          // isCurrent면 오늘 포함 남은 날 수, 아니면 0
  },
  summary: {
    total:   { budget, spent, left },  // 전체 70만
    grocery: { budget, spent, left },  // 장보기 40만 (전체 안에 포함)
    other:   { budget, spent, left },  // 그 밖 = total.budget - grocery.budget
    byMember: [{ memberId, spent }],   // members 순서와 같고 0원도 포함
    perDayLeft,                        // isCurrent면 floor(max(0,total.left)/daysLeft), 아니면 null
  },
  transactions: [{                     // 이 기간 것만, 최신 날짜 → 최신 입력 순
    id, paidOn, amount, merchant, category, payerId,
    source,                            // 'auto'(갤럭시 앱이 보냄) | 'manual'(직접 입력)
    createdAt,                         // ISO 문자열
  }],
  settings: { totalBudget, groceryBudget, monthStartDay },
  devices: [{
    id, label, memberId, createdAt, lastUsedAt, revoked,
    kind,                              // 'card'(갤럭시 내 자산 앱) | 'collector'(수집 폰 수집기)
    status,                            // collector만. 수집 폰이 보낸 JSON 그대로 (아래), 없으면 null
    statusAt,                          // ISO 문자열 또는 null
  }],
  receipts: {                          // 이 기간 결제 중 품목이 붙은 것만. 결제 id → 품목. 지운 품목은 빠짐
    [transactionId]: {
      source,                          // 'lottemart' | 'emart' | 'coupang' | 'naverpay' | '11st' | 'gmarket' | 'auction' | 'baemin' | 'coupangeats'
      storeLabel,                      // 영수증·주문에 적힌 판매처 (예: '롯데마트 테스트점')
      purchasedAt,                     // ISO 문자열, 영수증·주문에 적힌 결제 시각
      itemsTotal, discountTotal, deliveryFee, adjustTotal, paidAmount, // 원 단위 정수, discountTotal은 양수
      photoCount,                      // 저장된 상품 사진 수. 사진 열이 없는 장부는 0
      lines: [{ lineNo, kind, name, unitPrice, quantity, amount, appliesTo, photo }], // lineNo 순
      // photo는 'data:image/jpeg;base64,...' 또는 null
      // kind: 'item' | 'discount'(amount 음수) | 'delivery' | 'adjust'. appliesTo: 할인이 붙은 품목의 lineNo 또는 null
    },
  },
}
```

품목을 먼저 그린다. `photoCount > 0`인 결제는 `listPurchasePhotos(transactionIds)`로 20건씩 읽어
`view.receipts[transactionId].lines[i].photo`에 줄 번호로 붙인다. 개수가 같으면 메모리의 사진을 다시 쓰고 로그아웃하면 비운다.

수집 폰 `status` 모양 (수집 폰이 보낸 키 그대로, snake_case):

```js
{
  app_version, pending, unreadable,   // 품목 기다리는 결제 수, 못 읽고 포기한 결제 수
  screen_locked,                      // true면 화면 잠금(PIN·패턴 등) 때문에 쇼핑 앱을 열지 못함. 웹앱이 경고를 띄운다. 없거나 false면 정상
  stores: {
    lottemart: { enabled, state, last_ok_at, note },
    // state: 'ok' | 'login_required' | 'blocked' | 'layout_changed' | 'not_ready' | 'disabled'
  },
}
```

`left`는 음수가 될 수 있다 (예산 초과).

## 3. `docs/js/budget.js` (Codex) — 순수 함수

```js
periodFor(todayISO, monthStartDay, offset = 0)
  // -> { label, start, end, today, isCurrent, daysLeft }
summarize(transactions, settings, members, period)
  // -> view.summary 모양
```

- `monthStartDay` 1~28. 1이면 달력의 한 달. 25면 25일 ~ 다음 달 24일.
- 합계는 `amount` 그대로 더한다 (음수 취소 포함).

## 4. Supabase (Codex) — `supabase/schema.sql`

- `members(user_id uuid pk → auth.users, display_name, created_at)`: 두 사람 명단. API로는 읽기만.
- `settings(id=1, total_budget 700000, grocery_budget 400000, month_start_day 1)`: 한 줄.
- `transactions(id uuid, paid_on date, amount int, merchant, category, payer_id → members, source, device_id, external_id, created_by, created_at, updated_at)`, `unique(device_id, external_id)`.
- `devices(id, member_id, label, token_hash, created_at, last_used_at, revoked_at)`: 갤럭시 앱 연결. 토큰 원문은 저장하지 않고 sha256만.
- 모든 표에 RLS를 켠다. 명단에 있는 로그인 사용자만 장부를 읽고 허용된 칸을 바꿀 수 있다.
- `purchase_receipts.photo_count`는 읽기 전용 정수(0~200, 기본 0)다. `purchase_photos(transaction_id, line_no, image, created_at)`는 같은 번호의 `purchase_items` 줄이 지워지면 함께 지워진다.
- 사진은 상품 부분만 잘라낸 작은 JPEG만 저장한다. 화면 전체 사진은 저장하거나 보내지 않는다. 실시간 구독은 `transactions`, `transfers`, `purchase_receipts`로 한정하고 사진 수 변경은 영수증으로 알린다.

### 함수(RPC)

| 이름 | 부르는 쪽 | 하는 일 |
|---|---|---|
| `create_device(p_label text) returns text` | 웹앱(로그인 사용자) | 무작위 토큰을 만들어 해시만 저장하고 토큰 원문을 한 번 돌려줌 |
| `ingest_card_payment(p_token, p_amount, p_merchant, p_paid_at, p_category, p_external_id, p_cancel)` | 갤럭시 내 자산 앱 (로그인 없음, anon) | 토큰 확인 → 거래 한 건 추가. 같은 `(device, external_id)`면 무시 |
| `collector_pending_payments(p_token)` | 수집 폰 | 최근 35일 안에 자동 입력된 양수 결제 중 영수증이 없는 것만 최신순으로 최대 200건 |
| `collector_submit_purchase(p_token, p_transaction_id, p_receipt)` | 수집 폰 | 같은 35일 범위에서 영수증과 품목 저장. 이마트는 `source = 'emart'` |
| `collector_put_photos(p_token, p_transaction_id, p_photos)` | 영수증을 보낸 수집 폰 | `[{line_no, image}]` 1~50장. 상품 줄별로 JPEG base64를 덮어쓰고 사진 수 갱신. 잘못된 장은 건너뛰고 `{status:'ok', saved, skipped}` 반환 |
| `add_member(p_email, p_name)` | 사용자가 Supabase SQL 편집기에서 직접 | 두 사람을 명단에 넣기. API로는 못 부름 |

### 연결 코드 (웹앱이 만들고 내 자산 앱이 읽음)

```
SB1.<base64url(JSON.stringify({ u: SUPABASE_URL, k: SUPABASE_KEY, t: token }))>
```

### `ingest_card_payment` 호출 (내 자산 앱)

```
POST {u}/rest/v1/rpc/ingest_card_payment
apikey: {k}
Content-Type: application/json

{"p_token": t, "p_amount": 12300, "p_merchant": "롯데마트 테스트점",
 "p_paid_at": "2026-12-14T18:20:00+09:00", "p_category": "grocery",
 "p_external_id": "am-123", "p_cancel": false}
```

- `p_amount`는 항상 양수. `p_cancel=true`면 음수로 저장.
- 응답 200: `{"status":"added"|"duplicate","id":"..."}`.
- 토큰이 틀리거나 끊긴 기기면 오류(HTTP 4xx), 메시지 `invalid device code`.

## 5. 규칙으로 공동/개인 나누기 (2026-12-15 추가)

설계: AI-Shared `projects/shared-budget/guides/2026-12-15-shared-rules-plan.html`.
공동생활비 전용 카드는 없다. 내 자산 앱(갤럭시)이 결제마다 규칙으로 공동/개인을 나누고 **공동만** `ingest_card_payment`로 보낸다.
개인 결제의 금액·가게는 장부로 보내지 않는다.

### 새 표

- `transfers(id uuid pk, sent_on date, amount int > 0, from_member → members, to_member → members, memo text ≤ 100, created_by, created_at)`
  - 짝꿍이 나에게 보낸 돈 같은 두 사람 사이 송금. `from_member <> to_member`.
  - RLS: 명단 사용자만 읽기·추가·지우기(수정 없음). `supabase_realtime`에 넣는다.
- `work_days(work_date date pk, kind text, start_at timestamptz null, end_at timestamptz null, leaves jsonb not null default '[]', read_at timestamptz, device_id → devices)`
  - `kind`: `'office'`(출근) | `'remote'`(재택근무) | `'in_progress'`(오늘 근무 중, 퇴근 시각 미정) | `'none'`(근무 내역 없음)
  - `leaves`: 내 휴가 목록. `[{ "all_day": true }]` 또는 `[{ "start": ISO, "end": ISO }]`, 최대 5개
  - `start_at`/`end_at`: `office`·`remote`는 둘 다 있음(end > start). `in_progress`는 `start_at`만. `none`은 둘 다 null.
  - RLS를 켜고 `authenticated`·`anon`에 아무 권한도 주지 않는다. 아래 기기 함수로만 읽고 쓴다. **웹앱에서는 보이지 않는다.**
- `devices.status` (kind='card'): 내 자산 앱이 보낸 `{ "app_version": "...", "pending_review": 3 }`. 확인 안 한 결제 **건수만**.

### 새 함수(RPC) — 모두 `security definer`, 토큰은 sha256으로 확인

| 이름 | 부르는 쪽 | 하는 일 | 응답 |
|---|---|---|---|
| `withdraw_card_payment(p_token text, p_external_id text)` | 내 자산 앱 (kind='card') | 그 기기가 보낸 `source='auto'` 결제 중 `external_id`가 같은 것을 지운다(품목도 함께 지워짐) | `{"status":"removed"\|"missing"}` |
| `card_report_status(p_token text, p_status jsonb)` | 내 자산 앱 (kind='card') | `devices.status`, `status_at` 갱신. 키는 `app_version`(문자열 ≤ 40), `pending_review`(0~999 정수)만 허용 | `{"status":"ok"}` |
| `card_work_days(p_token text, p_from date)` | 내 자산 앱 (kind='card') | `p_from`(오늘-45일보다 이르면 오늘-45일로) ~ 오늘의 `work_days` | `[{work_date, kind, start_at, end_at, leaves, read_at}]` |
| `collector_put_work_days(p_token text, p_days jsonb)` | 수집 폰 (kind='collector') | 날짜별로 덮어쓰기. 한 번에 40일까지, 날짜는 오늘-45일 ~ 오늘(서울). 위 `kind`·시각 규칙에 안 맞으면 그 줄만 건너뜀 | `{"status":"ok","saved":n,"skipped":m}` |

### 웹앱 추가 (main.js·budget.js·api.js는 Codex, ui.js는 Claude)

- handlers 추가
  - `addTransfer({ amount, fromMemberId, toMemberId, sentOn, memo })` — `sentOn` `'YYYY-MM-DD'`, `memo` 없으면 `''`
  - `deleteTransfer(id)`
- view 추가
  - `transfers: [{ id, sentOn, amount, fromMemberId, toMemberId, memo, createdAt }]` — 이 기간 것만, 최신 순
  - `summary.byMember: [{ memberId, spent, paid, sent, received }]`
    - `paid` = 그 사람이 낸 결제 합(지금의 spent와 같은 계산), `sent` = 그 사람이 보낸 돈, `received` = 받은 돈
    - `spent` = `paid + sent - received` (실제로 부담한 돈). 분담 막대는 이 값을 쓴다
  - `pendingReview`: 끊기지 않은 card 기기들의 `status.pending_review` 합. 아는 값이 없으면 `null`

## 6. 내 자산 앱 안쪽 약속 (2026-12-15 추가, 안드로이드 앱만)

> 2026-12-23: 이 기능은 새 앱 '공동생활비'(`android/`)로 옮긴다. 새 앱의 약속은 [ANDROID.md](ANDROID.md)가 우선이고, 규칙 순서와 근무 시간은 이 장을 그대로 따른다. 이 문서에서 "내 자산 앱"이 장부에 하는 일은 모두 새 앱이 이어받는다.

코드 위치: `/Users/taxioo/Documents/project/asset-manager` (git 아님). 담당: `android/**/*.kt`·시험은 Codex, `static/app.js`·`static/style.css`의 공동생활비 화면은 Claude.
맥 서버(`server.py`·`store.py`)는 바꾸지 않는다. 화면은 `APP`일 때만 아래 기능을 보인다.

### 카드 설정

`/api/cards`의 카드 JSON에서 `shared_budget`(참/거짓)을 `shared_mode`로 바꾼다.

| 값 | 뜻 | 예 |
|---|---|---|
| `null` | 공동생활비와 무관. 규칙 1 "그 밖의 카드 → 무시" | 그 밖의 카드 |
| `'rules'` | 결제마다 규칙으로 공동/개인을 나눔 | 신한 Hi-Point Plan+, KB 쿠팡 와우카드 |
| `'personal'` | 개인. 단 배달앱 결제는 저녁 확인 | 신한 Edition2 넥슨팩 |

예전 백업의 `shared_budget: true`는 `'rules'`로 읽는다.

### 결제마다 붙는 값

`share`: `'shared'`(공동, 장부로 보냄) | `'personal'`(개인, 폰에만) | `'review'`(저녁 확인 기다림) | `'held'`(근무 시간 확인을 기다림, 저녁 9시에 정해짐)
`rule`: 정한 규칙 코드 — `edition2`, `edition2_delivery`, `grocery`, `wow_membership`, `solo`, `delivery`, `memory`, `online`, `work`, `cvs_small`, `unknown`, `cancel_follow`, `user`
`by`: `'rule'` | `'user'`

규칙 순서(위에서 처음 맞는 줄):

1. 카드 `shared_mode`가 없음 → 대상 아님(장부와 무관, `share` 없음)
2. `'personal'` 카드 → `personal`(`edition2`). 단 배달앱이면 `review`(`edition2_delivery`)
3. 마트·쿠팡 장보기 → `shared`(`grocery`). 기본 목록: 롯데마트, 이마트, 노브랜드, 롯데프레시, GS THE FRESH, 쿠팡(쿠팡이츠·와우 멤버십 제외)
4. 쿠팡 와우 멤버십 → `shared`(`wow_membership`)
5. 늘 혼자 쓰는 곳 → `personal`(`solo`). 기본 목록: 병원, 의원, 약국, 치과, SKT, KT, LG U+, 넥슨, 테니스 + 사용자가 더한 것
6. 배달앱(배달의민족·우아한형제들·배민·쿠팡이츠·요기요) → `shared`(`delivery`)
7. 기억한 가게 → 기억대로(`memory`)
8. 온라인 쇼핑(네이버페이, 지마켓, 옥션, 11번가, 카카오, 토스, KCP, 이니시스, 나이스, 다날 등 결제대행) → `review`(`online`)
9. 근무 중 매장 결제 → `personal`(`work`). 결제 때는 `held`로 두고 저녁 9시에 정한다
10. 편의점(GS25, CU, 세븐일레븐, 이마트24) 1만원 미만 → `personal`(`cvs_small`)
11. 나머지 → `review`(`unknown`)

- 가게 이름 비교는 공백을 지우고 소문자로 바꾼 뒤 "포함"으로 본다.
- 취소 결제는 원래 결제(같은 카드·같은 금액·같은 가게, 90일 안)를 따른다(`cancel_follow`). 원래 결제가 아직 `review`·`held`면 같이 기다리고, 못 찾으면 `review`.
- 사용자가 고치면 `by='user'`, `rule='user'`. 규칙이 다시 덮어쓰지 않는다.
- `shared`가 된 결제만 `ingest_card_payment`로 보낸다. 보낸 뒤 `personal`·`review`로 바뀌면 `withdraw_card_payment`로 뺀다. 개인 결제의 금액·가게는 보내지 않는다.

### 근무 시간 (규칙 9)

`card_work_days(p_token, 오늘-7일)`로 가져온 날짜별 기록으로 그날의 "근무 칸"을 만든다 (서울 시각).

| 그날 기록 | 근무 칸 |
|---|---|
| `leaves`에 `all_day` | 없음 |
| `office` | `start_at` ~ max(`end_at`, 19:00) |
| `in_progress` | `start_at` ~ 19:00 |
| `remote` (재택근무) | 없음 → 매장 결제는 규칙 10·11로 |
| `none` 또는 기록 없음 | 평일이고 공휴일이 아니면 08:00 ~ 19:00, 아니면 없음 |

- 시간 단위 휴가(`leaves`의 start~end)는 근무 칸에서 뺀다.
- 공휴일: `READ_CALENDAR` 권한이 있으면 이름에 `공휴일`·`휴일`·`holiday`가 든 캘린더의 종일 일정 날짜. 권한이 없으면 토·일만 쉬는 날로 본다.
- 배달앱·온라인 쇼핑은 근무 시간과 관계없다(규칙 6·8이 먼저).

### 저녁 9시

- 매일 21:00(`setAndAllowWhileIdle`, 부팅 뒤 다시 예약): 근무 기록을 가져와 `held`를 규칙 9 → 10 → 11로 정하고, `review`가 1건 이상이면 알림 하나 "확인할 결제 N건". 누르면 앱이 `#review` 화면으로 열린다.
- 상태가 바뀔 때마다 `card_report_status`로 `pending_review` = `review` + `held` 건수를 보낸다.

### 화면이 부르는 주소 (Api.kt, Codex)

| 주소 | 하는 일 | 응답 |
|---|---|---|
| `GET /api/shared-budget` | (있던 것) 연결 상태 + `review_count`, `held_count`, `work_synced_at`, `calendar_permission` 추가 | JSON |
| `GET /api/shared-budget/payments?days=7` | `shared_mode` 카드 결제 중 최근 N일(1~45) | `{ items: [{ tx_id, paid_at, amount, merchant, card_name, cancel, share, rule, by, sent }] }` 최신 순 |
| `PUT /api/shared-budget/payments/{id}` | 본문 `{ share: 'shared'\|'personal', remember: true\|false }`. `remember`면 그 가게를 기억 | 바뀐 한 건 |
| `GET /api/shared-budget/rules` | 규칙 목록과 오늘 근무 칸 | `{ grocery: [..], solo: [..], online: [..], delivery: [..], memory: [{ key, merchant, share, updated_at }], work_today: { date, source: 'flex'\|'fallback'\|'off', windows: [{ start, end }] } }` (`start`·`end`는 'HH:MM') |
| `PUT /api/shared-budget/rules` | 본문 `{ solo?: [..], grocery?: [..] }` 문자열 목록(각 100개·30자까지) | 위와 같음 |
| `POST /api/shared-budget/memory/forget` | 본문 `{ key }` 기억 지우기 | 위와 같음 |
| `POST /api/shared-budget/evening` | 저녁 정리를 지금 한 번 | `GET /api/shared-budget`과 같음 |

자바스크립트 브리지 `AssetApp.requestCalendarPermission()`: 공휴일 달력 읽기 권한을 묻는다.
