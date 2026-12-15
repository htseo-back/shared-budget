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
| `createDeviceCode` | `{ label }` | `string` 연결 코드 (한 번만 보여 줌) |
| `revokeDevice` | `(id)` | 없음 |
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
  devices: [{ id, label, memberId, createdAt, lastUsedAt, revoked }],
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
- 모든 표에 RLS. 명단에 있는 로그인 사용자만 읽고 쓴다. 명단 밖 사용자·로그인 안 한 사용자는 아무것도 못 본다.
- 실시간 갱신: `transactions`를 `supabase_realtime` publication에 넣는다.

### 함수(RPC)

| 이름 | 부르는 쪽 | 하는 일 |
|---|---|---|
| `create_device(p_label text) returns text` | 웹앱(로그인 사용자) | 무작위 토큰을 만들어 해시만 저장하고 토큰 원문을 한 번 돌려줌 |
| `ingest_card_payment(p_token, p_amount, p_merchant, p_paid_at, p_category, p_external_id, p_cancel)` | 갤럭시 내 자산 앱 (로그인 없음, anon) | 토큰 확인 → 거래 한 건 추가. 같은 `(device, external_id)`면 무시 |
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

{"p_token": t, "p_amount": 12300, "p_merchant": "롯데마트 서초점",
 "p_paid_at": "2026-12-14T18:20:00+09:00", "p_category": "grocery",
 "p_external_id": "am-123", "p_cancel": false}
```

- `p_amount`는 항상 양수. `p_cancel=true`면 음수로 저장.
- 응답 200: `{"status":"added"|"duplicate","id":"..."}`.
- 토큰이 틀리거나 끊긴 기기면 오류(HTTP 4xx), 메시지 `invalid device code`.
