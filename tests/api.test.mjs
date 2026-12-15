import test from 'node:test';
import assert from 'node:assert/strict';
import { createApi } from '../docs/js/api.js';

function fakeClient(results = []) {
  const calls = [];
  const client = {
    calls,
    from(table) {
      const call = { table, operations: [] };
      calls.push(call);
      const result = results.shift();
      assert.notEqual(result, undefined, `예상하지 않은 조회: ${table}`);
      const query = {};
      for (const method of ['select', 'insert', 'update', 'delete', 'eq', 'gte', 'lte', 'order', 'range', 'single', 'maybeSingle']) {
        query[method] = (...args) => { call.operations.push([method, ...args]); return query; };
      }
      query.then = (resolve, reject) => Promise.resolve(result).then(resolve, reject);
      return query;
    },
    async rpc(name, args) {
      calls.push({ rpc: name, args });
      return results.shift();
    },
  };
  return client;
}

const success = (data) => ({ data, error: null });
const makeApi = (client) => createApi({ url: 'https://example.supabase.co', key: 'public-key', client });
const settingsRow = { total_budget: 700000, grocery_budget: 400000, month_start_day: 25 };
const settings = { totalBudget: 700000, groceryBudget: 400000, monthStartDay: 25 };
const transactionRow = {
  id: 'tx-1', paid_on: '2026-12-14', amount: -12300, merchant: '마트', category: 'grocery',
  payer_id: 'member-1', source: 'auto', created_at: '2026-12-14T10:00:00Z',
};
const transaction = {
  id: 'tx-1', paidOn: '2026-12-14', amount: -12300, merchant: '마트', category: 'grocery',
  payerId: 'member-1', source: 'auto', createdAt: '2026-12-14T10:00:00Z',
};

test('명단과 설정을 camelCase로 읽고 가입 순서 및 단일 설정 행을 요청한다', async () => {
  const client = fakeClient([
    success([{ user_id: 'member-1', display_name: '하나', created_at: '2026-12-14' }]),
    success({ user_id: 'member-1' }), success(null), success(settingsRow), success(settingsRow),
  ]);
  const api = makeApi(client);
  assert.deepEqual(await api.getMembers(), [{ id: 'member-1', name: '하나' }]);
  assert.equal(await api.isMember('member-1'), true);
  assert.equal(await api.isMember('outsider'), false);
  assert.equal(await api.isMember(null), false);
  assert.deepEqual(await api.getSettings(), settings);
  assert.deepEqual(await api.saveSettings(settings), settings);
  assert.deepEqual(client.calls[0].operations[1], ['order', 'created_at', { ascending: true }]);
  assert.deepEqual(client.calls[3].operations[1], ['eq', 'id', 1]);
  assert.deepEqual(client.calls[4].operations[0], ['update', settingsRow]);
});

test('거래의 기간 포함 경계, 최신 순서, snake/camel 변환과 쓰기 필드 제한', async () => {
  const client = fakeClient([success([transactionRow]), success(transactionRow), success(transactionRow), success({ id: 'tx-1' })]);
  const api = makeApi(client);
  assert.deepEqual(await api.listTransactions({ start: '2026-12-01', end: '2026-12-31' }), [transaction]);
  assert.deepEqual(await api.addTransaction({ ...transaction, deviceId: 'forged', externalId: 'forged' }), transaction);
  assert.deepEqual(await api.updateTransaction('tx-1', transaction), transaction);
  await api.deleteTransaction('tx-1');
  assert.deepEqual(client.calls[0].operations.slice(1, 5), [
    ['gte', 'paid_on', '2026-12-01'], ['lte', 'paid_on', '2026-12-31'],
    ['order', 'paid_on', { ascending: false }], ['order', 'created_at', { ascending: false }],
  ]);
  const row = { amount: -12300, merchant: '마트', category: 'grocery', payer_id: 'member-1', paid_on: '2026-12-14' };
  assert.deepEqual(client.calls[1].operations[0], ['insert', row]);
  assert.deepEqual(client.calls[2].operations.slice(0, 2), [['update', row], ['eq', 'id', 'tx-1']]);
  assert.deepEqual(client.calls[3].operations.slice(0, 2), [['delete'], ['eq', 'id', 'tx-1']]);
});

test('응답 한도를 넘는 월 거래도 끝까지 읽는다', async () => {
  const client = fakeClient([
    success(Array.from({ length: 500 }, (_, index) => ({ ...transactionRow, id: `tx-${index}` }))),
    success([{ ...transactionRow, id: 'last' }]),
  ]);
  const rows = await makeApi(client).listTransactions({ start: '2026-12-01', end: '2026-12-31' });
  assert.equal(rows.length, 501);
  assert.equal(rows.at(-1).id, 'last');
  assert.deepEqual(client.calls.map(({ operations }) => operations.at(-1)), [['range', 0, 499], ['range', 500, 999]]);
});

test('기기 목록은 해시를 조회하지 않으며 해제는 revoked_at만 갱신한다', async () => {
  const base = { id: 'dev', label: '갤럭시', member_id: 'member-1', created_at: '2026-12-14', last_used_at: null };
  const client = fakeClient([success([{ ...base, revoked_at: null }, { ...base, id: 'old', revoked_at: '2026-12-15' }]), success({ id: 'dev' })]);
  const api = makeApi(client);
  const rows = await api.listDevices();
  assert.deepEqual(rows[0], { id: 'dev', label: '갤럭시', memberId: 'member-1', createdAt: '2026-12-14', lastUsedAt: null, revoked: false });
  assert.equal(rows[1].revoked, true);
  assert.equal(client.calls[0].operations[0][1].includes('token_hash'), false);
  assert.notEqual(client.calls[0].operations[0][1], '*');
  await api.revokeDevice('dev');
  const update = client.calls[1].operations[0][1];
  assert.deepEqual(Object.keys(update), ['revoked_at']);
  assert.ok(Number.isFinite(Date.parse(update.revoked_at)));
});

test('SB1 연결 코드는 패딩 없는 base64url JSON의 u/k/t를 그대로 보존한다', async () => {
  const client = fakeClient([success('test-token_123-ABC')]);
  const api = createApi({ url: 'https://example.supabase.co/한국', key: 'public-key', client });
  const code = await api.createDevice('내 갤럭시');
  assert.match(code, /^SB1\.[A-Za-z0-9_-]+$/);
  assert.deepEqual(JSON.parse(Buffer.from(code.slice(4), 'base64url').toString('utf8')), {
    u: 'https://example.supabase.co/한국', k: 'public-key', t: 'test-token_123-ABC',
  });
  assert.deepEqual(client.calls[0], { rpc: 'create_device', args: { p_label: '내 갤럭시' } });
});

test('로그인 오류 및 네트워크 예외는 한국어 Error로 바뀐다', async () => {
  for (const [error, expected] of [
    [{ code: 'invalid_credentials', message: 'Invalid login credentials' }, /이메일 또는 비밀번호/],
    [{ code: 'email_not_confirmed' }, /이메일 인증/],
    [{ message: 'Failed to fetch' }, /네트워크/],
    [{ status: 429 }, /요청이 많습니다/],
  ]) {
    const api = makeApi({ auth: { signInWithPassword: async () => ({ error }) } });
    await assert.rejects(api.signIn('a@example.com', 'secret-test-value'), expected);
  }
  const api = makeApi({ auth: { signInWithPassword: async () => { throw new TypeError('Network request failed'); } } });
  await assert.rejects(api.signIn('a@example.com', 'test'), /네트워크/);
});

test('세션, 인증 구독 해제 및 로그아웃', async () => {
  const session = { user: { id: 'member-1' } };
  let authCallback;
  let unsubscribed = 0;
  let signedOut = false;
  const api = makeApi({ auth: {
    getSession: async () => success({ session }),
    signInWithPassword: async (args) => { assert.deepEqual(args, { email: 'a@example.com', password: 'test' }); return success({ session }); },
    signOut: async () => { signedOut = true; return success(null); },
    onAuthStateChange: (fn) => { authCallback = fn; return { data: { subscription: { unsubscribe() { unsubscribed += 1; } } } }; },
  } });
  assert.equal(await api.getSession(), session);
  assert.equal(await api.signIn('a@example.com', 'test'), session);
  let observed;
  const stop = api.onAuthChange((event, value) => { observed = [event, value]; });
  authCallback('SIGNED_IN', session);
  assert.deepEqual(observed, ['SIGNED_IN', session]);
  stop(); stop();
  assert.equal(unsubscribed, 1);
  await api.signOut();
  assert.equal(signedOut, true);
});

test('실시간 변경과 재연결은 새로 읽기를 요청하고 구독을 해제한다', () => {
  let eventCallback;
  let statusCallback;
  let removed = 0;
  let changed = 0;
  const channel = {
    on(type, filter, callback) {
      assert.equal(type, 'postgres_changes');
      assert.deepEqual(filter, { event: '*', schema: 'public', table: 'transactions' });
      eventCallback = callback;
      return this;
    },
    subscribe(callback) { statusCallback = callback; return this; },
  };
  const api = makeApi({ channel: () => channel, removeChannel(value) { assert.equal(value, channel); removed += 1; } });
  const stop = api.subscribe(() => { changed += 1; });
  eventCallback();
  statusCallback('SUBSCRIBED');
  assert.equal(changed, 2);
  stop(); stop();
  assert.equal(removed, 1);
});

test('RLS나 삭제된 행으로 변경 대상이 없으면 성공으로 숨기지 않는다', async () => {
  const api = makeApi(fakeClient([{ data: null, error: { code: 'PGRST116' } }]));
  await assert.rejects(api.deleteTransaction('gone'), /삭제하지 못했습니다/);
});
