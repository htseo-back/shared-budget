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
      for (const method of ['select', 'insert', 'update', 'delete', 'eq', 'in', 'is', 'gte', 'lte', 'order', 'range', 'single', 'maybeSingle']) {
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
const transferRow = {
  id: 'tr-1', sent_on: '2026-12-14', amount: 250000, from_member: 'member-2',
  to_member: 'member-1', memo: '생활비', created_at: '2026-12-14T10:00:00Z',
};
const transfer = {
  id: 'tr-1', sentOn: '2026-12-14', amount: 250000, fromMemberId: 'member-2',
  toMemberId: 'member-1', memo: '생활비', createdAt: '2026-12-14T10:00:00Z',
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

test('송금의 기간 포함 경계·최신 순서·camelCase 변환과 추가·삭제 쿼리', async () => {
  const client = fakeClient([success([transferRow]), success(transferRow), success({ id: 'tr-1' })]);
  const api = makeApi(client);
  assert.deepEqual(await api.listTransfers({ start: '2026-12-01', end: '2026-12-31' }), [transfer]);
  assert.deepEqual(await api.addTransfer({ ...transfer, created_by: 'forged' }), transfer);
  await api.deleteTransfer('tr-1');
  assert.ok(client.calls.every(({ table }) => table === 'transfers'));
  assert.deepEqual(client.calls[0].operations, [
    ['select', 'id,sent_on,amount,from_member,to_member,memo,created_at'],
    ['gte', 'sent_on', '2026-12-01'], ['lte', 'sent_on', '2026-12-31'],
    ['order', 'sent_on', { ascending: false }], ['order', 'created_at', { ascending: false }],
    ['order', 'id', { ascending: false }], ['range', 0, 499],
  ]);
  assert.deepEqual(client.calls[1].operations, [
    ['insert', { amount: 250000, sent_on: '2026-12-14', from_member: 'member-2', to_member: 'member-1', memo: '생활비' }],
    ['select', 'id,sent_on,amount,from_member,to_member,memo,created_at'], ['single'],
  ]);
  assert.deepEqual(client.calls[2].operations, [['delete'], ['eq', 'id', 'tr-1'], ['select', 'id'], ['single']]);
});

test('송금도 페이지를 끝까지 읽고 메모를 생략하면 빈 문자열로 보낸다', async () => {
  const client = fakeClient([
    success(Array.from({ length: 500 }, (_, id) => ({ ...transferRow, id: `tr-${id}` }))),
    success([{ ...transferRow, id: 'last' }]), success({ ...transferRow, memo: '' }),
  ]);
  const api = makeApi(client);
  const rows = await api.listTransfers({ start: '2026-12-01', end: '2026-12-31' });
  assert.equal(rows.length, 501);
  assert.equal(rows.at(-1).id, 'last');
  assert.deepEqual(client.calls.map(({ operations }) => operations.at(-1)), [['range', 0, 499], ['range', 500, 999]]);
  assert.equal((await api.addTransfer({ ...transfer, memo: undefined })).memo, '');
  assert.equal(client.calls.at(-1).operations[0][1].memo, '');
});

test('송금 읽기·추가·삭제 실패를 빈 목록이나 성공으로 숨기지 않는다', async () => {
  const failure = { data: null, error: { code: 'PGRST116' } };
  await assert.rejects(makeApi(fakeClient([failure])).listTransfers({ start: '2026-12-01', end: '2026-12-31' }), /불러오지 못했습니다/);
  await assert.rejects(makeApi(fakeClient([failure])).addTransfer(transfer), /추가하지 못했습니다/);
  await assert.rejects(makeApi(fakeClient([failure])).deleteTransfer('gone'), /삭제하지 못했습니다/);
});

test('기기 종류·수집 상태를 읽고 해시는 조회하지 않으며 해제는 revoked_at만 갱신한다', async () => {
  const status = { pending: 1, stores: { lottemart: { enabled: true, state: 'ok' } } };
  const base = { id: 'dev', label: '태블릿', member_id: 'member-1', created_at: '2026-12-14', last_used_at: null,
    kind: 'collector', status, status_at: '2026-12-15' };
  const client = fakeClient([success([{ ...base, revoked_at: null }, { ...base, id: 'old', revoked_at: '2026-12-15' }]), success({ id: 'dev' })]);
  const api = makeApi(client);
  const rows = await api.listDevices();
  assert.deepEqual(rows[0], { id: 'dev', label: '태블릿', memberId: 'member-1', createdAt: '2026-12-14', lastUsedAt: null,
    revoked: false, kind: 'collector', status, statusAt: '2026-12-15' });
  assert.equal(rows[1].revoked, true);
  assert.equal(client.calls[0].operations[0][1].includes('token_hash'), false);
  assert.notEqual(client.calls[0].operations[0][1], '*');
  for (const column of ['kind', 'status', 'status_at']) assert.ok(client.calls[0].operations[0][1].split(',').includes(column));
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
  assert.deepEqual(client.calls[0], { rpc: 'create_device', args: { p_label: '내 갤럭시', p_kind: 'card' } });
});

test('수집기 연결 코드도 같은 SB1 형식으로 만들고 종류를 RPC로 전달한다', async () => {
  const client = fakeClient([success('collector-test-token')]);
  const code = await makeApi(client).createDevice('집 태블릿', 'collector');
  assert.deepEqual(client.calls[0], { rpc: 'create_device', args: { p_label: '집 태블릿', p_kind: 'collector' } });
  assert.deepEqual(JSON.parse(Buffer.from(code.slice(4), 'base64url').toString('utf8')), {
    u: 'https://example.supabase.co', k: 'public-key', t: 'collector-test-token',
  });
});

const receiptRow = {
  transaction_id: 'tx-1', source: 'naverpay', store_label: '테스트 브랜드스토어',
  purchased_at: '2026-01-10T20:15:30+09:00', items_total: 16610, discount_total: 4660,
  delivery_fee: 0, adjust_total: 0, paid_amount: 11950, created_at: '2026-01-10T20:30:00+09:00',
};
const itemRow = {
  transaction_id: 'tx-1', line_no: 1, kind: 'item', name: '테스트 라면 묶음(120g X 20개)',
  unit_price: 16610, quantity: 1, amount: 16610, applies_to: null,
};

test('지운 영수증을 제외해 거래 ID별로 묶고 품목은 줄 번호 순으로 요청한다', async () => {
  const discount = { ...itemRow, line_no: 2, kind: 'discount', name: '쿠폰할인', unit_price: null,
    quantity: null, amount: -4660, applies_to: 1 };
  const client = fakeClient([success([{ ...receiptRow, photo_count: 1 }]), success([itemRow, discount])]);
  const receipts = await makeApi(client).listPurchaseReceipts(['tx-1', 'dismissed', 'tx-1']);
  assert.deepEqual(receipts, { 'tx-1': {
    transactionId: 'tx-1', source: 'naverpay', storeLabel: '테스트 브랜드스토어',
    purchasedAt: receiptRow.purchased_at, itemsTotal: 16610, discountTotal: 4660,
    deliveryFee: 0, adjustTotal: 0, paidAmount: 11950, createdAt: receiptRow.created_at, photoCount: 1,
    lines: [
      { lineNo: 1, kind: 'item', name: itemRow.name, unitPrice: 16610, quantity: 1, amount: 16610, appliesTo: null },
      { lineNo: 2, kind: 'discount', name: '쿠폰할인', unitPrice: null, quantity: null, amount: -4660, appliesTo: 1 },
    ],
  } });
  assert.equal(client.calls[0].table, 'purchase_receipts');
  assert.ok(client.calls[0].operations[0][1].split(',').includes('photo_count'));
  assert.deepEqual(client.calls[0].operations.slice(1, 3), [['in', 'transaction_id', ['tx-1', 'dismissed']], ['is', 'dismissed_at', null]]);
  assert.equal(client.calls[1].table, 'purchase_items');
  assert.deepEqual(client.calls[1].operations.slice(1, 4), [
    ['in', 'transaction_id', ['tx-1']], ['order', 'transaction_id', { ascending: true }],
    ['order', 'line_no', { ascending: true }],
  ]);
});

test('빈 거래 목록은 조회하지 않고 영수증이 없으면 품목을 조회하지 않는다', async () => {
  const client = fakeClient([success([])]);
  const api = makeApi(client);
  assert.deepEqual(await api.listPurchaseReceipts([]), {});
  assert.equal(client.calls.length, 0);
  assert.deepEqual(await api.listPurchaseReceipts(['dismissed']), {});
  assert.equal(client.calls.length, 1);
});

test('품목 응답 한도를 넘어도 거래별 모든 줄을 읽고 줄 번호 순서를 유지한다', async () => {
  const receipts = Array.from({ length: 3 }, (_, index) => ({ ...receiptRow, transaction_id: `tx-${index}` }));
  const lines = receipts.flatMap((row) => Array.from({ length: 200 }, (_, index) => ({
    ...itemRow, transaction_id: row.transaction_id, line_no: index + 1,
  })));
  const client = fakeClient([success(receipts), success(lines.slice(0, 500)), success(lines.slice(500))]);
  const result = await makeApi(client).listPurchaseReceipts(receipts.map((row) => row.transaction_id));
  for (const row of receipts) {
    assert.deepEqual(result[row.transaction_id].lines.map((line) => line.lineNo), Array.from({ length: 200 }, (_, i) => i + 1));
  }
  assert.deepEqual(client.calls.slice(1).map(({ operations }) => operations.at(-1)), [['range', 0, 499], ['range', 500, 999]]);
});

test('거래 ID 목록이 길면 나누어 조회하며 각 묶음의 결과를 보존한다', async () => {
  const ids = Array.from({ length: 101 }, (_, index) => `tx-${index}`);
  const first = { ...receiptRow, transaction_id: ids[0] };
  const last = { ...receiptRow, transaction_id: ids.at(-1) };
  const client = fakeClient([success([first]), success([]), success([last]), success([])]);
  const result = await makeApi(client).listPurchaseReceipts(ids);
  assert.deepEqual(Object.keys(result), [ids[0], ids.at(-1)]);
  const queries = client.calls.filter(({ table }) => table === 'purchase_receipts');
  assert.deepEqual(queries.map(({ operations }) => operations.find(([method]) => method === 'in')[2]), [ids.slice(0, 100), ids.slice(100)]);
});

test('사진 열이 없는 장부는 첫 조회만 다시 하고 이후에도 품목과 사진 수 0을 돌려준다', async () => {
  for (const code of ['42703', '42P01', 'PGRST204', 'PGRST205']) {
    const client = fakeClient([
      { error: { code } }, success([receiptRow]), success([itemRow]), success([receiptRow]), success([itemRow]),
    ]);
    const api = makeApi(client);
    for (let i = 0; i < 2; i++) {
      const receipt = (await api.listPurchaseReceipts(['tx-1']))['tx-1'];
      assert.equal(receipt.photoCount, 0);
      assert.equal(receipt.lines[0].name, itemRow.name);
    }
    const reads = client.calls.filter(({ table }) => table === 'purchase_receipts');
    assert.deepEqual(reads.map(({ operations }) => operations[0][1].includes('photo_count')), [true, false, false]);
    assert.deepEqual(reads[0].operations.slice(1), reads[1].operations.slice(1));
  }
});

test('사진 표가 없으면 빈 결과를 기억하고 다른 오류는 숨기지 않는다', async () => {
  for (const code of ['42703', '42P01', 'PGRST204', 'PGRST205']) {
    const client = fakeClient([{ error: { code } }]);
    const api = makeApi(client);
    assert.deepEqual(await api.listPurchasePhotos(['tx-1']), {});
    assert.deepEqual(await api.listPurchasePhotos(['tx-2']), {});
    assert.equal(client.calls.length, 1);
  }
  const client = fakeClient([{ error: { code: '42501' } }, { error: { message: 'offline' } }, success([])]);
  const api = makeApi(client);
  await assert.rejects(api.listPurchaseReceipts(['tx-1']), /권한/);
  await assert.rejects(api.listPurchasePhotos(['tx-1']), /네트워크/);
  assert.deepEqual(await api.listPurchasePhotos(['tx-1']), {});
  assert.equal(client.calls.length, 3);
});

test('사진은 결제 20건씩 나눠 읽고 base64 글자로 된 값만 줄 번호별 JPEG 주소로 바꾼다', async () => {
  const ids = Array.from({ length: 21 }, (_, i) => `tx-${i}`);
  const client = fakeClient([success([
    { transaction_id: ids[0], line_no: 7, image: '/9j/AA==' },
    { transaction_id: ids[0], line_no: 1, image: '/9j/a+0=' },
    ...['', null, 123, 'a\nb', '/9j/ ', 'data:image/jpeg;base64,AAA=', '<img>', 'x_y-']
      .map((image, i) => ({ transaction_id: ids[1], line_no: i + 1, image })),
  ]), success([{ transaction_id: ids[20], line_no: 3, image: '/9j/BA==' }])]);
  const api = makeApi(client);
  assert.deepEqual(await api.listPurchasePhotos([]), {});
  assert.deepEqual(await api.listPurchasePhotos([...ids, ids[0]]), {
    'tx-0': { 1: 'data:image/jpeg;base64,/9j/a+0=', 7: 'data:image/jpeg;base64,/9j/AA==' },
    'tx-20': { 3: 'data:image/jpeg;base64,/9j/BA==' },
  });
  assert.ok(client.calls.every(({ table }) => table === 'purchase_photos'));
  assert.deepEqual(client.calls.map(({ operations }) => operations[1]), [
    ['in', 'transaction_id', ids.slice(0, 20)], ['in', 'transaction_id', ids.slice(20)],
  ]);
});

test('한 묶음의 사진이 응답 한도를 넘으면 다음 페이지까지 읽는다', async () => {
  const ids = ['a', 'b', 'c'];
  const photos = ids.flatMap((id) => Array.from({ length: 200 }, (_, i) => ({
    transaction_id: id, line_no: i + 1, image: '/9j/AA==',
  })));
  const client = fakeClient([success(photos.slice(0, 500)), success(photos.slice(500))]);
  const result = await makeApi(client).listPurchasePhotos(ids);
  assert.deepEqual(ids.map((id) => Object.keys(result[id]).length), [200, 200, 200]);
  assert.deepEqual(client.calls.map(({ operations }) => operations.at(-1)), [['range', 0, 499], ['range', 500, 999]]);
});

test('품목 지우기는 영수증 dismissed_at만 현재 시각으로 바꾸고 삭제하지 않는다', async () => {
  const client = fakeClient([success({ transaction_id: 'tx-1' })]);
  const before = Date.now();
  await makeApi(client).dismissPurchaseReceipt('tx-1');
  const call = client.calls[0];
  assert.equal(call.table, 'purchase_receipts');
  assert.equal(call.operations[0][0], 'update');
  const value = call.operations[0][1];
  assert.deepEqual(Object.keys(value), ['dismissed_at']);
  assert.ok(Date.parse(value.dismissed_at) >= before && Date.parse(value.dismissed_at) <= Date.now());
  assert.deepEqual(call.operations.slice(1), [['eq', 'transaction_id', 'tx-1'], ['select', 'transaction_id'], ['single']]);
});

test('영수증·품목 조회와 숨김 실패를 빈 결과나 성공으로 숨기지 않는다', async () => {
  const failure = { data: null, error: { code: 'PGRST116' } };
  await assert.rejects(makeApi(fakeClient([failure])).listPurchaseReceipts(['tx-1']), /불러오지 못했습니다/);
  await assert.rejects(makeApi(fakeClient([success([receiptRow]), failure])).listPurchaseReceipts(['tx-1']), /불러오지 못했습니다/);
  await assert.rejects(makeApi(fakeClient([failure])).dismissPurchaseReceipt('tx-1'), /지우지 못했습니다/);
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

test('거래·송금·품목 실시간 변경과 재연결은 새로 읽기를 요청하고 구독을 해제한다', () => {
  const eventCallbacks = {};
  let statusCallback;
  let removed = 0;
  let changed = 0;
  const channel = {
    on(type, filter, callback) {
      assert.equal(type, 'postgres_changes');
      assert.ok(['transactions', 'transfers', 'purchase_receipts'].includes(filter.table));
      assert.deepEqual(filter, { event: '*', schema: 'public', table: filter.table });
      eventCallbacks[filter.table] = callback;
      return this;
    },
    subscribe(callback) { statusCallback = callback; return this; },
  };
  const api = makeApi({ channel: () => channel, removeChannel(value) { assert.equal(value, channel); removed += 1; } });
  const stop = api.subscribe(() => { changed += 1; });
  eventCallbacks.transactions();
  eventCallbacks.transfers();
  eventCallbacks.purchase_receipts();
  statusCallback('SUBSCRIBED');
  assert.equal(changed, 4);
  stop(); stop();
  assert.equal(removed, 1);
});

test('RLS나 삭제된 행으로 변경 대상이 없으면 성공으로 숨기지 않는다', async () => {
  const api = makeApi(fakeClient([{ data: null, error: { code: 'PGRST116' } }]));
  await assert.rejects(api.deleteTransaction('gone'), /삭제하지 못했습니다/);
});
