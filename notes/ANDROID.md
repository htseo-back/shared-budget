# 공동생활비 앱 (갤럭시) 약속

`android/` — 패키지 `com.taxioo.sharedbudget`, 이름 "공동생활비", 버전 1.2.
내 자산 앱(다른 저장소) 1.2에 얹었던 공동생활비 기능을 옮겨 왔다. 장부 보기·카드 결제 나누기·저녁 확인이 이 앱 하나에 있다.
이 저장소는 공개다. 실제 이름·카드 끝자리·결제 내용·연결 코드를 코드·시험·문서에 넣지 않는다.

## 만들고 설치하기

```bash
cd android && JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home ./gradlew testDebugUnitTest assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

안드로이드 15부터는 카드 알림을 인증번호로 보고 내용을 가려서 넘길 때가 있다. 앱은 그 건수만 세어 설정에 보여 준다(`hidden_count`).
가상 폰에서 알림 읽기를 시험하려면 가상 폰에서만 `adb shell appops set com.taxioo.sharedbudget RECEIVE_SENSITIVE_NOTIFICATIONS allow` 뒤 알림 읽기를 껐다 켠다.

## 1. 화면 뼈대 (`res/layout/main.xml`)

아래쪽 탭 3개. 웹 화면 두 개를 겹쳐 두고 보이기만 바꾼다(탭을 옮겨도 다시 불러오지 않음).

| id | 종류 | 쓰임 |
|---|---|---|
| `root` | LinearLayout(세로) | 상태바만큼 위 여백 |
| `pages` | FrameLayout | 아래 세 개를 겹침 |
| `ledger` | WebView | 장부. `https://htseo-back.github.io/shared-budget/` |
| `ledger_error` | LinearLayout | 장부를 못 불러왔을 때(첫 문서 요청 실패). 처음에는 gone |
| `ledger_retry` | Button | 다시 불러오기 |
| `panel` | WebView | 앱 안 화면. `assets/index.html` |
| `nav` | LinearLayout(가로) | 내비게이션 바만큼 아래 여백. 키보드가 뜨면 gone |
| `tab_ledger`, `tab_payments`, `tab_settings` | LinearLayout | `isSelected`로 색이 바뀜 |
| `badge_payments` | TextView | 정할 결제(`review_count`) 수. 0이면 gone, 99 넘으면 `99+` |

- 처음 열 탭: `setup_done`이면 장부, 아니면 설정. 저녁 알림을 누르면 결제.
- `tab_payments` → `panel`에서 `location.hash='#payments'`, `tab_settings` → `#settings`. 이미 그 화면이면 맨 위로(`window.onTab?.('payments')`).
- 뒤로: 열린 창이 있으면 먼저 닫는다(장부는 `dialog[open]`, `panel`은 `window.onBack()`이 `true`를 돌려주면 화면 안에서 처리한 것). 다음은 다른 탭 → 장부 탭, 장부 탭에서는 `canGoBack()`이면 뒤로, 아니면 홈 화면으로.
- 접고 펴거나 돌려도 화면을 다시 만들지 않는다(`configChanges`). `panel`에서 탭을 옮기면 열린 창은 닫힌다.
- 쓰는 리소스 이름: `@style/AppTheme`, `@mipmap/ic_launcher`, `@drawable/ic_stat`, `@string/app_name`, `@layout/main`.

### `ledger` 규칙

- 자바스크립트 다리(`addJavascriptInterface`)를 **달지 않는다**. `javaScriptEnabled`, `domStorageEnabled`만 켠다. 파일 접근·혼합 콘텐츠 끔.
- 큰 화면 이동은 `https`이고 호스트가 `htseo-back.github.io`, 경로가 `/shared-budget/`로 시작할 때만. 나머지는 막는다.
- `userAgentString` 끝에 ` SharedBudgetApp/<버전>`을 붙인다.

### `panel` 규칙

- 내 자산 앱과 같은 방식: `https://appassets.androidplatform.net/`을 assets로 답하고, 그 밖의 주소는 모두 404. 네트워크로 나가지 않는다.
- 다리 이름 `PhoneApp`:
  - `request(method, path, bodyJson) → '{"status":200,"body":…}'`
  - `action(name)`: `notification_access`, `post_notifications`, `calendar`, `sms`, `app_details`, `connect`, `import_file`, `open_ledger`
- 앱이 부르는 화면 함수(있으면): `window.onAppData()` 밖에서 데이터가 바뀜, `window.onAppResume()` 앱으로 돌아옴·권한 답함, `window.onTab(name)`, `window.onAction(name, ok, message)` 오래 걸리는 action의 결과(`connect`, `import_file`).

## 2. 이 폰 연결 (`connect`)

연결 코드는 기존 형식 `SB1.…` 그대로(CONTRACT.md 4장). 코드 원문은 화면·로그·상태·오류에 내보내지 않는다.

1. 앱이 `ledger`의 지금 주소가 위 규칙에 맞는지 다시 확인한다. 아직 안 불러왔으면 불러온 뒤 최대 15초 기다린다.
2. `evaluateJavascript`로 `window.sharedBudgetPhone.connect()`를 시작시키고 결과를 페이지 변수에 둔 뒤, 0.3초마다 최대 20초 읽는다. 읽으면 바로 지운다.
3. 성공하면 저장소에 연결하고 `onAction('connect', true, '')`.
4. 실패: `login`(로그인 전)이면 장부 탭으로 옮기고 `onAction('connect', false, 'login')`. 함수가 없으면 `'unsupported'`. 그 밖은 `'failed'`.

웹앱(`docs/js/main.js`): `navigator.userAgent`에 `SharedBudgetApp/`가 있을 때만 `globalThis.sharedBudgetPhone = { connect }`를 둔다.
`connect()`는 명단에 있는 사용자가 로그인해 있으면 `kind='card'`, 이름 `공동생활비 앱 (갤럭시)`로 기존 `createDeviceCode`와 같은 코드를 만들어 돌려주고, 아니면 `Error('login')`로 거절한다. 연달아 불러도 코드는 하나만 만든다(진행 중이면 같은 약속을 돌려줌). 장부를 읽는 중이면 끝날 때까지 기다린다.

## 3. 저장소 (`core/Store.kt`)

파일 하나(`files/budget.json`, 임시 파일에 쓰고 바꿔치기). `allowBackup=false`.

- 카드: `{ id, name, keywords, last4, mode }`. `mode`는 `rules` | `personal`. 카드는 끝자리로 먼저 찾고, 같은 카드사 카드가 여러 장이면 끝자리가 꼭 있어야 한다.
- 결제: `{ id, paid_at, amount, merchant, cancel, card_id, source('noti'|'sms'|'import'), import_ref, share, rule, by, dedupe_key }`. **알림 원문은 저장하지 않는다.**
- 등록 안 한 카드: 결제는 저장하지 않고 `{ issuer, last4, count, last_seen }`만 최대 10개. 카드를 등록하면 그 줄은 지운다.
- 장부 전송(대기열·철회·불확실·4xx 중단·상태 보고·근무 기록·저녁 9시·취소 따라가기·가게 기억·시작 날짜)은 내 자산 앱 1.2의 동작을 그대로 옮긴 것이다. 철회를 재전송보다 먼저 하는 순서와 예외 처리를 바꾸지 않는다.
- 장부로 보내는 번호는 `sb-<설치 때 만든 무작위 8자리 16진수>-<결제 id>`. 앱을 다시 깔아도 예전 번호와 겹치지 않는다.
- 규칙 코드는 `edition2` → `personal_card`, `edition2_delivery` → `personal_card_delivery`로 바꾼다. 나머지(`grocery`, `wow_membership`, `solo`, `delivery`, `memory`, `online`, `work`, `cvs_small`, `unknown`, `cancel_follow`, `user`)는 그대로.
- 시작 날짜: 처음 실행할 때 그 달 1일. 그보다 앞선 결제는 나누지도 보내지도 않는다.
- 카드 방식을 바꾸거나 카드를 지우면 이미 보낸 결제도 그에 맞게 철회하거나 다시 보낸다(지금 동작과 같음).
- 같은 알림이 다시 온 것은 하나로 본다: 카드와 글이 같고 10분 안이거나, 카드·금액·취소 여부·가게·분까지의 시각이 모두 같을 때(출처와 상관없이).
- 이미 정해졌던 결제를 규칙·카드 방식 변경으로 다시 나눌 때, 그날 저녁 9시가 지났으면 `held`로 되돌리지 않고 바로 정한다.
- 전체 되돌리기는 시작일 전의 선택까지 지우고 모든 가게를 잊는다. 시작일부터 직접 고르거나 가게 기억으로 정한 결제만 다시 나눈다.
- 한 건을 되돌릴 때 그 가게를 잊으면 같은 가게의 자동 분류도 다시 정한다. 취소는 원래 결제를 따르고, 저녁 9시가 지난 결제는 바로 정한다.
- 같은 결제가 앱 알림과 문자로 둘 다 오면 하나만 센다: 카드·금액·취소 여부가 같고 5분 안이며 `source`가 다르고, 가게 이름이 같거나 한쪽이 비었거나 한쪽이 다른 쪽을 포함할 때.

읽는 카드 앱은 `Store.SOURCES`의 9개로 고정하고 켜고 끌 수 있다. 다른 앱 알림은 보지 않고 버린다. `QUERY_ALL_PACKAGES` 대신 `<queries>`에 그 9개만 적는다.
문자는 `RECEIVE_SMS`가 허용됐을 때만 받고, 카드 승인·취소로 읽힌 것만 쓴다. 나머지 문자는 저장하지 않는다.
결제 한 건마다 알림을 띄우지 않는다. 알림은 저녁 9시 "확인할 결제 N건" 하나뿐이다.

## 4. 지난 결제 가져오기

내 자산 앱의 백업 파일(`"app": "my-asset"`)에서 고른 카드의 결제만 한 번 읽는다.

- `import_file` → 파일 고르기(`ACTION_OPEN_DOCUMENT`) → 10MB까지 읽고 확인 → 메모리에만 두고 `onAction('import_file', true, '')`. 형식이 다르면 `false`와 한국어 이유.
- 쓰는 줄: `kind='card'`, 쓴 돈 또는 취소, `duplicate_of` 없음, `category != 'ignore'`, 시작 날짜 이후. 카드는 백업의 `card_id`가 있으면 그것, 없으면 원문으로 `cardOf` 규칙.
- 고르지 않은 카드·통장·잔액·원문은 저장하지 않는다. 확인하거나 취소하면 메모리에서 지운다.
- 이미 있는 결제(같은 `import_ref`이거나, 카드·금액·취소·가게가 같고 3분 안)는 건너뛴다. 두 번 가져와도 늘지 않는다.
- 파일 안에 있는 비슷한 결제끼리는 서로 지우지 않는다. 이미 있는 결제 하나는 파일의 결제 하나하고만 짝짓는다.
- 카드 한 장이나 결제 한 줄을 읽을 수 없으면 그것만 건너뛴다. 끝자리는 네 자리 숫자만 쓴다. 파일 전체를 거절하는 것은 내 자산 앱의 백업이 아닐 때뿐이다.
- 확인하면: 등록 안 된 카드는 백업의 이름·키워드·끝자리로 만들고(같은 끝자리 카드가 있으면 그 카드에 붙임), 연결돼 있으면 근무 기록을 시작 날짜(최대 45일 전)부터 받아 온 뒤 나눈다. 저녁 9시가 지난 날의 결제는 바로 정하고, 아직이면 `held`.

## 5. 화면이 부르는 주소 (`core/Api.kt`)

오류는 `{ "error": "한국어 문장" }`과 400/404. 바꾸는 요청은 끝나면 장부 전송을 예약한다.

| 주소 | 하는 일 → 응답 |
|---|---|
| `GET /api/status` | 아래 상태 |
| `GET /api/cards` | `{ items: [{ id, name, keywords, last4, mode, count, last_paid_at }], unknown: [{ issuer, last4, count, last_seen }] }` |
| `POST /api/cards`, `PUT /api/cards/{id}` | 본문 `{ name, keywords, last4, mode }` → 위와 같음 |
| `DELETE /api/cards/{id}` | 카드와 그 카드 결제를 지우고, 장부에 보낸 것은 철회 → 위와 같음 |
| `POST /api/cards/unknown/forget` | 본문 `{ issuer, last4 }` → 위와 같음 |
| `GET /api/payments?days=45` | `{ items: [{ id, paid_at, amount, merchant, card_name, cancel, share, rule, by, sent }] }` 최신 순. `days` 1~45 |
| `PUT /api/payments/{id}` | 본문 `{ share: 'shared'\|'personal', remember }` → 바뀐 한 건 |
| `POST /api/payments/reset` | 본문 없이 전체 되돌리기 → `{ payments: 직접 고른 결제 수(시작일 전 포함), shops: 잊은 가게 수 }` |
| `POST /api/payments/undo` | 본문 `{ id: 양의 정수, forget: true 또는 false }` → 되돌린 한 건. `forget`을 빼면 가게 기억을 유지한다. 시작일 전이거나 직접 고르지 않은 결제는 404 |
| `GET /api/rules`, `PUT /api/rules`, `POST /api/memory/forget` | CONTRACT.md 6장의 `/api/shared-budget/rules`·`memory/forget`과 같고, 고칠 수 없는 기본 목록 `grocery_base`, `solo_base`를 더한다 |
| `POST /api/evening` | 저녁 정리를 지금 한 번 → 상태 |
| `PUT /api/start` | 본문 `{ start_date }` → 상태 |
| `PUT /api/connection` | 본문 `{ code }` (직접 붙여 넣기) → 상태 |
| `DELETE /api/connection` | 연결 끊기 → 상태 |
| `POST /api/retry` | 지금 다시 보내기. 4xx로 멈춘 상태(`retry_blocked`)도 풀고 한 번 더 시도 → 상태 |
| `GET /api/sources` | `{ items: [{ package, label, installed, enabled }] }` |
| `PUT /api/sources` | 본문 `{ package, enabled }` → 위와 같음 |
| `GET /api/import` | 가져올 파일이 없으면 `{ ready: false }`. 있으면 `{ ready: true, start_date, cards: [{ key, name, last4, count, registered_mode, by_mode: { rules: { shared, personal, review, held }, personal: {…} } }] }`. 결제가 있는 카드만 |
| `POST /api/import` | 본문 `{ cards: [{ key, mode }] }` (고른 카드만) → `{ added, skipped }` |
| `DELETE /api/import` | 취소 → `{ ready: false }` |

상태:

```
{ version, setup_done, connected, host, start_date, pending, sent_count, last_sent_at, last_error, retry_blocked,
  review_count, held_count, card_count, chosen_count, memory_count, work_synced_at, last_captured_at, hidden_count,
  notification_access, post_notifications, calendar_permission, sms_permission }
```

- `setup_done` = 알림 읽기 허용 + 연결됨 + 카드 1장 이상.
- `chosen_count`는 시작일부터 직접 고른 결제 수, `memory_count`는 기억한 가게 수다.
- `last_captured_at` = 등록한 카드의 결제를 마지막으로 읽은 때. `hidden_count` = 안드로이드가 내용을 가려 못 읽은 카드 알림 수(최근 7일).

## 6. 껍데기와 저장소가 만나는 곳 (이름·인자 고정)

```kotlin
package com.taxioo.sharedbudget.core

class InputError(message: String) : IllegalArgumentException(message)
data class IngestResult(val status: String, val paymentId: Long? = null) // added | duplicate | ignored | unknown_card

class Store(file: File) {
    fun addListener(l: () -> Unit); fun removeListener(l: () -> Unit)
    fun ensureStartDate(today: LocalDate = 서울 오늘)
    fun ingest(text: String?, source: String, now: LocalDateTime = 서울 지금): IngestResult   // source: "noti" | "sms"
    fun isSourceEnabled(pkg: String): Boolean
    fun noteHidden(now: LocalDateTime = 서울 지금)
    fun reviewCount(): Int
    fun status(device: JSONObject): JSONObject            // device의 값을 그대로 합치고 setup_done을 계산
    internal fun resetChoices(): JSONObject
    internal fun undoChoice(id: Long, forget: Boolean): JSONObject
    fun setConnection(code: String?)                       // 틀리면 InputError, null이면 끊기
    fun loadImport(text: String)                           // 틀리면 InputError
    fun send(transport: LedgerTransport)
    fun reportRevision(): Long?
    fun report(transport: LedgerTransport, appVersion: String)
    fun setHolidays(dates: Set<LocalDate>)
    fun syncWorkDays(transport: LedgerTransport, force: Boolean = false, from: LocalDate? = null) // from이 없으면 7일 전, 최대 45일 전
    fun settleEvening(now: LocalDateTime = 서울 지금)
    companion object { val SOURCES: LinkedHashMap<String, String> } // 패키지 → 이름, 9개
}

class HttpLedgerTransport : LedgerTransport

class Api(
    store: Store,
    device: () -> JSONObject,                 // { version, notification_access, post_notifications, calendar_permission, sms_permission }
    installed: (String) -> Boolean = { false },
    requestSync: () -> Unit = {},
    refreshWork: (force: Boolean, from: LocalDate?) -> Unit = { _, _ -> },   // force=true는 최대 20초 기다림, false는 예약만 하고 바로 돌아옴
    runEvening: () -> Unit = { store.settleEvening() },
) {
    class Response(val status: Int, val body: Any)
    fun handle(method: String, url: String, body: String?): Response
}

object SharedRules { val SEOUL: ZoneId; fun nextEvening(now: ZonedDateTime): ZonedDateTime }
```
