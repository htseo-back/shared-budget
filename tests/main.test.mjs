import test from 'node:test';
import assert from 'node:assert/strict';
import { registerHooks } from 'node:module';

// Claude의 화면 파일을 만들거나 읽지 않고 실제 main.js만 시험합니다.
const mainURL = new URL('../docs/js/main.js', import.meta.url).href;
const hook = registerHooks({
  resolve(specifier, context, nextResolve) {
    if (context.parentURL === mainURL && specifier === './ui.js') {
      return { url: 'data:text/javascript,export function createUI() { throw new Error("Inject the test UI"); }', shortCircuit: true };
    }
    return nextResolve(specifier, context);
  },
});
const { createApp } = await import(mainURL);
hook.deregister();

const signedIn = { user: { id: 'one', email: 'one@example.com' } };
const input = { amount: 12300, merchant: '마트', category: 'grocery', payerId: 'one', paidOn: '2026-12-14' };
const transferInput = { amount: 250000, fromMemberId: 'two', toMemberId: 'one', sentOn: '2026-12-14', memo: '생활비' };
const turn = () => new Promise((resolve) => setImmediate(resolve));
function deferred() {
  let resolve;
  const promise = new Promise((r) => { resolve = r; });
  return { promise, resolve };
}

function harness(options = {}) {
  const state = {
    session: signedIn, member: true,
    members: [{ id: 'one', name: '하나' }, { id: 'two', name: '둘' }],
    settings: { totalBudget: 700000, groceryBudget: 400000, monthStartDay: 1 },
    transactions: [], transfers: [], devices: [], receipts: {}, ...options.state,
  };
  const events = [];
  const writes = [];
  const reads = [];
  const transferReads = [];
  const counts = { sessions: 0, members: 0, subscriptions: 0, stopped: 0, authStopped: 0 };
  let authChange;
  let realtime;
  const api = {
    async getSession() { counts.sessions += 1; return state.session; },
    onAuthChange(callback) { authChange = callback; return () => { counts.authStopped += 1; }; },
    async signIn(email, password) { writes.push(['signIn', email, password]); state.session = signedIn; },
    async signOut() { writes.push(['signOut']); state.session = null; },
    async isMember() { return state.member; },
    async getMembers() { counts.members += 1; return state.members; },
    async getSettings() { return state.settings; },
    async listDevices() { return state.devices; },
    async listTransactions(range) { reads.push(range); return state.transactions; },
    async listTransfers(range) {
      transferReads.push(range);
      return state.transfers.filter(({ sentOn }) => sentOn >= range.start && sentOn <= range.end);
    },
    async listPurchaseReceipts() { return state.receipts; },
    async dismissPurchaseReceipt(id) { writes.push(['dismiss', id]); delete state.receipts[id]; },
    async addTransaction(value) { writes.push(['add', value]); state.transactions.push({ ...value, id: 'new', source: 'manual', createdAt: '2026-12-14T00:00:00Z' }); },
    async updateTransaction(id, value) { writes.push(['update', id, value]); },
    async deleteTransaction(id) { writes.push(['delete', id]); },
    async addTransfer(value) { writes.push(['addTransfer', value]); state.transfers.push({ ...value, id: 'transfer-new', createdAt: '2026-12-14T00:00:00Z' }); },
    async deleteTransfer(id) { writes.push(['deleteTransfer', id]); state.transfers = state.transfers.filter((row) => row.id !== id); },
    async saveSettings(value) { writes.push(['settings', value]); state.settings = value; },
    async createDevice(label, kind) { writes.push(['device', label, kind]); return 'SB1.one-time-code'; },
    async revokeDevice(id) { writes.push(['revoke', id]); },
    subscribe(callback) { realtime = callback; counts.subscriptions += 1; return () => { counts.stopped += 1; }; },
  };
  const doc = new EventTarget();
  doc.visibilityState = 'visible';
  doc.getElementById = () => ({ id: 'app' });
  const phoneTarget = {};
  const app = createApp({
    document: doc,
    userAgent: options.userAgent ?? 'Test Browser',
    phoneTarget,
    uiFactory(root, handlers) {
      assert.equal(root.id, 'app');
      assert.deepEqual(Object.keys(handlers).sort(), [
        'signIn', 'signOut', 'addTransaction', 'updateTransaction', 'deleteTransaction', 'saveSettings',
        'createDeviceCode', 'revokeDevice', 'dismissReceipt', 'changeMonth', 'refresh',
        'addTransfer', 'deleteTransfer',
      ].sort());
      return Object.fromEntries(['showLoading', 'showConfigMissing', 'showLogin', 'showNotMember', 'render', 'toast']
        .map((name) => [name, (...args) => events.push([name, ...args])]));
    },
    apiFactory: options.apiFactory ?? (() => api),
    config: options.config ?? { url: 'https://example.supabase.co', key: 'public-key' },
    today: () => '2026-12-14',
  });
  return {
    app, state, events, writes, reads, transferReads, counts, api, doc, phoneTarget,
    view: () => events.findLast(([name]) => name === 'render')?.[1],
    auth: (...args) => authChange(...args),
    realtime: (...args) => realtime(...args),
  };
}

test('설정이 비었으면 클라이언트를 생성하지 않는다', async (t) => {
  const h = harness({ config: { url: '', key: '' }, apiFactory: () => assert.fail('클라이언트 생성 금지') });
  t.after(() => h.app.destroy());
  await h.app.start();
  assert.deepEqual(h.events, [['showConfigMissing']]);
});

test('세션 없으면 로그인, 명단 밖이면 접근 안내만 보여 준다', async (t) => {
  for (const state of [{ session: null }, { member: false }]) {
    const h = harness({ state });
    t.after(() => h.app.destroy());
    await h.app.start();
    assert.equal(h.events.at(-1)[0], state.member === false ? 'showNotMember' : 'showLogin');
    assert.equal(h.counts.members, 0);
    assert.equal(h.counts.subscriptions, 0);
  }
});

test('로그인, view 계약, 누적 기간 이동과 이번 기간 복귀', async (t) => {
  const h = harness({ state: { session: null } });
  t.after(() => h.app.destroy());
  await h.app.start();
  await h.app.handlers.signIn({ email: ' one@example.com ', password: ' pass ' });
  assert.deepEqual(h.writes[0], ['signIn', 'one@example.com', ' pass ']);
  assert.deepEqual(h.view().me, { id: 'one', name: '하나' });
  assert.equal(h.view().period.start, '2026-12-01');
  assert.equal(h.view().summary.total.left, 700000);
  assert.deepEqual(h.view().summary.byMember, [
    { memberId: 'one', spent: 0, paid: 0, sent: 0, received: 0 },
    { memberId: 'two', spent: 0, paid: 0, sent: 0, received: 0 },
  ]);
  assert.deepEqual(h.view().transfers, []);
  assert.equal(h.view().pendingReview, null);
  for (const [direction, expected] of [[-1, '2026-11-01'], [-1, '2026-10-01'], [1, '2026-11-01'], [0, '2026-12-01']]) {
    await h.app.handlers.changeMonth(direction);
    assert.equal(h.view().period.start, expected);
  }
  assert.equal(h.counts.subscriptions, 1);
  await h.app.handlers.signOut();
  assert.equal(h.events.at(-1)[0], 'showLogin');
  assert.equal(h.counts.stopped, 1);
});

test('거래/예산/기기 변경 뒤 데이터를 다시 읽고 취소 금액도 보존한다', async (t) => {
  const h = harness();
  t.after(() => h.app.destroy());
  await h.app.start();
  await h.app.handlers.addTransaction({ ...input, amount: -12300, merchant: ' 마트 ' });
  assert.equal(h.view().summary.total.spent, -12300);
  assert.deepEqual(h.writes[0], ['add', { ...input, amount: -12300 }]);
  await h.app.handlers.updateTransaction('new', input);
  await h.app.handlers.deleteTransaction('new');
  await h.app.handlers.saveSettings({ totalBudget: 500000, groceryBudget: 300000, monthStartDay: 25 });
  assert.equal(h.view().period.start, '2026-11-25');
  const code = await h.app.handlers.createDeviceCode({ label: ' 내 폰 ' });
  assert.equal(code, 'SB1.one-time-code');
  await h.app.handlers.revokeDevice('device-1');
  assert.deepEqual(h.writes.map(([name]) => name), ['add', 'update', 'delete', 'settings', 'device', 'revoke']);
  assert.equal(h.reads.length, 7);
});

test('잘못된 금액, 날짜, 분류, 결제자 및 예산은 한국어 오류로 쓰기 전에 차단한다', async (t) => {
  const h = harness();
  t.after(() => h.app.destroy());
  await h.app.start();
  for (const value of [
    { amount: 0 }, { amount: 1.5 }, { amount: NaN }, { amount: '1000' }, { amount: 2147483648 },
    { paidOn: '2026-02-29' }, { paidOn: '2026-2-01' }, { category: 'unknown' }, { payerId: 'outsider' },
  ]) {
    await assert.rejects(h.app.handlers.addTransaction({ ...input, ...value }), /[가-힣]/);
  }
  for (const value of [
    { totalBudget: -1 }, { groceryBudget: 800000 }, { totalBudget: 1.1 }, { monthStartDay: 29 },
  ]) {
    await assert.rejects(h.app.handlers.saveSettings({ ...h.state.settings, ...value }), /[가-힣]/);
  }
  await assert.rejects(h.app.handlers.createDeviceCode({ label: ' ' }), /기기 이름/);
  await assert.rejects(h.app.handlers.changeMonth(2), /기간/);
  assert.equal(h.writes.length, 0);
});

test('같은 시점의 여러 새로고침은 한 번의 조회로 합친다', async (t) => {
  const h = harness();
  t.after(() => h.app.destroy());
  await h.app.start();
  const before = h.counts.sessions;
  await Promise.all([h.app.handlers.refresh(), h.app.handlers.refresh(), h.app.handlers.refresh()]);
  assert.equal(h.counts.sessions - before, 1);
  assert.equal(h.reads.length, 2);
});

test('진행 중 기간 이동은 순서대로 조회하고 오래된 응답을 그리지 않는다', async (t) => {
  const h = harness();
  t.after(() => h.app.destroy());
  await h.app.start();
  const blocked = deferred();
  const entered = deferred();
  const original = h.api.listTransactions;
  h.api.listTransactions = async (range) => {
    if (range.start === '2026-11-01') { entered.resolve(); await blocked.promise; }
    return original(range);
  };
  const old = h.app.handlers.changeMonth(-1);
  await entered.promise;
  const latest = h.app.handlers.changeMonth(1);
  blocked.resolve();
  await Promise.all([old, latest]);
  assert.equal(h.view().period.start, '2026-12-01');
  assert.deepEqual(h.events.filter(([name]) => name === 'render').map(([, view]) => view.period.start), ['2026-12-01', '2026-12-01']);
});

test('실시간 변경과 앱 복귀는 갱신하고 숨긴 앱과 해제된 앱에서는 조회하지 않는다', async (t) => {
  const h = harness();
  t.after(() => h.app.destroy());
  await h.app.start();
  h.realtime(); h.realtime();
  await turn();
  assert.equal(h.reads.length, 2);
  h.doc.visibilityState = 'hidden';
  h.doc.dispatchEvent(new Event('visibilitychange'));
  await turn();
  assert.equal(h.reads.length, 2);
  h.doc.visibilityState = 'visible';
  h.doc.dispatchEvent(new Event('visibilitychange'));
  await turn();
  assert.equal(h.reads.length, 3);
  h.app.destroy();
  h.doc.dispatchEvent(new Event('visibilitychange'));
  h.realtime();
  await turn();
  assert.equal(h.reads.length, 3);
});

test('조회 도중 로그아웃하면 이전 계정의 장부 응답을 그리지 않는다', async (t) => {
  const h = harness();
  t.after(() => h.app.destroy());
  await h.app.start();
  const blocked = deferred();
  const entered = deferred();
  h.api.listTransactions = async () => { entered.resolve(); await blocked.promise; return []; };
  const pending = h.app.handlers.refresh();
  await entered.promise;
  h.state.session = null;
  assert.equal(h.auth('SIGNED_OUT', null), undefined);
  blocked.resolve();
  await pending;
  assert.equal(h.events.at(-1)[0], 'showLogin');
  assert.equal(h.events.filter(([name]) => name === 'render').length, 1);
  await assert.rejects(h.app.handlers.addTransaction(input), /명단/);
});

test('저장 후 조회가 실패해도 일회용 연결 코드를 잃지 않는다', async (t) => {
  const h = harness();
  t.after(() => h.app.destroy());
  await h.app.start();
  h.api.getSettings = async () => { throw new Error('예산 설정을 불러오지 못했습니다.'); };
  assert.equal(await h.app.handlers.createDeviceCode({ label: '폰' }), 'SB1.one-time-code');
  assert.match(h.events.at(-1)[1], /변경은 저장했지만/);
});

test('초기 조회 실패는 로딩 화면에 머물지 않고 한국어 오류를 보여 준다', async (t) => {
  const h = harness();
  t.after(() => h.app.destroy());
  h.api.getSettings = async () => { throw new Error('예산 설정을 불러오지 못했습니다.'); };
  await h.app.start();
  assert.deepEqual(h.events.at(-1), ['showLogin', { error: '예산 설정을 불러오지 못했습니다.' }]);
});

test('양수 거래만 품목을 조회하고 view와 기기 상태를 전달한다', async (t) => {
  const receipt = { source: 'lottemart', lines: [{ name: '시험 품목' }] };
  const device = { id: 'tablet', kind: 'collector', status: { pending: 1 }, statusAt: '2026-12-14' };
  const h = harness({ state: {
    transactions: [{ ...input, id: 'paid' }, { ...input, id: 'refund', amount: -100 }],
    receipts: { paid: receipt }, devices: [device],
  } });
  t.after(() => h.app.destroy());
  h.api.listPurchaseReceipts = async (ids) => { assert.deepEqual(ids, ['paid']); return h.state.receipts; };
  await h.app.start();
  assert.deepEqual(h.view().receipts, { paid: { ...receipt, lines: [{ name: '시험 품목', photo: null }] } });
  assert.deepEqual(h.view().devices, [device]);
  await h.app.handlers.dismissReceipt('paid');
  assert.deepEqual(h.writes, [['dismiss', 'paid']]);
  assert.deepEqual(h.view().receipts, {});
  assert.equal(h.reads.length, 2);
  await assert.rejects(h.app.handlers.dismissReceipt(''), /내역/);
});

test('품목 읽기 실패는 장부를 그린 뒤 한 번만 알린다', async (t) => {
  const h = harness({ state: { transactions: [{ ...input, id: 'paid' }] } });
  t.after(() => h.app.destroy());
  h.api.listPurchaseReceipts = async () => { throw new Error('품목을 불러오지 못했습니다.'); };
  await h.app.start();
  assert.deepEqual(h.view().receipts, {});
  assert.equal(h.view().transactions.length, 1);
  assert.deepEqual(h.events.slice(-2).map(([name]) => name), ['render', 'toast']);
  assert.equal(h.events.filter(([name]) => name === 'toast').length, 1);
});

const photoA = 'data:image/jpeg;base64,/9j/AA==';
const photoB = 'data:image/jpeg;base64,/9j/BA==';
const photoReceipt = (photoCount) => ({
  source: 'emart', photoCount, lines: [
    { lineNo: 1, kind: 'item', name: '시험 상품 가' },
    { lineNo: 2, kind: 'discount', name: '시험 할인' },
    { lineNo: 7, kind: 'item', name: '시험 상품 나' },
  ],
});

test('품목을 먼저 그리고 사진이 있는 결제만 이어서 읽어 줄 번호에 맞춰 다시 그린다', async (t) => {
  const h = harness({ state: {
    transactions: [{ ...input, id: 'paid' }, { ...input, id: 'empty' }],
    receipts: { paid: photoReceipt(1), empty: photoReceipt(0) },
  } });
  t.after(() => h.app.destroy());
  const blocked = deferred();
  const requests = [];
  h.api.listPurchasePhotos = async (ids) => {
    requests.push({ ids, view: h.view() });
    return blocked.promise;
  };
  await h.app.start();
  const first = h.view();
  assert.deepEqual(requests, [{ ids: ['paid'], view: first }]);
  assert.deepEqual(first.receipts.paid.lines.map(({ photo }) => photo), [null, null, null]);
  assert.equal(first.receipts.empty.lines[0].photo, null);
  blocked.resolve({ paid: { 7: photoA } });
  await turn();
  assert.deepEqual(h.view().receipts.paid.lines.map(({ photo }) => photo), [null, null, photoA]);
  assert.equal(first.receipts.paid.lines[2].photo, null);
  assert.equal(h.events.filter(([name]) => name === 'render').length, 2);
  assert.equal(h.view().summary, first.summary);
});

test('사진을 읽는 중이거나 이미 읽었으면 재사용하고 개수가 바뀐 결제만 다시 읽는다', async (t) => {
  const h = harness({ state: {
    transactions: [{ ...input, id: 'a' }, { ...input, id: 'b' }],
    receipts: { a: photoReceipt(1), b: photoReceipt(1) },
  } });
  t.after(() => h.app.destroy());
  const first = deferred();
  const requests = [];
  h.api.listPurchasePhotos = async (ids) => {
    requests.push(ids);
    return requests.length === 1 ? first.promise : { a: { 1: photoB, 7: photoA } };
  };
  await h.app.start();
  await h.app.handlers.refresh();
  first.resolve({ a: { 1: photoA }, b: { 7: photoB } });
  await turn();
  await h.app.handlers.refresh();
  assert.deepEqual(requests, [['a', 'b']]);
  assert.equal(h.view().receipts.a.lines[0].photo, photoA);
  assert.equal(h.view().receipts.b.lines[2].photo, photoB);
  h.state.receipts.a = photoReceipt(2);
  h.realtime();
  await turn();
  assert.deepEqual(requests, [['a', 'b'], ['a']]);
  assert.deepEqual(h.view().receipts.a.lines.map(({ photo }) => photo), [photoB, null, photoA]);
  assert.equal(h.view().receipts.b.lines[2].photo, photoB);
  h.state.receipts.a = photoReceipt(0);
  await h.app.handlers.refresh();
  assert.equal(h.view().receipts.a.lines[0].photo, null);
  assert.equal(requests.length, 2);
});

test('사진 읽기만 실패하면 장부와 품목을 유지하고 안내 없이 다음 조회에서 다시 시도한다', async (t) => {
  const h = harness({ state: { transactions: [{ ...input, id: 'paid' }], receipts: { paid: photoReceipt(1) } } });
  t.after(() => h.app.destroy());
  h.api.listPurchasePhotos = async () => { throw new Error('사진 조회 실패'); };
  await h.app.start();
  await turn();
  assert.equal(h.view().transactions.length, 1);
  assert.equal(h.view().receipts.paid.lines[0].name, '시험 상품 가');
  assert.equal(h.view().receipts.paid.lines[0].photo, null);
  assert.deepEqual(h.events.map(([name]) => name), ['showLoading', 'render']);
  h.api.listPurchasePhotos = async () => ({ paid: { 1: photoA } });
  await h.app.handlers.refresh();
  await turn();
  assert.equal(h.view().receipts.paid.lines[0].photo, photoA);
});

test('결제일을 고쳐 다른 달에서 같은 결제를 봐도 이전 화면의 늦은 사진을 쓰지 않는다', async (t) => {
  const h = harness({ state: { transactions: [{ ...input, id: 'paid' }], receipts: { paid: photoReceipt(1) } } });
  t.after(() => h.app.destroy());
  const blocked = deferred();
  h.api.listPurchasePhotos = async () => blocked.promise;
  await h.app.start();
  h.state.transactions = [{ ...input, id: 'paid', paidOn: '2026-11-10' }];
  h.api.listPurchasePhotos = async () => ({ paid: { 7: photoB } });
  await h.app.handlers.changeMonth(-1);
  await turn();
  const count = h.events.length;
  blocked.resolve({ paid: { 1: photoA } });
  await turn();
  assert.equal(h.events.length, count);
  assert.equal(h.view().period.start, '2026-11-01');
  assert.deepEqual(h.view().receipts.paid.lines.map(({ photo }) => photo), [null, null, photoB]);
});

test('로그아웃하면 사진을 비우고 재로그인해도 앞 세션의 늦은 응답을 무시한다', async (t) => {
  const h = harness({ state: { transactions: [{ ...input, id: 'paid' }], receipts: { paid: photoReceipt(1) } } });
  t.after(() => h.app.destroy());
  const blocked = deferred();
  let calls = 0;
  h.api.listPurchasePhotos = async () => {
    calls += 1;
    if (calls === 2) return blocked.promise;
    return { paid: { 1: calls === 1 ? photoA : photoB } };
  };
  const login = () => h.app.handlers.signIn({ email: 'one@example.invalid', password: 'test' });
  await h.app.start();
  await turn();
  assert.equal(h.view().receipts.paid.lines[0].photo, photoA);
  await h.app.handlers.signOut();
  await login();
  assert.equal(h.view().receipts.paid.lines[0].photo, null);
  assert.equal(calls, 2);
  h.state.session = null;
  h.auth('SIGNED_OUT', null);
  await h.app.handlers.refresh();
  assert.equal(h.events.at(-1)[0], 'showLogin');
  await login();
  await turn();
  blocked.resolve({ paid: { 1: photoA } });
  await turn();
  assert.equal(h.view().receipts.paid.lines[0].photo, photoB);
  assert.equal(calls, 3);
  assert.equal(h.events.some(([name]) => name === 'toast'), false);
});

test('기기 종류를 전달하고 생략하면 card를 사용한다', async (t) => {
  const h = harness();
  t.after(() => h.app.destroy());
  await h.app.start();
  await h.app.handlers.createDeviceCode({ label: ' 태블릿 ', kind: 'collector' });
  await h.app.handlers.createDeviceCode({ label: '폰' });
  assert.deepEqual(h.writes, [['device', '태블릿', 'collector'], ['device', '폰', 'card']]);
  await assert.rejects(h.app.handlers.createDeviceCode({ label: '태블릿', kind: 'unknown' }), /기기 종류/);
});

const phoneAgent = 'Test Browser SharedBudgetApp/1.0';

test('앱에서만 이 폰 연결을 열고 정리한 뒤에는 이전 함수도 쓸 수 없다', async () => {
  for (const userAgent of ['Test Browser', 'SharedBudgetApp']) {
    const h = harness({ userAgent });
    await h.app.start();
    assert.equal('sharedBudgetPhone' in h.phoneTarget, false);
    h.app.destroy();
  }
  const h = harness({ userAgent: phoneAgent });
  await h.app.start();
  const { connect } = h.phoneTarget.sharedBudgetPhone;
  h.app.dispose();
  assert.equal('sharedBudgetPhone' in h.phoneTarget, false);
  await assert.rejects(connect(), { message: 'login' });
  assert.deepEqual(h.writes, []);
});

test('로그인 전, 명단 밖, 로그아웃 뒤에는 이 폰 연결을 거절한다', async (t) => {
  for (const state of [{ session: null }, { member: false }, { members: [] }]) {
    const h = harness({ userAgent: phoneAgent, state });
    t.after(() => h.app.destroy());
    const starting = h.app.start();
    const { connect } = h.phoneTarget.sharedBudgetPhone;
    await assert.rejects(connect(), { message: 'login' });
    await starting;
    await assert.rejects(connect(), { message: 'login' });
    assert.deepEqual(h.writes, []);
  }
  const h = harness({ userAgent: phoneAgent });
  t.after(() => h.app.destroy());
  await h.app.start();
  await h.app.handlers.signOut();
  await assert.rejects(h.phoneTarget.sharedBudgetPhone.connect(), { message: 'login' });
  assert.equal(h.writes.some(([name]) => name === 'device'), false);
});

test('장부를 읽는 동안 누른 이 폰 연결은 다 읽은 뒤 이어진다', async (t) => {
  const h = harness({ userAgent: phoneAgent });
  t.after(() => h.app.destroy());
  const starting = h.app.start();
  const { connect } = h.phoneTarget.sharedBudgetPhone;
  assert.equal(await connect(), 'SB1.one-time-code');
  await starting;
  const refreshing = h.app.handlers.refresh();
  assert.equal(await connect(), 'SB1.one-time-code');
  await refreshing;
  assert.equal(h.writes.length, 2);
});

test('장부를 읽지 못했으면 로그인 문제로 알리지 않는다', async (t) => {
  const h = harness({ userAgent: phoneAgent });
  t.after(() => h.app.destroy());
  h.api.getMembers = async () => { throw new Error('offline'); };
  const starting = h.app.start();
  await assert.rejects(h.phoneTarget.sharedBudgetPhone.connect(), { message: 'offline' });
  await starting;
  assert.deepEqual(h.writes, []);
});

test('기기 목록을 새로 읽을 때까지 한 약속을 공유하고 끝나면 새 코드를 만든다', async (t) => {
  const h = harness({ userAgent: phoneAgent });
  t.after(() => h.app.destroy());
  await h.app.start();
  const entered = deferred();
  const blocked = deferred();
  h.api.listDevices = async () => { entered.resolve(); await blocked.promise; return [{ id: 'phone' }]; };
  const { connect } = h.phoneTarget.sharedBudgetPhone;
  const first = connect();
  assert.equal(connect(), first);
  await entered.promise;
  assert.equal(connect(), first);
  blocked.resolve();
  assert.equal(await first, 'SB1.one-time-code');
  assert.deepEqual(h.view().devices, [{ id: 'phone' }]);
  assert.equal(JSON.stringify(h.events).includes('SB1.'), false);
  assert.deepEqual(h.writes, [['device', '공동생활비 앱 (갤럭시)', 'card']]);
  const second = connect();
  assert.notEqual(second, first);
  await second;
  assert.equal(h.writes.length, 2);
});

test('연결 실패 뒤 다시 시도할 수 있고 연결 도중 로그아웃하면 코드를 돌려주지 않는다', async (t) => {
  const h = harness({ userAgent: phoneAgent });
  t.after(() => h.app.destroy());
  await h.app.start();
  const { connect } = h.phoneTarget.sharedBudgetPhone;
  h.api.createDevice = async () => { throw new Error('failed'); };
  await assert.rejects(connect(), { message: 'failed' });
  const blocked = deferred();
  h.api.createDevice = async () => { await blocked.promise; return 'SB1.one-time-code'; };
  const result = connect();
  await h.app.handlers.signOut();
  blocked.resolve();
  await assert.rejects(result, { message: 'login' });
});

test('송금을 추가·삭제한 뒤 다시 읽고 부담액과 기간별 view를 갱신한다', async (t) => {
  const h = harness({ state: { transactions: [
    { ...input, amount: 550000 }, { ...input, amount: 50000, payerId: 'two' },
  ] } });
  t.after(() => h.app.destroy());
  await h.app.start();
  await h.app.handlers.addTransfer({ ...transferInput, memo: ' 생활비 ' });
  assert.deepEqual(h.writes[0], ['addTransfer', transferInput]);
  assert.deepEqual(h.view().transfers, [{ ...transferInput, id: 'transfer-new', createdAt: '2026-12-14T00:00:00Z' }]);
  assert.deepEqual(h.view().summary.byMember, [
    { memberId: 'one', paid: 550000, sent: 0, received: 250000, spent: 300000 },
    { memberId: 'two', paid: 50000, sent: 250000, received: 0, spent: 300000 },
  ]);
  await h.app.handlers.changeMonth(-1);
  assert.deepEqual(h.view().transfers, []);
  assert.equal(h.view().summary.byMember[0].received, 0);
  await h.app.handlers.changeMonth(0);
  await h.app.handlers.deleteTransfer('transfer-new');
  assert.deepEqual(h.view().transfers, []);
  assert.equal(h.view().summary.byMember[0].spent, 550000);
  assert.equal(h.view().summary.total.spent, 600000);
  assert.deepEqual(h.writes[1], ['deleteTransfer', 'transfer-new']);
  assert.deepEqual(h.transferReads, h.reads);
  assert.equal(h.reads.length, 5);
});

test('송금의 금액·서로 다른 명단 사용자·실제 날짜·메모를 한국어 오류로 검증한다', async (t) => {
  const h = harness();
  t.after(() => h.app.destroy());
  await h.app.start();
  for (const amount of [0, -1, 1.5, NaN, Infinity, '1000', null, undefined, 2147483648]) {
    await assert.rejects(h.app.handlers.addTransfer({ ...transferInput, amount }), /금액을 1원 이상 정수/);
  }
  for (const [value, message] of [
    [{ fromMemberId: 'outsider' }, /보낸 사람/], [{ toMemberId: 'outsider' }, /받는 사람/],
    [{ fromMemberId: 'one' }, /보낸 사람과 받는 사람이 같아요/],
    ...['2026-02-29', '2026-04-31', '2026-2-01', '0000-01-01', '', null, undefined].map((sentOn) => [{ sentOn }, /날짜/]),
    ...['가'.repeat(101), '😀'.repeat(101), null, 12, {}].map((memo) => [{ memo }, /메모/]),
  ]) {
    await assert.rejects(h.app.handlers.addTransfer({ ...transferInput, ...value }), message);
  }
  await assert.rejects(h.app.handlers.addTransfer(), /금액/);
  await assert.rejects(h.app.handlers.deleteTransfer(''), /내역/);
  assert.equal(h.writes.length, 0);
  await h.app.handlers.addTransfer({ ...transferInput, amount: 1, memo: undefined, sentOn: '2028-02-29' });
  await h.app.handlers.addTransfer({ ...transferInput, amount: 2147483647, memo: '😀'.repeat(100) });
  assert.equal(h.writes[0][1].memo, '');
  assert.equal(h.writes[1][1].memo, '😀'.repeat(100));
});

test('명단 밖이거나 로그아웃한 사용자는 송금을 추가·삭제할 수 없다', async (t) => {
  for (const state of [{ member: false }, { session: null }]) {
    const h = harness({ state });
    t.after(() => h.app.destroy());
    await h.app.start();
    await assert.rejects(h.app.handlers.addTransfer(transferInput), /명단/);
    await assert.rejects(h.app.handlers.deleteTransfer('transfer-new'), /명단/);
    assert.equal(h.writes.length, 0);
    assert.equal(h.transferReads.length, 0);
  }
});

test('확인할 결제는 연결된 카드 기기의 유효한 정수만 합산하고 0과 모름을 구분한다', async (t) => {
  const card = (status, extra = {}) => ({ kind: 'card', revoked: false, status, ...extra });
  const ignored = [
    card({ pending_review: 4 }, { revoked: true }),
    card({ pending_review: 6 }, { kind: 'collector' }),
    ...[undefined, null, {}, { pending_review: null }, { pending_review: '2' },
      { pending_review: 1.5 }, { pending_review: -1 }, { pending_review: 1000 },
      { pending_review: NaN }, { pending_review: Infinity }, { pending_review: true }].map((status) => card(status)),
  ];
  for (const [devices, expected] of [
    [[], null], [ignored, null], [[...ignored, card({ pending_review: 0 })], 0],
    [[...ignored, card({ pending_review: 2 }), card({ pending_review: 999 }), card({ pending_review: 3 })], 1004],
  ]) {
    const h = harness({ state: { devices } });
    t.after(() => h.app.destroy());
    await h.app.start();
    assert.equal(h.view().pendingReview, expected);
  }
});

test('송금 저장 뒤 조회 실패는 중복 저장을 유발하는 저장 오류로 돌려주지 않는다', async (t) => {
  const h = harness();
  t.after(() => h.app.destroy());
  await h.app.start();
  h.api.listTransfers = async () => { throw new Error('송금 내역을 불러오지 못했습니다.'); };
  await h.app.handlers.addTransfer(transferInput);
  assert.equal(h.writes.length, 1);
  assert.match(h.events.at(-1)[1], /변경은 저장했지만/);
  assert.equal(h.events.filter(([name]) => name === 'render').length, 1);
});

test('품목을 기다리는 중 기간·세션이 바뀌면 이전 응답과 오류를 표시하지 않는다', async (t) => {
  for (const sessionChanged of [false, true]) {
    const h = harness({ state: { transactions: [{ ...input, id: 'paid' }] } });
    t.after(() => h.app.destroy());
    await h.app.start();
    const entered = deferred();
    const blocked = deferred();
    let first = true;
    h.api.listPurchaseReceipts = async () => {
      if (first) { first = false; entered.resolve(); await blocked.promise; throw new Error('이전 품목 오류'); }
      return {};
    };
    const pending = h.app.handlers.refresh();
    await entered.promise;
    let changed;
    if (sessionChanged) { h.state.session = null; h.auth('SIGNED_OUT', null); }
    else changed = h.app.handlers.changeMonth(-1);
    blocked.resolve();
    await Promise.all([pending, changed]);
    assert.equal(h.events.filter(([name]) => name === 'toast').length, 0);
    assert.equal(h.events.filter(([name]) => name === 'render').length, sessionChanged ? 1 : 2);
    assert.equal(h.events.at(-1)[0], sessionChanged ? 'showLogin' : 'render');
    if (!sessionChanged) assert.equal(h.view().period.start, '2026-11-01');
  }
});
