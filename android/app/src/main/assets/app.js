'use strict';
// 공동생활비 앱 안 화면: 결제 나누기(#payments), 설정(#settings), 규칙(#rules). 약속은 notes/ANDROID.md 1·5장

const MODE = {
  rules: ['함께 쓰는 카드', '결제마다 규칙으로 공동인지 개인인지 나눠요'],
  personal: ['개인 카드', '개인으로 둬요. 배달만 저녁에 물어봐요'],
};
const RULE = {
  personal_card: '개인 카드', personal_card_delivery: '개인 카드로 낸 배달', grocery: '장보기', wow_membership: '와우 멤버십',
  solo: '늘 혼자 쓰는 곳', delivery: '배달앱', memory: '기억한 가게', online: '온라인 쇼핑', work: '근무 중 결제',
  cvs_small: '편의점 1만원 미만', unknown: '처음 보는 가게', cancel_follow: '원래 결제를 따른 취소', user: '내가 고름',
};
const WHY = {
  online: '온라인 쇼핑은 무엇을 샀는지 몰라서 늘 물어봐요.',
  unknown: '처음 보는 가게예요.',
  personal_card_delivery: '개인 카드로 낸 배달이에요. 함께 먹었으면 공동으로 골라 주세요.',
  cancel_follow: '취소된 결제예요. 원래 결제와 같게 골라 주세요.',
};
// 가게를 기억하면 다음부터 달라지는 결제만. 장보기·배달 같은 규칙은 기억보다 먼저 보고, 온라인 쇼핑은 같은 이름으로 여러 가게가 온다
const CAN_REMEMBER = new Set(['unknown', 'work', 'cvs_small', 'memory']);
const ORDER = [
  ['등록하지 않은 카드', '보지 않음'], ['개인 카드', '개인. 배달만 물어봄'], ['장보기 가게', '공동'], ['쿠팡 와우 멤버십', '공동'],
  ['늘 혼자 쓰는 곳', '개인'], ['배달앱', '공동'], ['기억한 가게', '기억대로'], ['온라인 쇼핑', '물어봄'],
  ['근무 중 매장 결제', '개인'], ['편의점 1만원 미만', '개인'], ['나머지', '물어봄'],
];

const app = document.getElementById('app');
const toastBox = document.getElementById('toast');
const state = { status: {}, cards: { items: [], unknown: [] }, payments: [], rules: {}, sources: [], front: null, pick: null, view: 'shared', allChosen: false, busy: '' };

// ---------- 도우미 ----------

function h(tag, attrs, ...kids) {
  const el = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs || {})) {
    if (v == null || v === false) continue;
    if (k.startsWith('on')) el.addEventListener(k.slice(2), v);
    else if (k === 'class') el.className = v;
    else if (k in el && typeof v !== 'string') el[k] = v;
    else el.setAttribute(k, v === true ? '' : v);
  }
  el.append(...kids.flat(Infinity).filter(x => x != null && x !== false));
  return el;
}

const nf = new Intl.NumberFormat('ko-KR');
const won = n => `${nf.format(n || 0)}원`;
const route = () => (location.hash || '#payments').slice(1);

function when(s) {
  const m = /(\d{4})-(\d{2})-(\d{2})(?:[T ](\d{2}):(\d{2}))?/.exec(s || '');
  return m ? `${+m[2]}월 ${+m[3]}일${m[4] ? ` ${m[4]}:${m[5]}` : ''}` : '';
}

function api(method, path, body) {
  const res = JSON.parse(window.PhoneApp.request(method, path, body === undefined ? '' : JSON.stringify(body)));
  if (res.status >= 400) throw new Error(res.body?.error || '하지 못했어요. 다시 눌러 주세요.');
  return res.body;
}
const act = name => window.PhoneApp.action(name);

let toastTimer;
function toast(text, { error = false, button, onclick } = {}) {
  clearTimeout(toastTimer);
  toastBox.className = `toast${error ? ' is-error' : ''}`;
  toastBox.replaceChildren(h('span', {}, text));
  // 창이 떠 있으면 그 안에 넣어야 창 뒤에 가려지지 않는다
  (document.querySelector('dialog[open]') || document.body).append(toastBox);
  if (button) toastBox.append(h('button', { type: 'button', onclick: () => { toastBox.hidden = true; onclick(); } }, button));
  toastBox.hidden = false;
  toastTimer = setTimeout(() => { toastBox.hidden = true; }, error || button ? 6000 : 3000);
}

// 하나가 실패해도 화면이 멈추지 않게 감싼다. 성공하면 다시 읽어 그린다
function run(fn, done) {
  try {
    const out = fn();
    refresh();
    if (typeof done === 'string') toast(done);
    return out ?? true;
  } catch (e) {
    toast(e.message, { error: true });
    return null;
  }
}

const openSheets = [];
const closeSheets = () => { while (openSheets.length) openSheets.at(-1)(); };

function sheet(title, build, onClose) {
  const box = h('dialog', { 'aria-label': title });
  let closed = false;
  const close = () => {
    if (closed) return;
    closed = true;
    openSheets.splice(openSheets.indexOf(close), 1);
    if (box.contains(toastBox)) document.body.append(toastBox);
    if (box.open) box.close();
    box.remove();
    onClose?.();
  };
  openSheets.push(close);
  box.append(h('h2', {}, title), ...[build(close)].flat(Infinity).filter(Boolean));
  box.addEventListener('close', close); // 뒤로 가기로 닫을 때
  box.addEventListener('click', ev => { if (ev.target === box) close(); });
  document.body.append(box);
  box.showModal();
}

function confirmSheet(title, text, yes, onYes) {
  sheet(title, close => [
    h('p', { class: 'hint' }, text),
    h('div', { class: 'btns' },
      h('button', { class: 'btn danger', type: 'button', onclick: () => { close(); onYes(); } }, yes),
      h('button', { class: 'btn', type: 'button', onclick: close }, '그대로 두기')),
  ]);
}

const field = (label, input, help) => h('label', { class: 'field' }, h('span', {}, label), input, help ? h('small', {}, help) : null);
const block = (title, ...kids) => h('section', { class: 'block' }, h('h2', {}, title), kids);

// ---------- 결제 나누기 ----------

function decide(item, share, remember) {
  if (run(() => api('PUT', `/api/payments/${item.id}`, { share, remember })) === null) return false;
  state.pick = null;
  const said = share === 'shared' ? '공동으로 정했어요' : '개인으로 정했어요';
  toast(remember ? `${said}. 이 가게는 다음에도 같게 정해요` : said, { button: '되돌리기', onclick: () => undo(item) });
  return true;
}

// 고르기 전으로. 이 결제 때문에 기억한 가게도 함께 잊어야 같은 결과로 다시 정해지지 않는다
const undo = item => run(() => { api('POST', '/api/payments/undo', { id: item.id, forget: true }); }, '고르기 전으로 되돌렸어요');

// 알림에 가게 이름이 없으면 '카드 결제'로 온다. 가게 이름이 아니라서 기억하지 않는다
const shop = item => (item.merchant === '카드 결제' ? '' : item.merchant || '');
const canRemember = item => CAN_REMEMBER.has(item.rule) && !item.cancel && !!shop(item);

// 고르기와 정하기를 나눈다. 누르기만 해서는 아무것도 바뀌지 않고, 아래 버튼을 눌러야 정해진다
function chooser(item, now, done) {
  if (state.pick?.id !== item.id) state.pick = { id: item.id, share: now || '', remember: item.rule === 'memory' };
  const pick = state.pick;
  const option = (share, title, text) => h('label', { class: `mode is-${share}` },
    h('input', { type: 'radio', name: `share-${item.id}`, value: share, checked: pick.share === share, onchange: () => { pick.share = share; draw(); } }),
    h('span', {}, h('b', {}, title), h('small', {}, text)));
  const box = h('input', { type: 'checkbox', checked: pick.remember, onchange: () => { pick.remember = box.checked; } });
  const next = h('span', {});
  const keep = h('label', { class: 'check' }, box, next);
  const go = h('button', { class: 'btn primary wide', type: 'button', onclick: () => {
    if (decide(item, pick.share, canRemember(item) && pick.remember)) done?.();
  } });
  const draw = () => {
    const word = pick.share === 'shared' ? '공동' : '개인';
    keep.hidden = !pick.share || !canRemember(item);
    next.textContent = `이 가게는 다음에도 ${word}으로`;
    go.disabled = !pick.share || pick.share === now;
    go.textContent = !pick.share ? '위에서 먼저 골라 주세요' : pick.share === now ? `지금 ${word}이에요` : `${word}으로 정하기`;
  };
  draw();
  return h('div', { class: 'chooser' },
    h('fieldset', { class: 'modes' }, h('legend', {}, '공동생활비로 쓴 돈인가요?'),
      option('shared', '공동', '장부에 넣어요. 남은 공동생활비에서 빠져요'), option('personal', '개인', '이 폰에만 남고 장부에는 안 가요')),
    keep, go);
}

function ticket(item, moved) {
  return h('section', { class: `ticket${moved ? ' is-next' : ''}`, 'aria-label': '정할 결제' },
    h('div', { class: 'ticket-body' },
      h('p', { class: 'ticket-amount' }, nf.format(item.amount), h('small', {}, item.cancel ? '원 취소' : '원')),
      h('p', { class: 'ticket-shop' }, shop(item) || '가게 이름이 없는 결제'),
      h('p', { class: 'ticket-meta' }, [when(item.paid_at), item.card_name].filter(Boolean).join(', ')),
      WHY[item.rule] ? h('p', { class: 'ticket-why' }, WHY[item.rule]) : null,
      chooser(item, '')));
}

function changeSheet(item) {
  state.pick = null;
  sheet(shop(item) || '가게 이름이 없는 결제', close => [
    h('p', { class: 'hint' }, [`${item.cancel ? '취소 ' : ''}${won(item.amount)}`, when(item.paid_at), item.card_name].filter(Boolean).join(', ')),
    h('p', { class: 'hint' }, item.by === 'user' ? '내가 고른 결제예요.' : `규칙이 정했어요: ${RULE[item.rule] || '기본 규칙'}.`),
    chooser(item, item.share, close),
    item.by === 'user' ? h('button', { class: 'link', type: 'button', onclick: () => { close(); undo(item); } }, '고르기 전으로 되돌리기') : null,
  ], () => { state.pick = null; });
}

// 잘못 눌러 정한 것을 찾아 되돌리는 곳. 날짜와 상관없이 내가 고른 결제를 모두 보여 준다
function chosenBlock() {
  const count = state.status.chosen_count || 0;
  const shops = state.status.memory_count || 0;
  if (!count) return null;
  const rows = state.payments.filter(p => p.by === 'user');
  const shown = state.allChosen ? rows : rows.slice(0, 4);
  const reset = () => confirmSheet('내가 고른 것 모두 되돌리기',
    `내가 고른 결제 ${nf.format(count)}건${shops ? `과 기억한 가게 ${nf.format(shops)}곳` : ''}을 지우고, 규칙이 처음 나눈 상태로 돌아가요. 내가 공동으로 넣었던 결제는 장부에서도 빠져요. 카드와 결제 기록은 그대로예요.`,
    '모두 되돌리기', () => {
      const out = run(() => api('POST', '/api/payments/reset'));
      if (out) toast(`${nf.format(out.payments)}건을 고르기 전으로 되돌렸어요`);
    });
  return h('section', { class: 'block' },
    h('div', { class: 'block-head' }, h('h2', {}, `내가 고른 결제 ${nf.format(count)}건`), h('button', { class: 'btn small danger', type: 'button', onclick: reset }, '모두 되돌리기')),
    h('ul', { class: 'rows' }, shown.map(p => payRow(p, p.share === 'shared' ? '공동' : '개인',
      h('button', { class: 'btn small', type: 'button', 'aria-label': `${shop(p) || '이 결제'} 되돌리기`, onclick: () => undo(p) }, '되돌리기')))),
    rows.length > 4 ? h('button', { class: 'link', type: 'button', onclick: () => { state.allChosen = !state.allChosen; render(); } }, state.allChosen ? '접기' : `나머지 ${rows.length - 4}건 보기`) : null);
}

function payRow(item, meta, button) {
  return h('li', { class: 'row' },
    h('div', { class: 'row-main' },
      h('p', { class: 'row-name' }, shop(item) || '가게 이름이 없는 결제'),
      h('p', { class: 'row-meta' }, [when(item.paid_at), meta].filter(Boolean).join(', '))),
    h('div', { class: 'row-side' }, h('span', { class: 'row-amount' }, `${item.cancel ? '취소 ' : ''}${won(item.amount)}`), button));
}

let lastFront = null;
function viewPayments() {
  const st = state.status;
  const review = state.payments.filter(p => p.share === 'review');
  const held = state.payments.filter(p => p.share === 'held');
  const front = review.find(p => p.id === state.front) || review[0];
  const moved = front && lastFront !== null && lastFront !== front.id;
  lastFront = front ? front.id : null;

  // 이미 정한 결제는 최근 7일만. 정할 결제는 오래돼도 모두 보인다
  const from = new Date(Date.now() + 9 * 3600e3 - 6 * 86400e3).toISOString().slice(0, 10);
  const recent = state.payments.filter(p => p.share === state.view && (p.paid_at || '').slice(0, 10) >= from);

  const top = h('header', { class: 'top' },
    h('h1', {}, review.length ? `정할 결제 ${review.length}건` : '정할 결제가 없어요'),
    h('p', {}, !st.setup_done ? '아직 처음 설정이 끝나지 않았어요. 아래 설정 탭에서 이어서 해 주세요.'
      : review.length ? '고른 뒤 정하기를 눌러야 바뀌어요.' : '못 정한 결제가 생기면 저녁 9시에 알려 드려요.'));

  const rest = review.filter(p => p !== front);
  const queue = rest.length ? h('ul', { class: 'queue', 'aria-label': '다음 결제' }, rest.map(p => h('li', {},
    h('button', { type: 'button', onclick: () => { state.front = p.id; render(); scrollTo(0, 0); } },
      h('span', {}, shop(p) || '가게 이름이 없는 결제'), h('b', {}, won(p.amount)))))) : null;

  const waiting = held.length ? h('section', { class: 'block' },
    h('div', { class: 'block-head' }, h('h2', {}, `저녁 9시에 정할 결제 ${held.length}건`),
      h('button', { class: 'btn small', type: 'button', onclick: () => run(() => api('POST', '/api/evening'), '지금 정리했어요') }, '지금 정하기')),
    h('p', { class: 'hint' }, '그날 근무 시간에 낸 결제면 개인으로 두고, 아니면 물어봐요.'),
    h('ul', { class: 'rows' }, held.map(p => payRow(p, p.card_name)))) : null;

  const tab = (key, label) => h('button', { type: 'button', 'aria-pressed': String(state.view === key), onclick: () => { state.view = key; render(); } }, label);
  const decided = h('section', { class: 'block' },
    h('div', { class: 'block-head' }, h('h2', {}, '최근 7일에 정한 결제'), h('button', { class: 'link', type: 'button', onclick: () => { location.hash = '#rules'; } }, '규칙 보기')),
    h('div', { class: 'tabs' }, tab('shared', '장부에 넣은 것'), tab('personal', '개인으로 둔 것')),
    recent.length
      ? h('ul', { class: 'rows' }, recent.map(p => payRow(p,
        [RULE[p.rule], p.share === 'shared' ? (p.sent ? '장부에 있음' : '보내는 중') : null].filter(Boolean).join(', '),
        h('button', { class: 'btn small', type: 'button', 'aria-label': `${shop(p) || '이 결제'} 바꾸기`, onclick: () => changeSheet(p) }, '바꾸기'))))
      : h('p', { class: 'empty' }, state.view === 'shared' ? '최근 7일에 장부로 보낸 결제가 없어요.' : '최근 7일에 개인으로 둔 결제가 없어요.'));

  return [top, front ? ticket(front, moved) : null, queue, h('div', { class: 'sheet' }, waiting, chosenBlock(), decided)];
}

// ---------- 카드 ----------

function cardSheet(card, seed) {
  const now = card || seed || {};
  sheet(card ? '카드 고치기' : '카드 더하기', close => {
    const name = h('input', { class: 'input', maxlength: '40', autocomplete: 'off', placeholder: '예: 신한 생활비 카드', value: now.name || '' });
    const issuer = h('input', { class: 'input', maxlength: '60', autocomplete: 'off', placeholder: '예: 신한', value: now.keywords || now.issuer || '' });
    const last4 = h('input', { class: 'input', inputmode: 'numeric', maxlength: '4', autocomplete: 'off', placeholder: '1234', value: now.last4 || '' });
    const modes = Object.entries(MODE).map(([key, [title, text]]) => {
      const radio = h('input', { type: 'radio', name: 'mode', value: key, checked: (now.mode || 'rules') === key });
      return h('label', { class: 'mode' }, radio, h('span', {}, h('b', {}, title), h('small', {}, text)));
    });
    const form = h('form', { class: 'form' },
      field('카드 이름', name),
      field('카드사', issuer, '결제 알림에 나오는 이름이에요. 여러 개면 쉼표로 나눠요.'),
      field('카드 번호 끝 4자리', last4, '같은 카드사 카드가 여러 장이면 이 숫자로 구별해요.'),
      h('fieldset', { class: 'modes' }, h('legend', {}, '이 카드로 낸 결제는'), modes),
      h('div', { class: 'btns' },
        h('button', { class: 'btn primary', type: 'submit' }, card ? '저장' : '카드 더하기'),
        card ? h('button', { class: 'btn danger', type: 'button', onclick: () => { close(); removeCard(card); } }, '카드 지우기') : null));
    form.addEventListener('submit', ev => {
      ev.preventDefault();
      const body = { name: name.value.trim(), keywords: issuer.value.trim(), last4: last4.value.trim(), mode: form.elements.mode.value };
      const ok = run(() => { api(card ? 'PUT' : 'POST', card ? `/api/cards/${card.id}` : '/api/cards', body); }, card ? '카드를 저장했어요' : '카드를 더했어요');
      if (ok) close();
    });
    return form;
  });
}

function removeCard(card) {
  confirmSheet(`${card.name} 지우기`, `이 카드로 읽은 결제 ${card.count || 0}건도 앱에서 지워요. 장부에 보낸 공동 결제는 장부에서도 빠져요.`, '카드 지우기',
    () => run(() => { api('DELETE', `/api/cards/${card.id}`); }, '카드를 지웠어요'));
}

function cardsBlock() {
  const { items, unknown } = state.cards;
  return h('section', { class: 'block' },
    h('div', { class: 'block-head' }, h('h2', {}, '나눌 카드'), h('button', { class: 'btn small', type: 'button', onclick: () => cardSheet() }, '카드 더하기')),
    h('p', { class: 'hint' }, '여기 넣은 카드의 결제만 읽어요. 다른 카드와 통장은 저장하지 않아요.'),
    items.length ? h('ul', { class: 'rows' }, items.map(c => h('li', {}, h('button', { class: 'row row-tap', type: 'button', onclick: () => cardSheet(c) },
      h('span', { class: 'row-main' }, h('span', { class: 'row-name' }, c.name), h('br'),
        h('span', { class: 'row-meta' }, [c.last4 ? `끝자리 ${c.last4}` : '끝자리 없음', MODE[c.mode]?.[0], c.count ? `결제 ${nf.format(c.count)}건` : '아직 읽은 결제 없음'].filter(Boolean).join(', '))),
      h('span', { class: 'row-meta' }, '고치기')))))
      : h('p', { class: 'empty' }, '아직 카드가 없어요.'),
    unknown.length ? [
      h('p', { class: 'hint', style: 'margin-top:14px' }, '알림은 왔지만 등록하지 않은 카드예요. 결제 내용은 저장하지 않았어요.'),
      h('ul', { class: 'rows' }, unknown.map(u => h('li', { class: 'row' },
        h('div', { class: 'row-main' }, h('p', { class: 'row-name' }, `${u.issuer || '카드'}${u.last4 ? ` 끝자리 ${u.last4}` : ''}`),
          h('p', { class: 'row-meta' }, `결제 ${nf.format(u.count)}건, 마지막 ${when(u.last_seen)}`)),
        h('div', { class: 'row-side' },
          h('button', { class: 'btn small', type: 'button', onclick: () => cardSheet(null, { issuer: u.issuer, last4: u.last4 }) }, '더하기'),
          h('button', { class: 'link', type: 'button', onclick: () => run(() => { api('POST', '/api/cards/unknown/forget', { issuer: u.issuer, last4: u.last4 }); }) }, '숨기기'))))),
    ] : null);
}

// ---------- 연결 ----------

function connect() {
  state.busy = 'connect';
  render();
  act('connect');
}

function codeSheet() {
  sheet('코드로 연결하기', close => {
    const code = h('input', { class: 'input', type: 'password', autocomplete: 'off', spellcheck: 'false', placeholder: 'SB1.' });
    const form = h('form', { class: 'form' },
      field('연결 코드', code, '장부의 설정에서 연결 코드 만들기를 눌러 복사한 뒤 붙여 넣으세요.'),
      h('div', { class: 'btns' }, h('button', { class: 'btn primary', type: 'submit' }, '연결하기')));
    form.addEventListener('submit', ev => {
      ev.preventDefault();
      const ok = run(() => { api('PUT', '/api/connection', { code: code.value.trim() }); }, '장부와 연결했어요');
      code.value = '';
      if (ok) close();
    });
    return form;
  });
}

function connectButtons(first) {
  const busy = state.busy === 'connect';
  return h('div', { class: 'btns' },
    h('button', { class: `btn${first ? ' primary' : ''}`, type: 'button', disabled: busy, onclick: connect }, busy ? '연결하는 중' : first ? '이 폰 연결하기' : '다시 연결하기'),
    h('button', { class: 'link', type: 'button', onclick: codeSheet }, '코드로 연결하기'));
}

function ledgerBlock() {
  const st = state.status;
  if (!st.connected) return block('장부 연결', h('p', { class: 'hint' }, '연결해야 공동 결제가 장부로 가요. 먼저 장부 탭에서 로그인해 주세요.'), connectButtons(true));
  return block('장부 연결',
    h('ul', { class: 'rows' },
      h('li', { class: 'row' }, h('div', { class: 'row-main' }, h('p', { class: 'row-name' }, '이 폰'),
        h('p', { class: 'row-meta' }, st.last_sent_at ? `마지막으로 보낸 때 ${when(st.last_sent_at)}` : '아직 보낸 결제가 없어요')), h('span', { class: 'row-on' }, '연결됨')),
      h('li', { class: 'row' }, h('div', { class: 'row-main' }, h('p', { class: 'row-name' }, '장부로 보낸 결제'),
        st.pending ? h('p', { class: 'row-meta' }, `보내려고 기다리는 결제 ${nf.format(st.pending)}건`) : null), h('span', { class: 'row-amount' }, `${nf.format(st.sent_count || 0)}건`))),
    st.last_error ? h('p', { class: 'warn' }, st.last_error) : null,
    st.retry_blocked ? connectButtons(false) : null,
    h('div', { class: 'btns' },
      st.pending || st.last_error ? h('button', { class: 'btn', type: 'button', onclick: () => run(() => { api('POST', '/api/retry'); }, '다시 보내고 있어요') }, '지금 다시 보내기') : null,
      h('button', { class: 'btn danger', type: 'button', onclick: () => confirmSheet('연결 끊기', '이미 보낸 결제는 장부에 남아요. 다시 연결할 때까지 새 결제는 이 폰에만 쌓여요.', '연결 끊기',
        () => run(() => { api('DELETE', '/api/connection'); }, '연결을 끊었어요')) }, '연결 끊기')));
}

function startSheet() {
  sheet('시작 날짜', close => {
    const input = h('input', { class: 'input', type: 'date', required: true, value: state.status.start_date || '' });
    const form = h('form', { class: 'form' },
      field('이 날짜 결제부터 나눠요', input, '날짜를 뒤로 미루면 그 전에 보낸 결제는 장부에서 빠져요.'),
      h('div', { class: 'btns' }, h('button', { class: 'btn primary', type: 'submit' }, '날짜 저장')));
    form.addEventListener('submit', ev => {
      ev.preventDefault();
      if (run(() => { api('PUT', '/api/start', { start_date: input.value }); }, '시작 날짜를 저장했어요')) close();
    });
    return form;
  });
}

// ---------- 지난 결제 가져오기 ----------

function importSheet() {
  let data;
  try { data = api('GET', '/api/import'); } catch (e) { toast(e.message, { error: true }); return; }
  if (!data.ready) return;
  const cards = (data.cards || []).filter(c => c.count > 0);
  if (!cards.length) {
    run(() => { api('DELETE', '/api/import'); });
    toast(data.cards?.length ? '이 파일의 결제는 이미 다 가져왔어요' : `${when(data.start_date)} 이후 카드 결제가 이 파일에 없어요`, { error: !data.cards?.length });
    return;
  }
  const picked = Object.fromEntries(cards.map(c => [c.key, c.registered_mode || '']));
  let saved = false;
  sheet('가져올 카드 고르기', close => {
    const list = h('div', {});
    const total = h('p', { class: 'total' });
    const go = h('button', { class: 'btn primary', type: 'button' }, '가져오기');
    const draw = () => {
      list.replaceChildren(...cards.map(c => {
        const mode = picked[c.key];
        const n = c.by_mode?.[mode] || {};
        const set = (key, label) => h('button', { type: 'button', 'aria-pressed': String(mode === key), onclick: () => { picked[c.key] = key; draw(); } }, label);
        return h('div', { class: 'bring' },
          h('p', { class: 'row-name' }, c.name), h('p', { class: 'row-meta' }, [c.last4 ? `끝자리 ${c.last4}` : null, `결제 ${nf.format(c.count)}건`].filter(Boolean).join(', ')),
          h('div', { class: 'switch' }, set('', '안 가져옴'), set('rules', '함께 쓰는 카드'), set('personal', '개인 카드')),
          mode ? h('p', { class: 'hint' }, `공동 ${n.shared || 0}건, 개인 ${n.personal || 0}건, 물어볼 결제 ${(n.review || 0) + (n.held || 0)}건`) : null);
      }));
      const chosen = cards.filter(c => picked[c.key]);
      const shared = chosen.reduce((sum, c) => sum + (c.by_mode?.[picked[c.key]]?.shared || 0), 0);
      total.textContent = chosen.length ? `카드 ${chosen.length}장을 가져오고, 공동 ${nf.format(shared)}건을 장부에 넣어요.` : '가져올 카드를 골라 주세요.';
      go.disabled = !chosen.length;
    };
    go.addEventListener('click', () => {
      const body = { cards: cards.filter(c => picked[c.key]).map(c => ({ key: c.key, mode: picked[c.key] })) };
      const out = run(() => api('POST', '/api/import', body));
      if (!out) return;
      saved = true;
      close();
      toast(`${nf.format(out.added)}건을 가져왔어요${out.skipped ? `. 이미 있던 ${nf.format(out.skipped)}건은 건너뛰었어요` : ''}`);
    });
    draw();
    return [h('p', { class: 'hint' }, `${when(data.start_date)}부터의 결제예요. 고르지 않은 카드는 저장하지 않아요. 근무 기록에 따라 몇 건은 달라질 수 있어요.`),
      list, total, h('div', { class: 'btns' }, go, h('button', { class: 'btn', type: 'button', onclick: close }, '취소'))];
  }, () => { if (!saved) run(() => { api('DELETE', '/api/import'); }); });
}

// ---------- 설정 ----------

function permissionRow(on, name, off, action, label = '허용하기') {
  return h('li', { class: 'row' },
    h('div', { class: 'row-main' }, h('p', { class: 'row-name' }, name), on ? null : h('p', { class: 'row-meta' }, off)),
    on ? h('span', { class: 'row-on' }, '켜짐') : h('button', { class: 'btn small', type: 'button', onclick: () => act(action) }, label));
}

function steps() {
  const st = state.status;
  const step = (done, title, text, ...btns) => h('li', { class: `step${done ? ' is-done' : ''}` },
    h('div', {}, h('p', { class: 'step-title' }, title), done ? null : [h('p', { class: 'hint' }, text), btns]));
  return h('section', { class: 'block' }, h('ol', { class: 'steps' },
    step(st.notification_access, '카드 알림 읽기', '열리는 화면에서 공동생활비를 켜 주세요. 카드 앱 9개의 알림만 읽고 나머지는 보지 않아요.',
      h('div', { class: 'btns' },
        h('button', { class: 'btn primary', type: 'button', onclick: () => act('notification_access') }, '설정 열기'),
        h('button', { class: 'link', type: 'button', onclick: restrictedSheet }, '켤 수 없다고 나오면'))),
    step(st.connected, '장부와 이 폰 연결', '장부 탭에서 로그인한 뒤 눌러 주세요. 코드를 복사할 필요가 없어요.', connectButtons(true)),
    step(st.card_count > 0, '나눌 카드 넣기', '카드를 하나씩 넣거나, 내 자산 앱의 백업 파일에서 카드와 지난 결제를 함께 가져올 수 있어요.',
      h('div', { class: 'btns' },
        h('button', { class: 'btn primary', type: 'button', onclick: () => cardSheet() }, '카드 더하기'),
        h('button', { class: 'btn', type: 'button', onclick: () => act('import_file') }, '백업에서 가져오기')))));
}

function restrictedSheet() {
  sheet('켤 수 없다고 나오면', close => [
    h('p', { class: 'hint' }, '스토어 밖에서 설치한 앱은 갤럭시가 한 번 더 막아요. 앱 정보 화면 오른쪽 위 점 세 개를 눌러 "제한된 설정 허용"을 고른 뒤, 다시 알림 읽기를 켜 주세요.'),
    h('div', { class: 'btns' }, h('button', { class: 'btn primary', type: 'button', onclick: () => { close(); act('app_details'); } }, '앱 정보 열기')),
  ]);
}

function viewSettings() {
  const st = state.status;
  const missed = st.hidden_count > 0
    ? h('p', { class: 'warn' }, `최근 7일 동안 안드로이드가 내용을 가려서 읽지 못한 카드 알림이 ${st.hidden_count}건 있어요. 빠진 결제는 장부에서 직접 기록해 주세요.`) : null;
  const sources = h('details', { class: 'block' }, h('summary', {}, '알림을 읽는 카드 앱'),
    h('ul', { class: 'rows' }, state.sources.map(s => {
      const box = h('input', { type: 'checkbox', checked: s.enabled, onchange: () => run(() => { api('PUT', '/api/sources', { package: s.package, enabled: box.checked }); }) });
      return h('li', { class: 'row' }, h('label', { class: 'check' }, box, s.label), h('span', { class: 'row-meta' }, s.installed ? '' : '이 폰에 없음'));
    })));

  return [
    h('header', { class: 'top' }, h('h1', {}, st.setup_done ? '설정' : '처음 한 번만 설정해요'),
      h('p', {}, st.setup_done ? (st.last_captured_at ? `마지막으로 읽은 결제 ${when(st.last_captured_at)}` : '카드로 결제하면 여기서부터 읽기 시작해요.') : '세 가지를 마치면 카드 결제가 자동으로 나뉘어요.')),
    h('div', { class: 'sheet' },
      st.setup_done ? null : steps(), missed,
      st.setup_done || st.card_count || state.cards.unknown.length ? cardsBlock() : null,
      st.setup_done || st.connected ? ledgerBlock() : null,
      block('지난 결제',
        h('ul', { class: 'rows' },
          h('li', { class: 'row' }, h('div', { class: 'row-main' }, h('p', { class: 'row-name' }, '시작 날짜'), h('p', { class: 'row-meta' }, `${when(st.start_date)}부터 나눠요`)),
            h('button', { class: 'btn small', type: 'button', onclick: startSheet }, '바꾸기')),
          !st.setup_done && !st.card_count ? null : h('li', { class: 'row' }, h('div', { class: 'row-main' }, h('p', { class: 'row-name' }, '백업 파일에서 가져오기'),
            h('p', { class: 'row-meta' }, '내 자산 앱에서 내보낸 파일이에요. 고른 카드의 결제만 읽어요.')),
          h('button', { class: 'btn small', type: 'button', onclick: () => act('import_file') }, '파일 고르기')))),
      block('권한', h('ul', { class: 'rows' },
        permissionRow(st.notification_access, '카드 알림 읽기', '꺼져 있으면 새 결제를 읽지 못해요', 'notification_access', '켜기'),
        permissionRow(st.post_notifications, '저녁 알림', '저녁 9시에 정할 결제를 알려 드려요', 'post_notifications'),
        permissionRow(st.calendar_permission, '공휴일 달력', '허용하지 않으면 토·일만 쉬는 날로 봐요', 'calendar'),
        permissionRow(st.sms_permission, '카드 문자', '결제가 앱 알림이 아니라 문자로 올 때만 필요해요', 'sms'))),
      h('section', { class: 'block' }, h('div', { class: 'block-head' }, h('h2', {}, '나누는 규칙'),
        h('button', { class: 'btn small', type: 'button', onclick: () => { location.hash = '#rules'; } }, '규칙 보기'))),
      sources,
      h('p', { class: 'hint', style: 'padding-top:16px' }, `공동생활비 ${st.version || ''}`)),
  ];
}

// ---------- 규칙 ----------

function wordBlock(key, title, text, placeholder) {
  const list = state.rules[key] || [];
  const base = state.rules[`${key}_base`] || [];
  const save = (next, done) => run(() => { api('PUT', '/api/rules', { [key]: next }); }, done);
  const add = () => sheet(title, close => {
    const input = h('input', { class: 'input', maxlength: '30', autocomplete: 'off', placeholder });
    const form = h('form', { class: 'form' }, field('가게 이름에 들어가는 말', input),
      h('div', { class: 'btns' }, h('button', { class: 'btn primary', type: 'submit' }, '더하기')));
    form.addEventListener('submit', ev => {
      ev.preventDefault();
      const word = input.value.trim();
      if (!word) return;
      if (list.includes(word) || base.includes(word)) { toast('이미 있는 말이에요'); return; }
      if (save([...list, word], '더했어요')) close();
    });
    return form;
  });
  return h('section', { class: 'block' },
    h('div', { class: 'block-head' }, h('h2', {}, title), h('button', { class: 'btn small', type: 'button', onclick: add }, '더하기')),
    h('p', { class: 'hint' }, text),
    base.length ? h('p', { class: 'hint' }, `처음부터 들어 있는 말: ${base.join(', ')}`) : null,
    h('div', { class: 'chips' }, list.map(word => h('span', { class: 'chip' }, word,
      h('button', { type: 'button', 'aria-label': `${word} 빼기`, onclick: () => save(list.filter(x => x !== word), '뺐어요') }, '✕')))));
}

function viewRules() {
  const r = state.rules;
  const work = r.work_today || {};
  const windows = (work.windows || []).map(w => `${w.start}~${w.end}`).join(', ');
  const source = { flex: '수집 폰이 읽은 flex 기록이에요.', fallback: 'flex 기록이 없어서 평일 8시~19시로 봐요.', off: '쉬는 날로 봐요.' }[work.source] || '';
  const memory = r.memory || [];
  return [
    h('header', { class: 'top' },
      h('div', { class: 'top-row' }, h('button', { class: 'back', type: 'button', 'aria-label': '설정으로 돌아가기', onclick: () => { location.hash = '#settings'; } }, '‹'), h('h1', {}, '나누는 규칙')),
      h('p', {}, '위에서부터 보고 처음 맞는 줄로 정해요.')),
    h('div', { class: 'sheet' },
      h('section', { class: 'block' }, h('ol', { class: 'order' }, ORDER.map(([a, b]) => h('li', {}, h('span', {}, a), h('b', {}, b))))),
      block('오늘 근무 시간', h('p', { class: 'ticket-shop' }, windows || '근무 없음'), h('p', { class: 'hint' }, `${source} 이 시간에 매장에서 낸 결제는 개인으로 둬요.`),
        state.status.work_synced_at ? h('p', { class: 'hint' }, `근무 기록을 받은 때 ${when(state.status.work_synced_at)}`) : null),
      wordBlock('solo', '늘 혼자 쓰는 곳', '이 말이 들어간 가게는 개인으로 둬요.', '예: 헬스장'),
      wordBlock('grocery', '장보기 가게', '이 말이 들어간 가게는 공동으로 넣어요.', '예: 홈플러스'),
      block('기억한 가게', memory.length
        ? h('ul', { class: 'rows' }, memory.map(m => h('li', { class: 'row' }, h('p', { class: 'row-name' }, m.merchant || m.key),
          h('div', { class: 'row-side' }, h('b', {}, m.share === 'shared' ? '공동' : '개인'),
            h('button', { class: 'btn small', type: 'button', 'aria-label': `${m.merchant || m.key} 잊기`, onclick: () => run(() => { api('POST', '/api/memory/forget', { key: m.key }); }, '잊었어요. 다음 결제부터 다시 물어봐요') }, '잊기')))))
        : h('p', { class: 'empty' }, '결제를 정할 때 고른 가게가 여기에 쌓여요.')),
      block('배달앱', h('p', { class: 'hint' }, (r.delivery || []).join(', '))),
      block('온라인 쇼핑', h('p', { class: 'hint' }, (r.online || []).join(', ')))),
  ];
}

// ---------- 그리기 ----------

function load() {
  state.status = api('GET', '/api/status');
  state.cards = api('GET', '/api/cards');
  const now = route();
  if (now === 'payments') state.payments = api('GET', '/api/payments?days=45').items || [];
  if (now === 'rules') state.rules = api('GET', '/api/rules');
  if (now === 'settings') state.sources = api('GET', '/api/sources').items || [];
}

function render() {
  const y = scrollY;
  const open = [...app.querySelectorAll('details')].map(d => d.open);
  const view = { settings: viewSettings, rules: viewRules }[route()] || viewPayments;
  app.replaceChildren(...view().filter(Boolean));
  app.querySelectorAll('details').forEach((d, i) => { d.open = !!open[i]; });
  scrollTo(0, y);
}

function refresh() {
  try {
    load();
    render();
  } catch (e) {
    app.replaceChildren(h('header', { class: 'top' }, h('h1', {}, '화면을 열지 못했어요'), h('p', {}, e.message),
      h('div', { class: 'btns' }, h('button', { class: 'btn primary', type: 'button', onclick: refresh }, '다시 열기'))));
  }
}

window.addEventListener('hashchange', () => { closeSheets(); lastFront = null; state.pick = null; state.allChosen = false; refresh(); scrollTo(0, 0); });
window.onAppData = refresh;
window.onAppResume = refresh;
window.onTab = () => { closeSheets(); scrollTo({ top: 0, behavior: 'smooth' }); refresh(); };
// 뒤로 가기를 화면 안에서 처리했으면 true
window.onBack = () => {
  if (openSheets.length) { openSheets.at(-1)(); return true; }
  if (route() === 'rules') { location.hash = '#settings'; return true; }
  return false;
};
window.onAction = (name, ok, message) => {
  if (name === 'connect') {
    state.busy = '';
    refresh();
    if (ok) toast('장부와 연결했어요');
    else if (message === 'login') toast('장부에 먼저 로그인해 주세요. 로그인한 뒤 설정에서 다시 눌러 주세요', { error: true });
    else if (message === 'unsupported') toast('장부가 아직 이 버튼을 몰라요. 코드로 연결해 주세요', { error: true, button: '코드로 연결', onclick: codeSheet });
    else toast('연결하지 못했어요. 인터넷을 확인하고 다시 눌러 주세요', { error: true });
  }
  if (name === 'import_file') {
    if (ok) importSheet();
    else if (message) toast(message, { error: true });
  }
};

refresh();
