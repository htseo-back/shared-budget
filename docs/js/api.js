const SUPABASE_MODULE = 'https://cdn.jsdelivr.net/npm/@supabase/supabase-js@2/+esm';
const MEMBER_COLUMNS = 'user_id,display_name,created_at';
const SETTINGS_COLUMNS = 'total_budget,grocery_budget,month_start_day';
const TRANSACTION_COLUMNS = 'id,paid_on,amount,merchant,category,payer_id,source,created_at';
const TRANSFER_COLUMNS = 'id,sent_on,amount,from_member,to_member,memo,created_at';
const DEVICE_COLUMNS = 'id,label,member_id,created_at,last_used_at,revoked_at,kind,status,status_at';
const RECEIPT_COLUMNS = 'transaction_id,source,store_label,purchased_at,items_total,discount_total,delivery_fee,adjust_total,paid_amount,created_at';
const ITEM_COLUMNS = 'transaction_id,line_no,kind,name,unit_price,quantity,amount,applies_to';
const PAGE_SIZE = 500;
const RECEIPT_BATCH_SIZE = 100;
const PHOTO_BATCH_SIZE = 20;
let channelNumber = 0;

function missingPhotoSchema(error) {
  return ['42703', '42P01', 'PGRST204', 'PGRST205'].includes(error.cause?.code);
}

function koreanError(error, fallback) {
  const code = error?.code;
  const message = String(error?.message ?? '');
  let translated = fallback;
  if (code === 'invalid_credentials' || /invalid login credentials/i.test(message)) {
    translated = '이메일 또는 비밀번호가 올바르지 않습니다.';
  } else if (code === 'email_not_confirmed') {
    translated = '이메일 인증을 먼저 완료해 주세요.';
  } else if (/fetch|network|load failed|offline|timed?\s*out/i.test(message) || error?.status === 0) {
    translated = '네트워크 연결을 확인한 뒤 다시 시도해 주세요.';
  } else if (error?.status === 429 || /rate_limit/.test(code ?? '')) {
    translated = '요청이 많습니다. 잠시 후 다시 시도해 주세요.';
  } else if (code === '42501') {
    translated = '이 작업을 수행할 권한이 없습니다. 공동생활비 명단을 확인해 주세요.';
  } else if (code === '23503') {
    translated = '연결된 사용자나 내역을 찾을 수 없습니다. 새로고침해 주세요.';
  } else if (code === '23514' || code === '22003' || code === '22P02') {
    translated = '입력한 금액, 날짜와 분류를 확인해 주세요.';
  } else if (error?.status === 401 || /jwt|refresh_token/.test(code ?? '')) {
    translated = '로그인이 만료되었습니다. 다시 로그인해 주세요.';
  }
  return new Error(translated, { cause: error });
}

const memberFromRow = (row) => ({ id: row.user_id, name: row.display_name });
const settingsFromRow = (row) => ({
  totalBudget: row.total_budget, groceryBudget: row.grocery_budget, monthStartDay: row.month_start_day,
});
const transactionFromRow = (row) => ({
  id: row.id, paidOn: row.paid_on, amount: row.amount, merchant: row.merchant,
  category: row.category, payerId: row.payer_id, source: row.source, createdAt: row.created_at,
});
const transactionToRow = (value) => ({
  amount: value.amount, merchant: value.merchant, category: value.category,
  payer_id: value.payerId, paid_on: value.paidOn,
});
const transferFromRow = (row) => ({
  id: row.id, sentOn: row.sent_on, amount: row.amount, fromMemberId: row.from_member,
  toMemberId: row.to_member, memo: row.memo, createdAt: row.created_at,
});
const transferToRow = (value) => ({
  sent_on: value.sentOn, amount: value.amount, from_member: value.fromMemberId,
  to_member: value.toMemberId, memo: value.memo ?? '',
});
const deviceFromRow = (row) => ({
  id: row.id, label: row.label, memberId: row.member_id, createdAt: row.created_at,
  lastUsedAt: row.last_used_at, revoked: row.revoked_at !== null,
  kind: row.kind, status: row.status, statusAt: row.status_at,
});
const receiptFromRow = (row) => ({
  transactionId: row.transaction_id, source: row.source, storeLabel: row.store_label,
  purchasedAt: row.purchased_at, itemsTotal: row.items_total, discountTotal: row.discount_total,
  deliveryFee: row.delivery_fee, adjustTotal: row.adjust_total, paidAmount: row.paid_amount,
  createdAt: row.created_at, photoCount: row.photo_count ?? 0, lines: [],
});
const itemFromRow = (row) => ({
  lineNo: row.line_no, kind: row.kind, name: row.name, unitPrice: row.unit_price,
  quantity: row.quantity, amount: row.amount, appliesTo: row.applies_to,
});

function connectionCode(url, key, token) {
  const bytes = new TextEncoder().encode(JSON.stringify({ u: url, k: key, t: token }));
  const binary = Array.from(bytes, (byte) => String.fromCharCode(byte)).join('');
  return `SB1.${btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '')}`;
}

export function createApi({ url, key, client }) {
  let resolvedClient = client;
  let clientPromise;
  let hasPhotoCount = true;
  let hasPhotoTable = true;
  function getClient() {
    if (resolvedClient) return Promise.resolve(resolvedClient);
    // 주입한 가짜 클라이언트로 시험할 때는 CDN이나 브라우저 저장소에 접근하지 않습니다.
    if (!clientPromise) {
      clientPromise = import(SUPABASE_MODULE).then(({ createClient }) => {
        resolvedClient = createClient(url, key, {
          auth: {
            storage: globalThis.localStorage,
            persistSession: true,
            autoRefreshToken: true,
            detectSessionInUrl: false,
          },
        });
        return resolvedClient;
      }).catch((error) => {
        clientPromise = undefined;
        throw error;
      });
    }
    return clientPromise;
  }

  async function request(operation, message) {
    try {
      const result = await operation(await getClient());
      if (result.error) throw result.error;
      return result.data;
    } catch (error) {
      throw koreanError(error, message);
    }
  }

  async function readReceiptRows(ids) {
    const read = (columns) => request((c) => c.from('purchase_receipts').select(columns)
      .in('transaction_id', ids).is('dismissed_at', null)
      .order('transaction_id', { ascending: true }).range(0, RECEIPT_BATCH_SIZE - 1), '구매 품목을 불러오지 못했습니다.');
    if (!hasPhotoCount) return read(RECEIPT_COLUMNS);
    try {
      return await read(`${RECEIPT_COLUMNS},photo_count`);
    } catch (error) {
      if (!missingPhotoSchema(error)) throw error;
      // 사진 열이 없는 장부에서는 이 화면이 열린 동안 기존 열만 요청합니다.
      hasPhotoCount = false;
      return read(RECEIPT_COLUMNS);
    }
  }

  // 불러오는 중 해제되어도 뒤늦게 구독을 만들지 않고, 항상 동기 해제 함수를 반환합니다.
  function observe(register, onError) {
    let stopped = false;
    let unsubscribe;
    const attach = (ready) => {
      if (!stopped) unsubscribe = register(ready);
    };
    if (resolvedClient) {
      try { attach(resolvedClient); } catch (error) { onError(error); }
    } else {
      getClient().then(attach).catch((error) => { if (!stopped) onError(error); });
    }
    return () => {
      if (stopped) return;
      stopped = true;
      unsubscribe?.();
    };
  }

  return {
    async getSession() {
      const data = await request((c) => c.auth.getSession(), '로그인 상태를 확인하지 못했습니다. 다시 시도해 주세요.');
      return data.session;
    },
    onAuthChange(onChange) {
      return observe((c) => {
        const { data: { subscription } } = c.auth.onAuthStateChange(onChange);
        return () => subscription.unsubscribe();
      }, (error) => onChange('ERROR', null, koreanError(error, '로그인 상태를 확인하지 못했습니다.')));
    },
    async signIn(email, password) {
      const data = await request((c) => c.auth.signInWithPassword({ email, password }), '로그인하지 못했습니다. 잠시 후 다시 시도해 주세요.');
      return data.session;
    },
    async signOut() {
      await request((c) => c.auth.signOut(), '로그아웃하지 못했습니다. 다시 시도해 주세요.');
    },
    async getMembers() {
      const rows = await request((c) => c.from('members').select(MEMBER_COLUMNS)
        .order('created_at', { ascending: true }).order('user_id', { ascending: true }), '사용자 명단을 불러오지 못했습니다.');
      return rows.map(memberFromRow);
    },
    async isMember(userId) {
      if (!userId) return false;
      const row = await request((c) => c.from('members').select('user_id')
        .eq('user_id', userId).maybeSingle(), '사용자 명단을 확인하지 못했습니다.');
      return row !== null;
    },
    async getSettings() {
      const row = await request((c) => c.from('settings').select(SETTINGS_COLUMNS).eq('id', 1).single(), '예산 설정을 불러오지 못했습니다.');
      return settingsFromRow(row);
    },
    async saveSettings(value) {
      const row = await request((c) => c.from('settings').update({
        total_budget: value.totalBudget, grocery_budget: value.groceryBudget, month_start_day: value.monthStartDay,
      }).eq('id', 1).select(SETTINGS_COLUMNS).single(), '예산 설정을 저장하지 못했습니다.');
      return settingsFromRow(row);
    },
    async listTransactions({ start, end }) {
      const rows = [];
      // Supabase 기본 응답 한도 때문에 한 달 지출이 조용히 누락되지 않게 나눠 읽습니다.
      for (let from = 0; ; from += PAGE_SIZE) {
        const page = await request((c) => c.from('transactions').select(TRANSACTION_COLUMNS)
          .gte('paid_on', start).lte('paid_on', end)
          .order('paid_on', { ascending: false }).order('created_at', { ascending: false })
          .order('id', { ascending: false }).range(from, from + PAGE_SIZE - 1), '거래 내역을 불러오지 못했습니다.');
        rows.push(...page);
        if (page.length < PAGE_SIZE) break;
      }
      return rows.map(transactionFromRow);
    },
    async addTransaction(value) {
      const row = await request((c) => c.from('transactions').insert(transactionToRow(value))
        .select(TRANSACTION_COLUMNS).single(), '거래 내역을 추가하지 못했습니다.');
      return transactionFromRow(row);
    },
    async updateTransaction(id, value) {
      const row = await request((c) => c.from('transactions').update(transactionToRow(value))
        .eq('id', id).select(TRANSACTION_COLUMNS).single(), '거래 내역을 수정하지 못했습니다. 새로고침해 주세요.');
      return transactionFromRow(row);
    },
    async deleteTransaction(id) {
      await request((c) => c.from('transactions').delete().eq('id', id).select('id').single(), '거래 내역을 삭제하지 못했습니다. 새로고침해 주세요.');
    },
    async listTransfers({ start, end }) {
      const rows = [];
      for (let from = 0; ; from += PAGE_SIZE) {
        const page = await request((c) => c.from('transfers').select(TRANSFER_COLUMNS)
          .gte('sent_on', start).lte('sent_on', end)
          .order('sent_on', { ascending: false }).order('created_at', { ascending: false })
          .order('id', { ascending: false }).range(from, from + PAGE_SIZE - 1), '송금 내역을 불러오지 못했습니다.');
        rows.push(...page);
        if (page.length < PAGE_SIZE) break;
      }
      return rows.map(transferFromRow);
    },
    async addTransfer(value) {
      const row = await request((c) => c.from('transfers').insert(transferToRow(value))
        .select(TRANSFER_COLUMNS).single(), '송금 내역을 추가하지 못했습니다.');
      return transferFromRow(row);
    },
    async deleteTransfer(id) {
      await request((c) => c.from('transfers').delete().eq('id', id).select('id').single(), '송금 내역을 삭제하지 못했습니다. 새로고침해 주세요.');
    },
    // { [transactionId]: { transactionId, source, ..., lines: [...] } } 형태로 반환합니다.
    // 지운 영수증과 품목이 없는 결제는 결과에 포함하지 않습니다.
    async listPurchaseReceipts(transactionIds) {
      const ids = [...new Set(transactionIds)];
      const receipts = {};
      // 긴 URL과 응답 한도를 피하고, 품목이 많은 달에도 모든 줄을 읽습니다.
      for (let offset = 0; offset < ids.length; offset += RECEIPT_BATCH_SIZE) {
        const batch = ids.slice(offset, offset + RECEIPT_BATCH_SIZE);
        const rows = await readReceiptRows(batch);
        for (const row of rows) receipts[row.transaction_id] = receiptFromRow(row);
        if (!rows.length) continue;
        const receiptIds = rows.map((row) => row.transaction_id);
        for (let from = 0; ; from += PAGE_SIZE) {
          const lines = await request((c) => c.from('purchase_items').select(ITEM_COLUMNS)
            .in('transaction_id', receiptIds)
            .order('transaction_id', { ascending: true }).order('line_no', { ascending: true })
            .range(from, from + PAGE_SIZE - 1), '구매 품목을 불러오지 못했습니다.');
          for (const line of lines) receipts[line.transaction_id].lines.push(itemFromRow(line));
          if (lines.length < PAGE_SIZE) break;
        }
      }
      return receipts;
    },
    async listPurchasePhotos(transactionIds) {
      if (!hasPhotoTable) return {};
      const ids = [...new Set(transactionIds)];
      const photos = {};
      for (let offset = 0; offset < ids.length; offset += PHOTO_BATCH_SIZE) {
        const batch = ids.slice(offset, offset + PHOTO_BATCH_SIZE);
        for (let from = 0; ; from += PAGE_SIZE) {
          let rows;
          try {
            rows = await request((c) => c.from('purchase_photos').select('transaction_id,line_no,image')
              .in('transaction_id', batch)
              .order('transaction_id', { ascending: true }).order('line_no', { ascending: true })
              .range(from, from + PAGE_SIZE - 1), '상품 사진을 불러오지 못했습니다.');
          } catch (error) {
            if (!missingPhotoSchema(error)) throw error;
            hasPhotoTable = false;
            return {};
          }
          for (const row of rows) {
            if (typeof row.image !== 'string' || !/^[A-Za-z0-9+/]+={0,2}$/.test(row.image)) continue;
            photos[row.transaction_id] ??= {};
            photos[row.transaction_id][row.line_no] = `data:image/jpeg;base64,${row.image}`;
          }
          if (rows.length < PAGE_SIZE) break;
        }
      }
      return photos;
    },
    async dismissPurchaseReceipt(transactionId) {
      await request((c) => c.from('purchase_receipts').update({ dismissed_at: new Date().toISOString() })
        .eq('transaction_id', transactionId).select('transaction_id').single(), '구매 품목을 지우지 못했습니다. 새로고침해 주세요.');
    },
    async listDevices() {
      const rows = await request((c) => c.from('devices').select(DEVICE_COLUMNS)
        .order('created_at', { ascending: true }), '연결된 기기를 불러오지 못했습니다.');
      return rows.map(deviceFromRow);
    },
    async createDevice(label, kind = 'card') {
      const token = await request((c) => c.rpc('create_device', { p_label: label, p_kind: kind }), '기기 연결 코드를 만들지 못했습니다.');
      if (typeof token !== 'string' || !token) throw new Error('기기 연결 코드를 받지 못했습니다. 다시 시도해 주세요.');
      return connectionCode(url, key, token);
    },
    async revokeDevice(id) {
      await request((c) => c.from('devices').update({ revoked_at: new Date().toISOString() })
        .eq('id', id).select('id').single(), '기기 연결을 해제하지 못했습니다. 새로고침해 주세요.');
    },
    subscribe(onChange) {
      return observe((c) => {
        const channel = c.channel(`shared-budget-transactions-${++channelNumber}`)
          .on('postgres_changes', { event: '*', schema: 'public', table: 'transactions' }, () => onChange())
          .on('postgres_changes', { event: '*', schema: 'public', table: 'transfers' }, () => onChange())
          .on('postgres_changes', { event: '*', schema: 'public', table: 'purchase_receipts' }, () => onChange())
          .subscribe((status, error) => {
            if (status === 'CHANNEL_ERROR' || status === 'TIMED_OUT') {
              onChange(koreanError(error, '실시간 연결이 끊겼습니다. 새로고침해 주세요.'));
            } else if (status === 'SUBSCRIBED') {
              // 재연결 중 놓친 내역과 첫 구독 직전 변경도 다시 읽습니다.
              onChange();
            }
          });
        return () => { Promise.resolve(c.removeChannel(channel)).catch(() => {}); };
      }, (error) => onChange(koreanError(error, '실시간 연결을 시작하지 못했습니다.')));
    },
  };
}
