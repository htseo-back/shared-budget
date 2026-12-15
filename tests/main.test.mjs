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
    transactions: [], devices: [], ...options.state,
  };
  const events = [];
  const writes = [];
  const reads = [];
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
    async addTransaction(value) { writes.push(['add', value]); state.transactions.push({ ...value, id: 'new', source: 'manual', createdAt: '2026-12-14T00:00:00Z' }); },
    async updateTransaction(id, value) { writes.push(['update', id, value]); },
    async deleteTransaction(id) { writes.push(['delete', id]); },
    async saveSettings(value) { writes.push(['settings', value]); state.settings = value; },
    async createDevice(label) { writes.push(['device', label]); return 'SB1.one-time-code'; },
    async revokeDevice(id) { writes.push(['revoke', id]); },
    subscribe(callback) { realtime = callback; counts.subscriptions += 1; return () => { counts.stopped += 1; }; },
  };
  const doc = new EventTarget();
  doc.visibilityState = 'visible';
  doc.getElementById = () => ({ id: 'app' });
  const app = createApp({
    document: doc,
    uiFactory(root, handlers) {
      assert.equal(root.id, 'app');
      assert.deepEqual(Object.keys(handlers).sort(), [
        'signIn', 'signOut', 'addTransaction', 'updateTransaction', 'deleteTransaction', 'saveSettings',
        'createDeviceCode', 'revokeDevice', 'changeMonth', 'refresh',
      ].sort());
      return Object.fromEntries(['showLoading', 'showConfigMissing', 'showLogin', 'showNotMember', 'render', 'toast']
        .map((name) => [name, (...args) => events.push([name, ...args])]));
    },
    apiFactory: options.apiFactory ?? (() => api),
    config: options.config ?? { url: 'https://example.supabase.co', key: 'public-key' },
    today: () => '2026-12-14',
  });
  return {
    app, state, events, writes, reads, counts, api, doc,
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
  assert.deepEqual(h.view().summary.byMember, [{ memberId: 'one', spent: 0 }, { memberId: 'two', spent: 0 }]);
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
