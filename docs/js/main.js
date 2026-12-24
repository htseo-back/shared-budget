import { SUPABASE_URL, SUPABASE_KEY } from './config.js';
import { periodFor, summarize, todayInSeoul } from './budget.js';
import { createApi } from './api.js';
import { createUI } from './ui.js';

const MAX_INT = 2147483647;

function userError(error) {
  return error instanceof Error && /[가-힣]/.test(error.message)
    ? error
    : new Error('처리하지 못했습니다. 잠시 후 다시 시도해 주세요.', { cause: error });
}

function requireInteger(value, minimum, maximum, message) {
  if (!Number.isInteger(value) || value < minimum || value > maximum) throw new Error(message);
}

function requireId(id) {
  if (typeof id !== 'string' || !id.trim()) throw new Error('내역을 선택한 뒤 다시 시도해 주세요.');
}

function pendingReviewFor(devices) {
  let total = null;
  for (const { kind, revoked, status } of devices) {
    const count = status?.pending_review;
    if (kind === 'card' && !revoked && Number.isInteger(count) && count >= 0 && count <= 999) {
      total = (total ?? 0) + count;
    }
  }
  return total;
}

// 의존성을 주입할 수 있어 화면 파일이나 네트워크 없이도 기능 흐름을 시험할 수 있습니다.
export function createApp({
  document: appDocument = globalThis.document,
  userAgent = globalThis.navigator?.userAgent ?? '',
  phoneTarget = globalThis,
  root,
  uiFactory = createUI,
  apiFactory = createApi,
  config = { url: SUPABASE_URL, key: SUPABASE_KEY },
  today = todayInSeoul,
} = {}) {
  let api;
  let ui;
  let started = false;
  let disposed = false;
  let offset = 0;
  let activeUserId = null;
  let members = [];
  let lastView = null;
  let unsubscribeAuth;
  let unsubscribeRealtime;
  let realtimeUserId = null;
  let authTimer;
  let revision = 0;
  let reloadPromise;
  const photoCache = new Map();

  function stopRealtime() {
    // 로그아웃, 계정 전환, 명단에서 빠진 경우에는 사진과 진행 중인 요청도 잊습니다.
    photoCache.clear();
    unsubscribeRealtime?.();
    unsubscribeRealtime = undefined;
    realtimeUserId = null;
  }

  function report(error) {
    if (disposed) return;
    const message = userError(error).message;
    if (lastView) ui.toast(message, 'error');
    else ui.showLogin({ error: message });
  }

  function refreshInBackground() {
    if (!disposed) refresh().catch(report);
  }

  function connectRealtime(userId) {
    if (realtimeUserId === userId) return;
    stopRealtime();
    realtimeUserId = userId;
    unsubscribeRealtime = api.subscribe((error) => {
      if (disposed || realtimeUserId !== userId) return;
      if (error) ui.toast(userError(error).message, 'error');
      else refreshInBackground();
    });
  }

  function receiptsWithPhotos(receipts) {
    const result = {};
    for (const [id, receipt] of Object.entries(receipts)) {
      const photos = photoCache.get(id)?.photos;
      const lines = receipt.lines.map((line) => ({ ...line, photo: photos?.[line.lineNo] ?? null }));
      result[id] = { ...receipt, lines };
    }
    return result;
  }

  async function loadPhotos(receipts, isLatest) {
    const ids = Object.keys(receipts).filter((id) => receipts[id].photoCount > 0 && !photoCache.get(id)?.photos);
    if (!ids.length) return;
    // 사진이 오기 전에 실시간 갱신이 겹쳐도 같은 결제는 한 번만 읽습니다.
    const missing = ids.filter((id) => !photoCache.has(id));
    if (missing.length) {
      const request = Promise.resolve().then(() => api.listPurchasePhotos(missing));
      for (const id of missing) photoCache.set(id, { count: receipts[id].photoCount, request });
    }
    const results = await Promise.allSettled(ids.map((id) => photoCache.get(id).request));
    if (!isLatest()) return;
    let changed = false;
    for (const [index, result] of results.entries()) {
      const id = ids[index];
      if (result.status === 'rejected') {
        photoCache.delete(id); // 품목은 그대로 두고 다음 갱신 때 다시 시도합니다.
        continue;
      }
      const photos = result.value?.[id] ?? {};
      photoCache.set(id, { count: receipts[id].photoCount, photos });
      if (Object.keys(photos).length) changed = true;
    }
    if (changed) {
      lastView = { ...lastView, receipts: receiptsWithPhotos(receipts) };
      ui.render(lastView);
    }
  }

  async function readView(ticket) {
    const isLatest = () => ticket === revision && !disposed;
    const session = await api.getSession();
    if (!isLatest()) return;
    const userId = session?.user?.id ?? null;
    if (userId !== activeUserId) {
      stopRealtime();
      activeUserId = userId;
      lastView = null;
      members = [];
      offset = 0;
    }
    if (!userId) {
      ui.showLogin();
      return;
    }
    const allowed = await api.isMember(userId);
    if (!isLatest()) return;
    if (!allowed) {
      stopRealtime();
      members = [];
      lastView = null;
      ui.showNotMember({ email: session.user.email ?? '' });
      return;
    }
    connectRealtime(userId);
    const [nextMembers, settings, devices] = await Promise.all([
      api.getMembers(), api.getSettings(), api.listDevices(),
    ]);
    if (!isLatest()) return;
    const me = nextMembers.find(({ id }) => id === userId);
    if (!me) {
      stopRealtime();
      members = [];
      lastView = null;
      ui.showNotMember({ email: session.user.email ?? '' });
      return;
    }
    const period = periodFor(today(), settings.monthStartDay, offset);
    const range = { start: period.start, end: period.end };
    const [transactions, transfers] = await Promise.all([
      api.listTransactions(range), api.listTransfers(range),
    ]);
    if (!isLatest()) return;
    let receipts = {};
    let receiptError;
    const receiptIds = transactions.filter(({ amount }) => amount > 0).map(({ id }) => id);
    if (receiptIds.length) {
      try { receipts = await api.listPurchaseReceipts(receiptIds) ?? {}; }
      catch (error) { receiptError = error; }
    }
    if (!isLatest()) return;
    members = nextMembers;
    // 이미 받은 사진은 달을 오가도 쓰지만 이전 기간에 시작한 요청은 이어받지 않습니다.
    const periodChanged = lastView?.period.start !== period.start;
    for (const [id, cached] of photoCache) {
      const receipt = receipts[id];
      if ((cached.request && (periodChanged || !receipt)) || (receipt && receipt.photoCount !== cached.count)) {
        photoCache.delete(id);
      }
    }
    lastView = {
      me, members, period, summary: summarize(transactions, settings, members, period, transfers),
      transactions, transfers, settings, devices, receipts: receiptsWithPhotos(receipts), pendingReview: pendingReviewFor(devices),
    };
    ui.render(lastView);
    if (receiptError) ui.toast(userError(receiptError).message, 'error');
    void loadPhotos(receipts, isLatest);
  }

  function refresh() {
    if (disposed || !api) return Promise.resolve();
    revision += 1;
    if (!reloadPromise) {
      // 같은 이벤트 묶음은 한 번만 읽고, 읽는 중 변경이 오면 마지막 상태를 한 번 더 읽습니다.
      // 이전 기간/세션의 늦은 응답은 화면에 그리지 않습니다.
      reloadPromise = Promise.resolve().then(async () => {
        let ticket;
        do {
          ticket = revision;
          try {
            await readView(ticket);
          } catch (error) {
            if (ticket === revision && !disposed) throw error;
          }
        } while (ticket !== revision && !disposed);
      }).finally(() => { reloadPromise = undefined; });
    }
    return reloadPromise;
  }

  function requireApi() {
    if (!api || disposed) throw new Error('먼저 Supabase 연결 설정을 확인해 주세요.');
  }

  function requireMember() {
    requireApi();
    if (!members.some(({ id }) => id === activeUserId)) {
      throw new Error('공동생활비 명단에 등록된 계정으로 로그인해 주세요.');
    }
  }

  function transactionInput(value) {
    const { amount, merchant, category, payerId, paidOn } = value;
    requireInteger(amount, -MAX_INT - 1, MAX_INT, '금액은 원 단위 정수로 입력해 주세요.');
    if (amount === 0) throw new Error('금액은 0원이 될 수 없습니다.');
    if (!['grocery', 'other'].includes(category)) throw new Error('장보기 또는 그 밖의 생활비를 선택해 주세요.');
    periodFor(paidOn, 1); // 형식뿐 아니라 윤년과 실제로 존재하는 날짜도 확인합니다.
    if (!members.some(({ id }) => id === payerId)) throw new Error('명단에 있는 결제자를 선택해 주세요.');
    if (typeof merchant !== 'string' || Array.from(merchant.trim()).length > 100) {
      throw new Error('사용처는 100자 이내로 입력해 주세요.');
    }
    return { amount, merchant: merchant.trim(), category, payerId, paidOn };
  }

  async function refreshAfterChange() {
    try { await refresh(); } catch (error) {
      // 저장 성공 뒤 조회 실패를 저장 실패로 오해해 거래를 중복 입력하지 않도록 합니다.
      if (!disposed) ui.toast(`변경은 저장했지만 화면을 다시 읽지 못했습니다. ${userError(error).message}`, 'error');
    }
  }

  function transferInput(value) {
    const { amount, fromMemberId, toMemberId, sentOn, memo = '' } = value ?? {};
    requireInteger(amount, 1, MAX_INT, '금액을 1원 이상 정수로 넣어 주세요.');
    if (!members.some(({ id }) => id === fromMemberId)) throw new Error('명단에 있는 보낸 사람을 선택해 주세요.');
    if (!members.some(({ id }) => id === toMemberId)) throw new Error('명단에 있는 받는 사람을 선택해 주세요.');
    if (fromMemberId === toMemberId) throw new Error('보낸 사람과 받는 사람이 같아요.');
    try { periodFor(sentOn, 1); } catch { throw new Error('날짜를 확인해 주세요.'); }
    if (typeof memo !== 'string' || Array.from(memo.trim()).length > 100) {
      throw new Error('메모는 100자 이내로 입력해 주세요.');
    }
    return { amount, fromMemberId, toMemberId, sentOn, memo: memo.trim() };
  }

  const operations = {
    async signIn({ email, password }) {
      requireApi();
      if (typeof email !== 'string' || !/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email.trim())) {
        throw new Error('올바른 이메일 주소를 입력해 주세요.');
      }
      if (typeof password !== 'string' || !password) throw new Error('비밀번호를 입력해 주세요.');
      await api.signIn(email.trim(), password);
      offset = 0;
      await refresh();
    },
    async signOut() {
      requireApi();
      await api.signOut();
      stopRealtime();
      members = [];
      lastView = null;
      offset = 0;
      await refresh();
    },
    async addTransaction(value) {
      requireMember();
      await api.addTransaction(transactionInput(value));
      await refreshAfterChange();
    },
    async updateTransaction(id, value) {
      requireMember();
      requireId(id);
      await api.updateTransaction(id, transactionInput(value));
      await refreshAfterChange();
    },
    async deleteTransaction(id) {
      requireMember();
      requireId(id);
      await api.deleteTransaction(id);
      await refreshAfterChange();
    },
    async addTransfer(value) {
      requireMember();
      await api.addTransfer(transferInput(value));
      await refreshAfterChange();
    },
    async deleteTransfer(id) {
      requireMember();
      requireId(id);
      await api.deleteTransfer(id);
      await refreshAfterChange();
    },
    async saveSettings({ totalBudget, groceryBudget, monthStartDay }) {
      requireMember();
      requireInteger(totalBudget, 0, MAX_INT, '전체 예산은 0원 이상의 원 단위 정수로 입력해 주세요.');
      requireInteger(groceryBudget, 0, MAX_INT, '장보기 예산은 0원 이상의 원 단위 정수로 입력해 주세요.');
      if (groceryBudget > totalBudget) throw new Error('장보기 예산은 전체 예산을 넘을 수 없습니다.');
      requireInteger(monthStartDay, 1, 28, '예산 시작일은 1일부터 28일 사이여야 합니다.');
      await api.saveSettings({ totalBudget, groceryBudget, monthStartDay });
      await refreshAfterChange();
    },
    async dismissReceipt(transactionId) {
      requireMember();
      requireId(transactionId);
      await api.dismissPurchaseReceipt(transactionId);
      await refreshAfterChange();
    },
    async createDeviceCode({ label, kind = 'card' }) {
      requireMember();
      if (typeof label !== 'string' || !label.trim() || Array.from(label.trim()).length > 100) {
        throw new Error('기기 이름은 1자부터 100자까지 입력해 주세요.');
      }
      if (!['card', 'collector'].includes(kind)) throw new Error('기기 종류를 다시 선택해 주세요.');
      const code = await api.createDevice(label.trim(), kind);
      await refreshAfterChange();
      return code;
    },
    async revokeDevice(id) {
      requireMember();
      requireId(id);
      await api.revokeDevice(id);
      await refreshAfterChange();
    },
    async changeMonth(direction) {
      requireMember();
      if (![-1, 0, 1].includes(direction)) throw new Error('이전, 이번 또는 다음 기간을 선택해 주세요.');
      offset = direction === 0 ? 0 : offset + direction;
      await refresh();
    },
    async refresh() {
      requireApi();
      await refresh();
    },
  };
  const handlers = Object.fromEntries(Object.entries(operations).map(([name, operation]) => [
    name, async (...args) => {
      try { return await operation(...args); } catch (error) { throw userError(error); }
    },
  ]));
  ui = uiFactory(root ?? appDocument?.getElementById('app'), handlers);

  async function createPhoneCode() {
    // 장부를 읽는 중이면 끝까지 기다린다. 이미 로그인한 사람에게 다시 로그인하라고 하지 않기 위해서다.
    let loadError;
    while (reloadPromise) {
      try { await reloadPromise; loadError = undefined; } catch (error) { loadError = error; }
    }
    if (loadError && !lastView && !disposed) throw loadError;
    const userId = activeUserId;
    const signedIn = () => !disposed && userId && lastView?.me.id === userId;
    if (!signedIn()) throw new Error('login');
    const code = await operations.createDeviceCode({ label: '공동생활비 앱 (갤럭시)', kind: 'card' });
    if (!signedIn()) throw new Error('login');
    return code;
  }

  let phoneRequest;
  const phone = {
    connect() {
      phoneRequest ??= createPhoneCode().finally(() => { phoneRequest = undefined; });
      return phoneRequest;
    },
  };

  function onVisible() {
    if (appDocument.visibilityState === 'visible') refreshInBackground();
  }

  function dispose() {
    if (disposed) return;
    disposed = true;
    revision += 1;
    if (phoneTarget.sharedBudgetPhone === phone) delete phoneTarget.sharedBudgetPhone;
    clearTimeout(authTimer);
    stopRealtime();
    lastView = null;
    unsubscribeAuth?.();
    appDocument?.removeEventListener('visibilitychange', onVisible);
  }

  return {
    handlers,
    async start() {
      if (started || disposed) return;
      started = true;
      if (userAgent.includes('SharedBudgetApp/')) phoneTarget.sharedBudgetPhone = phone;
      if (!config.url?.trim() || !config.key?.trim()) {
        ui.showConfigMissing();
        return;
      }
      ui.showLoading();
      try {
        api = apiFactory({ url: config.url.trim(), key: config.key.trim() });
        unsubscribeAuth = api.onAuthChange((event, session, error) => {
          if (disposed || event === 'INITIAL_SESSION') return;
          if (error) { report(error); return; }
          revision += 1;
          if (event === 'SIGNED_OUT' || (session?.user?.id && session.user.id !== activeUserId)) {
            stopRealtime();
            members = [];
            lastView = null;
          }
          // Supabase의 인증 콜백 안에서는 다른 인증 API를 기다리지 않습니다.
          clearTimeout(authTimer);
          authTimer = setTimeout(refreshInBackground, 0);
        });
        appDocument?.addEventListener('visibilitychange', onVisible);
        await refresh();
      } catch (error) {
        report(error);
      }
    },
    dispose,
    destroy: dispose,
  };
}

if (typeof document !== 'undefined') {
  const app = createApp();
  void app.start();
}
