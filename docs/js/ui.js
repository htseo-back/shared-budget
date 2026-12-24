// 화면 그리기 (Claude 담당). Supabase를 직접 부르지 않는다.
// main.js가 createUI(root, handlers)로 만들고 ui.render(view)로 그린다. 약속: notes/CONTRACT.md 2절.
// 사용자 입력은 모두 textContent로만 넣는다 (innerHTML 사용 안 함).

const nf = new Intl.NumberFormat('ko-KR');

// 명단 순서대로 색을 준다: 0번 남색, 1번 주황
const MEMBER_COLORS = [
  { bg: '#0B2545', fg: '#FFFFFF' },
  { bg: '#E2711D', fg: '#0B2545' },
  { bg: '#2E8B57', fg: '#FFFFFF' },
];

const CATEGORY_LABEL = { grocery: '장보기', other: '그 밖의 생활비' };
const CATEGORY_SHORT = { grocery: '장보기', other: '그 밖' };

// 품목 수집 폰: 가게 이름과 상태 문장
const STORE_NAME = {
  lottemart: '롯데마트', emart: '이마트', coupang: '쿠팡', naverpay: '네이버페이', '11st': '11번가', gmarket: 'G마켓', auction: '옥션',
  baemin: '배달의민족', coupangeats: '쿠팡이츠', flex: 'flex 근무 기록',
};
const STORE_ORDER = ['lottemart', 'emart', 'naverpay', 'coupang', 'coupangeats', 'baemin', 'gmarket', '11st', 'auction', 'flex'];
const STORE_STATE = {
  ok: '잘 읽고 있어요',
  login_required: '수집 폰의 이 앱에서 다시 로그인해 주세요',
  blocked: '가게 앱이 막아서 하루 쉬어요',
  layout_changed: '가게 앱 화면이 바뀌어 못 읽어요. 앱 수정이 필요해요',
  not_ready: '아직 준비 중이에요',
  disabled: '꺼 두었어요',
};
// 종이 영수증처럼 보여 줄 마트와, 그 앱에서 영수증을 부르는 이름
const PAPER = { lottemart: '스마트영수증', emart: '모바일 영수증' };
// 상품 이름으로 찾는 주소. 주문 화면에는 상품 주소가 없어서 이름으로 찾는다
const STORE_SEARCH = {
  coupang: 'https://m.coupang.com/nm/search?q=',
  naverpay: 'https://m.search.naver.com/search.naver?query=',
  '11st': 'https://search.11st.co.kr/MW/search?searchKeyword=',
  gmarket: 'https://m.gmarket.co.kr/n/search?keyword=',
  auction: 'https://m.auction.co.kr/n/search?keyword=',
};
const SEARCH_NAME = { ...STORE_NAME, naverpay: '네이버' };
const ITEM_DAYS = 35; // 수집 폰이 품목을 찾아보는 기간 (supabase/schema.sql과 같게)
const COLLECTOR_QUIET_MS = 2 * 60 * 60 * 1000; // 2시간 넘게 소식이 없으면 알림

/** 가맹점 이름으로 수집기가 읽는 가게를 고른다 (collector/DESIGN.md 3.2와 같은 규칙) */
export function storeOf(merchant) {
  const m = String(merchant || '').replace(/\s+/g, '').toLowerCase();
  if (!m) return null;
  if (m.includes('롯데마트')) return 'lottemart';
  if (m.includes('이마트') && !['이마트24', '이마트몰', '에브리데이', '트레이더스', '노브랜드'].some(k => m.includes(k))) return 'emart';
  if (m.includes('쿠팡이츠') || m.includes('coupangeats')) return 'coupangeats';
  if (m.includes('쿠팡') || m.includes('coupang')) return 'coupang';
  if (['배달의민족', '우아한형제들', '배민', 'baemin', 'woowa'].some(k => m.includes(k))) return 'baemin';
  if (m.includes('네이버') || m.includes('naver') || m.includes('npay')) return 'naverpay';
  if (m.includes('11번가') || m.includes('11st')) return '11st';
  if (m.includes('지마켓') || m.includes('g마켓') || m.includes('gmarket')) return 'gmarket';
  if (m.includes('옥션') || m.includes('auction')) return 'auction';
  return null;
}

/** 상품 이름으로 그 쇼핑몰에서 찾는 주소. 배달 앱과 마트는 없다 */
export function searchUrl(source, name) {
  const base = STORE_SEARCH[source];
  const words = String(name || '').replace(/^\s*\[[^\]]*\]\s*/, '').replace(/\s+/g, ' ').trim().slice(0, 60);
  return base && words ? base + encodeURIComponent(words) : null;
}

// 갤럭시용 공동생활비 앱 안에서 열렸는가
const IN_APP = /SharedBudgetApp\//.test(globalThis.navigator?.userAgent || '');

// ---------- 작은 도구 ----------

function h(tag, attrs, ...children) {
  const el = document.createElement(tag);
  setAttrs(el, attrs);
  append(el, children);
  return el;
}

const SVG_NS = 'http://www.w3.org/2000/svg';
function s(tag, attrs, ...children) {
  const el = document.createElementNS(SVG_NS, tag);
  setAttrs(el, attrs);
  append(el, children);
  return el;
}

function setAttrs(el, attrs) {
  for (const [k, v] of Object.entries(attrs || {})) {
    if (v == null || v === false) continue;
    if (k.startsWith('on') && typeof v === 'function') el.addEventListener(k.slice(2), v);
    else if (k === 'class') el.setAttribute('class', v);
    else if (k === 'style' && typeof v === 'object') Object.assign(el.style, v);
    else el.setAttribute(k, v === true ? '' : String(v));
  }
}

function append(el, children) {
  for (const c of children.flat(Infinity)) {
    if (c == null || c === false) continue;
    el.append(c instanceof Node ? c : document.createTextNode(String(c)));
  }
}

function icon(name, size = 22) {
  const paths = {
    prev: ['M15 5l-7 7 7 7'],
    next: ['M9 5l7 7-7 7'],
    plus: ['M12 5v14', 'M5 12h14'],
    close: ['M6 6l12 12', 'M18 6L6 18'],
    settings: ['M4 6h9', 'M17 6h3', 'M4 12h3', 'M11 12h9', 'M4 18h11', 'M19 18h1'],
    bolt: ['M13 3L5 14h6l-1 7 8-11h-6l1-7z'],
  };
  const circles = name === 'settings' ? [[15, 6], [9, 12], [17, 18]] : [];
  return s('svg', {
    width: size, height: size, viewBox: '0 0 24 24', fill: 'none', stroke: 'currentColor',
    'stroke-width': name === 'plus' ? 2.4 : 2, 'stroke-linecap': 'round', 'stroke-linejoin': 'round', 'aria-hidden': 'true',
  }, (paths[name] || []).map(d => s('path', { d })), circles.map(([cx, cy]) => s('circle', { cx, cy, r: 2 })));
}

/** 260600 → "26만 600원", 700000 → "70만원", 9400 → "9,400원" */
export function wonKo(n) {
  const sign = n < 0 ? '-' : '';
  const abs = Math.abs(Math.round(n || 0));
  const man = Math.floor(abs / 10000);
  const rest = abs % 10000;
  if (!man) return `${sign}${nf.format(rest)}원`;
  if (!rest) return `${sign}${nf.format(man)}만원`;
  return `${sign}${nf.format(man)}만 ${nf.format(rest)}원`;
}

/** 예산 이름표용: 700000 → "70만" */
function manLabel(n) {
  return n % 10000 === 0 ? `${nf.format(n / 10000)}만` : wonKo(n).replace(/원$/, '');
}

function dateKo(iso, today) {
  if (!iso) return '';
  if (iso === today) return '오늘';
  if (today && iso === addDays(today, -1)) return '어제';
  const [, m, d] = iso.split('-').map(Number);
  return `${m}월 ${d}일`;
}

function addDays(iso, days) {
  const [y, m, d] = iso.split('-').map(Number);
  const t = new Date(Date.UTC(y, m - 1, d + days));
  return t.toISOString().slice(0, 10);
}

function digitsOnly(text) {
  return String(text || '').replace(/[^0-9]/g, '');
}

function memberStyle(index) {
  const c = MEMBER_COLORS[index % MEMBER_COLORS.length];
  return { background: c.bg, color: c.fg };
}

function shortName(name) {
  const t = String(name || '').trim();
  return t.length > 5 ? t.slice(0, 5) : t;
}

const seoulParts = new Intl.DateTimeFormat('en-CA', {
  timeZone: 'Asia/Seoul', year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hourCycle: 'h23',
});

/** ISO 시각 → 한국 날짜·시각 { date: 'YYYY-MM-DD', time: 'HH:MM' }, 읽을 수 없으면 null */
function seoulTime(iso) {
  const d = new Date(iso);
  if (!iso || Number.isNaN(d.getTime())) return null;
  const p = Object.fromEntries(seoulParts.formatToParts(d).map(x => [x.type, x.value]));
  return { date: `${p.year}-${p.month}-${p.day}`, time: `${p.hour}:${p.minute}` };
}

/** 지난 시각을 "방금 / 12분 전 / 3시간 전 / 12월 13일"로 */
function agoKo(iso, today) {
  const d = new Date(iso);
  if (!iso || Number.isNaN(d.getTime())) return '';
  const min = Math.floor((Date.now() - d.getTime()) / 60000);
  if (min < 2) return '방금';
  if (min < 60) return `${min}분 전`;
  if (min < 24 * 60) return `${Math.floor(min / 60)}시간 전`;
  return dateKo(seoulTime(iso).date, today);
}

// ---------- 화면 ----------

export function createUI(root, handlers) {
  const toastEl = document.getElementById('toast');
  let toastTimer = null;
  let poured = false; // 병 채우는 움직임은 처음 한 번만

  function mount(...nodes) {
    root.replaceChildren(...nodes);
  }

  function toast(message, kind = 'info') {
    if (!toastEl) return;
    toastEl.textContent = message;
    toastEl.classList.toggle('is-error', kind === 'error');
    toastEl.hidden = false;
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => { toastEl.hidden = true; }, kind === 'error' ? 4200 : 2400);
  }

  function errorText(err, fallback) {
    return (err && err.message) || fallback;
  }

  /** 버튼을 잠그고 handler를 부른다. 실패하면 errorBox에 문장을 보여 주고 false. */
  async function run(button, errorBox, fn, fallback = '처리하지 못했어요. 인터넷 연결을 확인하고 다시 해 보세요.') {
    if (errorBox) errorBox.textContent = '';
    const buttons = button ? [button] : [];
    buttons.forEach(b => { b.disabled = true; });
    try {
      await fn();
      return true;
    } catch (err) {
      const msg = errorText(err, fallback);
      if (errorBox) errorBox.textContent = msg;
      else toast(msg, 'error');
      return false;
    } finally {
      buttons.forEach(b => { b.disabled = false; });
    }
  }

  // ----- 혼자 서는 화면들 -----

  function showLoading() {
    mount(h('div', { class: 'screen screen-center' }, h('p', { class: 'loading' }, '불러오는 중')));
  }

  function showConfigMissing() {
    mount(h('div', { class: 'screen screen-center' },
      h('h1', { class: 'brand' }, '공동생활비'),
      h('p', { class: 'lede' }, '아직 장부(Supabase)와 연결되지 않았어요.'),
      h('div', { class: 'panel' },
        h('p', {}, h('code', {}, 'docs/js/config.js'), '에 Supabase 프로젝트 주소와 공개 키(publishable key)를 넣으면 이 화면 대신 로그인 화면이 열려요.'),
        h('p', { class: 'hint' }, '공개 키는 누가 봐도 괜찮은 키예요. 실제로 막는 건 두 사람의 로그인이에요.'),
      ),
    ));
  }

  function showLogin({ error } = {}) {
    const email = h('input', { class: 'input', type: 'email', name: 'email', autocomplete: 'username', inputmode: 'email', required: true, autocapitalize: 'off', spellcheck: 'false' });
    const password = h('input', { class: 'input', type: 'password', name: 'password', autocomplete: 'current-password', required: true });
    const errorBox = h('p', { class: 'form-error', role: 'alert' }, error || '');
    const submit = h('button', { class: 'btn btn-primary btn-block', type: 'submit' }, '로그인');
    const form = h('form', {
      class: 'panel',
      onsubmit: async (e) => {
        e.preventDefault();
        await run(submit, errorBox, () => handlers.signIn({ email: email.value.trim(), password: password.value }),
          '로그인하지 못했어요. 이메일과 비밀번호를 확인하세요.');
      },
    },
      h('label', { class: 'field' }, h('span', {}, '이메일'), email),
      h('label', { class: 'field' }, h('span', {}, '비밀번호'), password),
      errorBox,
      submit,
    );
    mount(h('div', { class: 'screen screen-center' },
      h('h1', { class: 'brand' }, '공동생활비'),
      h('p', { class: 'lede' }, '둘이 함께 쓰는 생활비가 얼마나 남았는지 보여 줘요.'),
      form,
      h('p', { class: 'hint', style: { marginTop: '16px' } }, '이 가계부에 등록된 두 사람의 계정으로만 들어올 수 있어요.'),
    ));
    email.focus({ preventScroll: true });
  }

  function showNotMember({ email } = {}) {
    const out = h('button', { class: 'btn btn-quiet btn-block', type: 'button' }, '다른 계정으로 로그인');
    out.addEventListener('click', () => run(out, null, () => handlers.signOut()));
    mount(h('div', { class: 'screen screen-center' },
      h('h1', { class: 'brand' }, '공동생활비'),
      h('div', { class: 'panel' },
        h('p', {}, email ? `${email} 계정은 아직 이 가계부의 두 사람 명단에 없어요.` : '이 계정은 아직 이 가계부의 두 사람 명단에 없어요.'),
        h('p', { class: 'hint' }, 'Supabase의 SQL 편집기에서 add_member로 이 이메일을 명단에 넣으면 바로 들어올 수 있어요.'),
        out,
      ),
    ));
  }

  // ----- 메인 화면 -----

  function render(view) {
    const y = window.scrollY;
    const memberIndex = new Map(view.members.map((m, i) => [m.id, i]));
    const memberName = new Map(view.members.map(m => [m.id, m.name]));
    const ctx = { view, memberIndex, memberName };

    mount(topSection(ctx), sheetSection(ctx), dock(ctx));
    if (!poured) poured = true;
    window.scrollTo(0, y);
  }

  function topSection({ view, memberIndex }) {
    const { period, summary } = view;
    const total = summary.total;
    const over = total.left < 0;

    const prev = h('button', { class: 'icon-btn', type: 'button', 'aria-label': '이전 기간' }, icon('prev'));
    prev.addEventListener('click', () => run(prev, null, () => handlers.changeMonth(-1)));
    const next = h('button', { class: 'icon-btn', type: 'button', 'aria-label': '다음 기간', disabled: period.isCurrent });
    next.append(icon('next'));
    next.addEventListener('click', () => run(next, null, () => handlers.changeMonth(1)));

    const settingsBtn = h('button', { class: 'icon-btn', type: 'button', 'aria-label': '예산과 연결 설정' }, icon('settings'));
    settingsBtn.addEventListener('click', () => openSettings(view));

    const avatars = h('div', { class: 'avatars', 'aria-label': `함께 쓰는 사람: ${view.members.map(m => m.name).join(', ')}` },
      view.members.map((m, i) => h('span', { class: 'avatar', style: memberStyle(i), 'aria-hidden': 'true' }, shortName(m.name).slice(0, 1))));

    const abs = Math.abs(total.left);
    const man = Math.floor(abs / 10000);
    const rest = abs % 10000;
    // 넘었을 때는 빨간색과 "넘게 썼어요"로 알리므로 빼기 표시는 붙이지 않는다
    const big = man ? `${nf.format(man)}만` : nf.format(rest);
    const restText = man ? (rest ? `${nf.format(rest)}원` : '원') : '원';
    const restLine = over ? `${restText} 넘게 썼어요` : `${restText} 남았어요`;

    const meta = [h('p', { class: 'left-meta' }, `${manLabel(total.budget)}원 중 ${wonKo(total.spent)}을 썼어요`)];
    if (period.isCurrent && summary.perDayLeft != null && period.daysLeft > 0) {
      meta.push(h('p', { class: 'left-meta', style: { marginTop: '0' } },
        over ? `남은 ${period.daysLeft}일은 아껴 써야 해요` : `남은 ${period.daysLeft}일 동안 하루 ${wonKo(summary.perDayLeft)}씩 쓸 수 있어요`));
    }

    const pending = Number.isInteger(view.pendingReview) && view.pendingReview > 0 && period.isCurrent
      ? h('p', { class: 'pending-note' },
        h('span', { class: 'ring', 'aria-hidden': 'true' }),
        h('span', {}, `공동인지 아직 안 정한 결제가 ${nf.format(view.pendingReview)}건 있어요. 저녁 9시에 정해지면 남은 돈이 줄 수 있어요.`))
      : null;

    const backToNow = period.isCurrent ? null : h('button', { class: 'back-to-now', type: 'button' }, '이번 달로 돌아가기');
    backToNow?.addEventListener('click', () => run(backToNow, null, () => handlers.changeMonth(0)));

    return h('header', { class: `top${over ? ' is-over' : ''}` },
      h('div', { class: 'bar-head' },
        h('div', { class: 'period-nav' }, prev, h('span', { class: 'period-title' }, `${period.label} 공동생활비`), next),
        h('div', { class: 'head-right' }, avatars, settingsBtn),
      ),
      backToNow,
      h('h1', { class: 'left-number', 'aria-label': `${over ? '초과' : '남은 돈'} ${wonKo(abs)}` }, big),
      h('p', { class: 'left-rest', 'aria-hidden': 'true' }, restLine),
      meta,
      pending,
      jars(summary),
      splitBar(view, memberIndex),
    );
  }

  function jars(summary) {
    const maxBudget = Math.max(summary.total.budget, summary.grocery.budget, 1);
    return h('div', { class: `jars${poured ? '' : ' is-fresh'}` },
      jar('total', '전체', summary.total, maxBudget),
      jar('grocery', '장보기', summary.grocery, maxBudget),
    );
  }

  function jar(kind, name, part, maxBudget) {
    const W = 120;
    const H = Math.max(86, Math.round(170 * (part.budget / maxBudget))); // 병 몸통 높이는 예산 크기에 비례
    const top = 22;                 // 몸통 안쪽이 시작하는 높이
    const bottom = top + H;
    const ratio = part.budget > 0 ? Math.min(1, Math.max(0, part.left / part.budget)) : 0;
    const pct = Math.round(ratio * 100);
    const liquidTop = bottom - (H - 4) * ratio;
    const over = part.left < 0;
    const clipId = `jar-clip-${kind}`;

    const body = `M30 14 L90 14 L90 20 Q116 22 116 48 L116 ${bottom - 26} Q116 ${bottom} 90 ${bottom} L30 ${bottom} Q4 ${bottom} 4 ${bottom - 26} L4 48 Q4 22 30 20 Z`;
    const wave = `M0 ${liquidTop} Q30 ${liquidTop - 5} 60 ${liquidTop} T120 ${liquidTop} L120 ${bottom + 4} L0 ${bottom + 4} Z`;

    const textInLiquid = ratio >= 0.42;
    const textY = textInLiquid ? Math.min(bottom - 14, liquidTop + 36) : Math.max(top + 30, liquidTop - 12);

    const label = over
      ? `${name} 예산 ${manLabel(part.budget)}원을 ${wonKo(-part.left)} 넘었어요`
      : `${name} 예산 ${manLabel(part.budget)}원 중 ${pct}%, ${wonKo(part.left)} 남았어요`;

    const svg = s('svg', { width: W, height: bottom + 4, viewBox: `0 0 ${W} ${bottom + 4}`, role: 'img', 'aria-label': label },
      s('defs', {}, s('clipPath', { id: clipId }, s('path', { d: body }))),
      s('path', { class: 'jar-glass', d: body }),
      s('g', { 'clip-path': `url(#${clipId})` },
        ratio > 0 ? s('g', { class: 'jar-liquid-group' },
          s('path', { class: 'jar-liquid', d: wave }),
          s('path', { class: 'jar-surface', d: `M0 ${liquidTop} Q30 ${liquidTop - 5} 60 ${liquidTop} T120 ${liquidTop} L120 ${liquidTop + 5} Q90 ${liquidTop + 10} 60 ${liquidTop + 5} T0 ${liquidTop + 5} Z` }),
        ) : null,
      ),
      s('path', { class: 'jar-shine', d: `M18 ${top + 30} L18 ${top + 30 + Math.max(18, H * 0.32)}` }),
      s('rect', { class: 'jar-lid', x: 22, y: 2, width: 76, height: 14, rx: 5 }),
      s('text', { class: `jar-pct${textInLiquid ? '' : ' on-glass'}${over ? ' is-over' : ''}`, x: W / 2, y: textY, 'text-anchor': 'middle', 'aria-hidden': 'true' }, over ? '초과' : `${pct}%`),
    );

    return h('div', { class: `jar jar-${kind}${over ? ' is-over' : ''}` },
      svg,
      h('div', { class: 'jar-label', 'aria-hidden': 'true' },
        h('span', { class: 'name' }, `${name} ${manLabel(part.budget)}`),
        h('span', { class: 'amount' }, over ? wonKo(-part.left) : wonKo(part.left)),
        h('span', { class: 'sub' }, over ? '넘게 썼어요' : '남았어요'),
      ),
    );
  }

  function splitBar(view, memberIndex) {
    const nameOf = (id) => view.members.find(m => m.id === id)?.name ?? '';
    const rows = view.summary.byMember.map(b => ({
      ...b,
      paid: b.paid ?? b.spent,
      sent: b.sent ?? 0,
      received: b.received ?? 0,
      index: memberIndex.get(b.memberId) ?? 0,
      name: nameOf(b.memberId),
    }));
    const sum = rows.reduce((a, r) => a + Math.max(0, r.spent), 0);
    const label = rows.map(r => `${r.name} ${wonKo(r.spent)}`).join(', ');
    const moved = rows.some(r => r.sent || r.received);

    const addBtn = h('button', { class: 'text-btn', type: 'button' }, icon('plus', 16), '보낸 돈 기록');
    addBtn.addEventListener('click', () => openTransferDialog(view));

    // 카드로 낸 돈에서 받은 돈을 빼고 보낸 돈을 더하면 실제로 부담한 돈
    const detail = (r) => {
      if (!r.sent && !r.received) return null;
      const parts = [`결제 ${wonKo(r.paid)}`];
      if (r.received) parts.push(`받은 돈 −${wonKo(r.received)}`);
      if (r.sent) parts.push(`보낸 돈 +${wonKo(r.sent)}`);
      return h('span', { class: 'split-detail' }, parts.join(', '));
    };

    const transfers = view.transfers || [];
    const list = transfers.length
      ? h('ul', { class: 'transfer-list', 'aria-label': '두 사람 사이에 보낸 돈' }, transfers.map(t => {
        const btn = h('button', { class: 'transfer', type: 'button' },
          h('span', { class: 'transfer-date' }, dateKo(t.sentOn, view.period.today)),
          h('span', { class: 'transfer-who' }, `${nameOf(t.fromMemberId)} → ${nameOf(t.toMemberId)}`, t.memo ? h('span', { class: 'transfer-memo' }, t.memo) : null),
          h('span', { class: 'transfer-amount' }, wonKo(t.amount)),
        );
        btn.addEventListener('click', () => openTransferDialog(view, t));
        return h('li', {}, btn);
      }))
      : null;

    return h('section', { class: 'split' },
      h('div', { class: 'split-head' }, h('h2', {}, moved ? '누가 얼마나 부담했나' : '누가 얼마나 냈나'), addBtn),
      h('div', { class: 'split-bar', role: 'img', 'aria-label': sum ? label : '아직 낸 돈이 없어요' },
        sum ? rows.filter(r => r.spent > 0).map(r => h('div', { style: { flexGrow: String(r.spent), ...{ background: memberStyle(r.index).background } } })) : null,
      ),
      h('div', { class: 'split-legend' },
        rows.map(r => h('div', {},
          h('span', { class: 'split-name' },
            h('span', { class: 'dot', style: { background: memberStyle(r.index).background }, 'aria-hidden': 'true' }),
            h('span', {}, `${r.name} `, h('b', {}, wonKo(r.spent)))),
          detail(r),
        )),
      ),
      list,
    );
  }

  function sheetSection(ctx) {
    const { view } = ctx;
    const txs = view.transactions;
    const list = txs.length
      ? h('ul', { class: 'tx-list' }, txs.map(t => h('li', {}, txRow(t, ctx))))
      : h('div', { class: 'empty' },
        h('b', {}, view.period.isCurrent ? '이번 기간 내역이 아직 없어요' : '이 기간에는 내역이 없어요'),
        view.period.isCurrent ? '갤럭시 앱이 카드 결제 중 공동생활비만 골라 넣어요. 아이폰으로 낸 돈은 아래 버튼으로 기록하세요.' : null,
      );
    return h('section', { class: 'sheet', 'aria-label': '내역' },
      h('div', { class: 'sheet-head' },
        h('h2', {}, '내역'),
        txs.length ? h('span', { class: 'count' }, `${txs.length}건`) : null,
      ),
      list,
    );
  }

  function txRow(t, { view, memberIndex, memberName }) {
    const idx = memberIndex.get(t.payerId) ?? 0;
    const refund = t.amount < 0;
    const metaParts = [dateKo(t.paidOn, view.period.today), CATEGORY_SHORT[t.category] || ''];
    if (refund) metaParts.push('취소');
    const receipt = view.receipts?.[t.id] || null;
    const items = receipt ? itemsSummary(receipt) : waitingForItems(t, view);
    const label = [
      `${t.merchant || '이름 없는 지출'} ${refund ? '환불' : ''} ${wonKo(Math.abs(t.amount))}`,
      memberName.get(t.payerId) || '',
      items?.text || '',
      receipt ? '품목 보기' : '고치기',
    ].filter(Boolean).join(', ');
    const btn = h('button', { class: 'tx', type: 'button', 'aria-label': label },
      h('span', { class: 'who', style: memberStyle(idx), 'aria-hidden': 'true' }, shortName(memberName.get(t.payerId) || '?')),
      h('span', { class: 'tx-main', 'aria-hidden': 'true' },
        h('span', { class: 'tx-merchant' }, t.merchant || '이름 없는 지출'),
        h('span', { class: 'tx-meta' },
          metaParts.filter(Boolean).join(', ') + (t.source === 'auto' ? ',' : ''),
          t.source === 'auto' ? h('span', { class: 'auto', title: '카드 알림으로 자동 입력' }, icon('bolt', 12), '카드 알림') : null,
        ),
        items ? items.node : null,
      ),
      h('span', { class: `tx-amount${refund ? ' refund' : ''}`, 'aria-hidden': 'true' }, refund ? `+${nf.format(-t.amount)}` : `−${nf.format(t.amount)}`),
      receipt ? h('span', { class: 'tx-chev', 'aria-hidden': 'true' }, icon('next', 16)) : null,
    );
    btn.addEventListener('click', () => (receipt ? openReceiptDialog(view, t, receipt) : openTxDialog(view, t)));
    return btn;
  }

  /** 상품 사진 한 칸. 사진이 아직 안 왔거나 없으면 빈칸으로 자리를 지킨다 */
  function photo(line, cls) {
    return line?.photo
      ? h('img', { class: `pic ${cls}`, src: line.photo, alt: '', decoding: 'async' })
      : h('span', { class: `pic ${cls} is-empty` });
  }

  /** 붙은 품목 한 줄: [영수증] 달빛 불고기 외 6개, 온라인 주문이면 그 밑에 사진 (할인은 품목 창에서) */
  function itemsSummary(receipt) {
    const goods = (receipt.lines || []).filter(l => l.kind === 'item');
    if (!goods.length) return null;
    const kind = PAPER[receipt.source] ? '영수증' : '주문';
    const text = goods[0].name + (goods.length > 1 ? ` 외 ${goods.length - 1}개` : '');
    const line = h('span', { class: 'tx-items' }, h('span', { class: 'src' }, kind), h('span', { class: 'txt' }, text));
    const expected = Math.min(receipt.photoCount || 0, goods.length);
    if (!expected) return { text: `${kind} 품목 ${text}`, node: line };
    const loaded = goods.filter(g => g.photo);
    const shown = (loaded.length ? loaded : goods.slice(0, expected)).slice(0, 4);
    const more = goods.length - shown.length;
    return {
      text: `${kind} 품목 ${text}`,
      node: [line, h('span', { class: 'tx-pics' }, shown.map(g => photo(g, 'pic-s')), more > 0 ? h('span', { class: 'pic pic-s more' }, `+${more}`) : null)],
    };
  }

  /** 품목이 아직 없는 결제: 수집 폰이 가져올 것인지, 찾아봤지만 없었는지 알려 준다 */
  function waitingForItems(t, view) {
    if (t.source !== 'auto' || !(t.amount > 0)) return null;
    if (!t.paidOn || t.paidOn < addDays(view.period.today, -ITEM_DAYS)) return null;
    const store = storeOf(t.merchant);
    if (!store) return null;
    const on = (view.devices || []).filter(d => d.kind === 'collector' && !d.revoked).filter(d => {
      const s = d.status?.stores?.[store];
      return s ? s.enabled !== false && s.state !== 'not_ready' && s.state !== 'disabled' : false;
    });
    if (!on.length) return null;
    const missed = on.some(d => Array.isArray(d.status.missed) && d.status.missed.includes(t.id));
    const text = missed ? `${STORE_NAME[store]} 앱에서 이 주문을 찾지 못했어요` : '수집 폰이 품목을 가져올 거예요';
    return { text, node: h('span', { class: 'tx-items wait' }, missed ? null : h('span', { class: 'ring' }), h('span', { class: 'txt' }, text)) };
  }

  function dock({ view }) {
    const add = h('button', { class: 'btn btn-primary', type: 'button' }, icon('plus', 20), '지출 기록하기');
    add.addEventListener('click', () => openTxDialog(view, null));
    return h('div', { class: 'dock' }, add);
  }

  // ----- 아래에서 올라오는 창 -----

  function openDialog(title, buildBody) {
    const close = h('button', { class: 'icon-btn', type: 'button', 'aria-label': '닫기' }, icon('close'));
    const dialog = h('dialog', { class: 'sheet-dialog', 'aria-label': title });
    const done = () => dialog.close();
    close.addEventListener('click', done);
    dialog.append(h('div', { class: 'dialog-head' }, h('h2', {}, title), close), buildBody(done));
    dialog.addEventListener('click', (e) => { if (e.target === dialog) done(); }); // 바깥 어두운 곳을 누르면 닫힘
    dialog.addEventListener('close', () => dialog.remove());
    document.body.append(dialog);
    dialog.showModal();
    return dialog;
  }

  function segmented(name, options, value) {
    return h('div', { class: 'segmented' }, options.map(o => {
      const input = h('input', { type: 'radio', name, value: o.value, checked: o.value === value });
      return h('label', {}, input, h('span', {}, o.dot ? h('span', { class: 'dot', style: { background: o.dot } }) : null, o.label));
    }));
  }

  function formatAmountInput(input) {
    const d = digitsOnly(input.value).replace(/^0+(?=\d)/, '');
    input.value = d ? nf.format(Number(d)) : '';
  }

  function openTxDialog(view, tx) {
    const editing = !!tx;
    const defaultDate = view.period.isCurrent ? view.period.today : view.period.end;
    const defaultPayer = view.me?.id || view.members[0]?.id;

    openDialog(editing ? '내역 고치기' : '지출 기록하기', (done) => {
      const amount = h('input', { class: 'input input-amount', type: 'text', inputmode: 'numeric', autocomplete: 'off', placeholder: '0', 'aria-label': '금액' });
      amount.value = editing ? nf.format(Math.abs(tx.amount)) : '';
      amount.addEventListener('input', () => formatAmountInput(amount));

      const refund = h('input', { type: 'checkbox', name: 'refund', checked: editing && tx.amount < 0 });
      const merchant = h('input', { class: 'input', type: 'text', maxlength: '100', placeholder: '예: 롯데마트, 저녁 외식', autocomplete: 'off' });
      merchant.value = editing ? tx.merchant || '' : '';
      const paidOn = h('input', { class: 'input', type: 'date', required: true });
      paidOn.value = editing ? tx.paidOn : defaultDate;

      const category = segmented('category', [
        { value: 'grocery', label: '장보기' },
        { value: 'other', label: '그 밖의 생활비' },
      ], editing ? tx.category : 'grocery');

      const payer = segmented('payer', view.members.map((m, i) => ({ value: m.id, label: m.name, dot: memberStyle(i).background })),
        editing ? tx.payerId : defaultPayer);

      const errorBox = h('p', { class: 'form-error', role: 'alert' });
      const save = h('button', { class: 'btn btn-primary', type: 'submit' }, editing ? '고친 내용 저장' : '기록하기');

      const form = h('form', { class: 'dialog-form', novalidate: true },
        editing && tx.source === 'auto' ? h('p', { class: 'hint' }, '갤럭시 앱이 카드 알림을 보고 공동생활비로 넣은 내역이에요. 분류나 낸 사람이 틀렸으면 여기서 고치세요. 개인 결제였다면 갤럭시 내 자산 앱의 저녁 확인에서 개인으로 바꾸면 여기서도 빠져요.') : null,
        h('label', { class: 'field' }, h('span', {}, '금액'), h('div', { class: 'input-wrap' }, amount, h('span', { class: 'unit' }, '원'))),
        h('label', { class: 'field', style: { flexDirection: 'row', alignItems: 'center', gap: '10px', minHeight: '44px' } },
          refund, h('span', { style: { fontSize: '14px', fontWeight: '500', color: 'var(--ink)' } }, '환불·결제 취소예요 (남은 돈이 다시 늘어나요)')),
        h('label', { class: 'field' }, h('span', {}, '어디서'), merchant),
        h('fieldset', { class: 'field' }, h('legend', {}, '어디에 넣을까요'), category),
        h('fieldset', { class: 'field' }, h('legend', {}, '누가 냈나요'), payer),
        h('label', { class: 'field' }, h('span', {}, '날짜'), paidOn),
        errorBox,
        h('div', { class: 'dialog-actions' }, save),
      );

      if (editing) {
        const del = h('button', { class: 'btn btn-danger', type: 'button' }, '지우기');
        let armed = false;
        del.addEventListener('click', async () => {
          if (!armed) { armed = true; del.textContent = '한 번 더 누르면 지워요'; return; }
          const ok = await run(del, errorBox, () => handlers.deleteTransaction(tx.id), '지우지 못했어요. 인터넷 연결을 확인하세요.');
          if (ok) { done(); toast('내역을 지웠어요'); }
        });
        form.querySelector('.dialog-actions').prepend(del);
      }

      form.addEventListener('submit', async (e) => {
        e.preventDefault();
        const n = Number(digitsOnly(amount.value));
        if (!n) { errorBox.textContent = '금액을 넣어 주세요.'; amount.focus(); return; }
        if (!paidOn.value) { errorBox.textContent = '날짜를 골라 주세요.'; return; }
        const data = {
          amount: refund.checked ? -n : n,
          merchant: merchant.value.trim(),
          category: form.querySelector('input[name="category"]:checked')?.value || 'other',
          payerId: form.querySelector('input[name="payer"]:checked')?.value || defaultPayer,
          paidOn: paidOn.value,
        };
        const ok = await run(save, errorBox, () => (editing ? handlers.updateTransaction(tx.id, data) : handlers.addTransaction(data)),
          '저장하지 못했어요. 인터넷 연결을 확인하고 다시 해 보세요.');
        if (ok) { done(); toast(editing ? '고친 내용을 저장했어요' : '기록했어요'); }
      });

      if (!editing) setTimeout(() => amount.focus(), 60);
      return form;
    });
  }

  // ----- 두 사람 사이에 보낸 돈 -----

  function openTransferDialog(view, transfer = null) {
    const nameOf = (id) => view.members.find(m => m.id === id)?.name ?? '';
    if (transfer) {
      openDialog('보낸 돈', (done) => {
        const errorBox = h('p', { class: 'form-error', role: 'alert' });
        const del = h('button', { class: 'btn btn-danger', type: 'button' }, '지우기');
        let armed = false;
        del.addEventListener('click', async () => {
          if (!armed) { armed = true; del.textContent = '한 번 더 누르면 지워요'; return; }
          const ok = await run(del, errorBox, () => handlers.deleteTransfer(transfer.id), '지우지 못했어요. 인터넷 연결을 확인하세요.');
          if (ok) { done(); toast('보낸 돈 기록을 지웠어요'); }
        });
        return h('div', { class: 'dialog-form' },
          h('p', { class: 'transfer-big' }, wonKo(transfer.amount)),
          h('p', { class: 'hint' }, `${dateKo(transfer.sentOn, view.period.today)}, ${nameOf(transfer.fromMemberId)} → ${nameOf(transfer.toMemberId)}`),
          transfer.memo ? h('p', {}, transfer.memo) : null,
          errorBox,
          h('div', { class: 'dialog-actions' }, del),
        );
      });
      return;
    }

    const defaultDate = view.period.isCurrent ? view.period.today : view.period.end;
    const others = view.members.filter(m => m.id !== view.me?.id);
    const defaultFrom = (others[0] || view.members[0])?.id;
    openDialog('보낸 돈 기록', (done) => {
      const amount = h('input', { class: 'input input-amount', type: 'text', inputmode: 'numeric', autocomplete: 'off', placeholder: '0', 'aria-label': '금액' });
      amount.addEventListener('input', () => formatAmountInput(amount));
      const from = segmented('from', view.members.map((m, i) => ({ value: m.id, label: m.name, dot: memberStyle(i).background })), defaultFrom);
      const many = view.members.length > 2;
      const to = many ? segmented('to', view.members.map((m, i) => ({ value: m.id, label: m.name, dot: memberStyle(i).background })), view.me?.id) : null;
      const toText = h('p', { class: 'hint' });
      const fromId = () => from.querySelector('input:checked')?.value || defaultFrom;
      const toId = () => (many ? to.querySelector('input:checked')?.value : view.members.find(m => m.id !== fromId())?.id);
      const updateTo = () => { toText.textContent = many ? '' : `받은 사람: ${nameOf(toId())}`; };
      from.addEventListener('change', updateTo);
      updateTo();
      const sentOn = h('input', { class: 'input', type: 'date', required: true });
      sentOn.value = defaultDate;
      const memo = h('input', { class: 'input', type: 'text', maxlength: '100', placeholder: '예: 12월 생활비 반', autocomplete: 'off' });

      const errorBox = h('p', { class: 'form-error', role: 'alert' });
      const save = h('button', { class: 'btn btn-primary', type: 'submit' }, '기록하기');
      const form = h('form', { class: 'dialog-form', novalidate: true },
        h('p', { class: 'hint' }, '한 사람이 카드로 낸 공동생활비를 다른 사람이 계좌로 보내 나눴을 때 적어요. 남은 돈은 바뀌지 않고, 누가 얼마나 부담했는지만 맞춰져요.'),
        h('label', { class: 'field' }, h('span', {}, '금액'), h('div', { class: 'input-wrap' }, amount, h('span', { class: 'unit' }, '원'))),
        h('fieldset', { class: 'field' }, h('legend', {}, '누가 보냈나요'), from),
        many ? h('fieldset', { class: 'field' }, h('legend', {}, '누가 받았나요'), to) : toText,
        h('label', { class: 'field' }, h('span', {}, '보낸 날'), sentOn),
        h('label', { class: 'field' }, h('span', {}, '메모 (없어도 돼요)'), memo),
        errorBox,
        h('div', { class: 'dialog-actions' }, save),
      );
      form.addEventListener('submit', async (e) => {
        e.preventDefault();
        const n = Number(digitsOnly(amount.value));
        if (!n) { errorBox.textContent = '금액을 넣어 주세요.'; amount.focus(); return; }
        if (!sentOn.value) { errorBox.textContent = '보낸 날을 골라 주세요.'; return; }
        if (fromId() === toId()) { errorBox.textContent = '보낸 사람과 받은 사람이 같아요.'; return; }
        const ok = await run(save, errorBox, () => handlers.addTransfer({
          amount: n, fromMemberId: fromId(), toMemberId: toId(), sentOn: sentOn.value, memo: memo.value.trim(),
        }), '기록하지 못했어요. 인터넷 연결을 확인하고 다시 해 보세요.');
        if (ok) { done(); toast('보낸 돈을 기록했어요'); }
      });
      setTimeout(() => amount.focus(), 60);
      return form;
    });
  }

  // ----- 품목 보기 (수집 폰이 붙인 영수증·주문) -----

  function openReceiptDialog(view, tx, receipt) {
    const paper = PAPER[receipt.source] || null;
    const dialog = openDialog(tx.merchant || '이름 없는 지출', (done) => {
      const lines = receipt.lines || [];
      const goods = lines.filter(l => l.kind === 'item');
      const attached = new Map(); // 품목 줄 번호 → 그 품목에 붙은 할인 줄들
      const loose = [];          // 품목에 붙지 않은 할인·배송비·끝전
      for (const l of lines) {
        if (l.kind === 'item') continue;
        if (l.kind === 'discount' && l.appliesTo && goods.some(g => g.lineNo === l.appliesTo)) {
          if (!attached.has(l.appliesTo)) attached.set(l.appliesTo, []);
          attached.get(l.appliesTo).push(l);
        } else {
          loose.push(l);
        }
      }
      const attachedSum = [...attached.values()].flat().reduce((a, l) => a + l.amount, 0);

      const when = seoulTime(receipt.purchasedAt);
      const payer = view.members.find(m => m.id === tx.payerId)?.name;
      const meta = [
        when ? `${dateKo(when.date, view.period.today)} ${when.time}` : dateKo(tx.paidOn, view.period.today),
        payer, CATEGORY_LABEL[tx.category],
      ].filter(Boolean).join(', ');
      const from = paper || `${STORE_NAME[receipt.source] || '쇼핑 앱'} 주문 상세`;
      // 종이 영수증에는 가게 이름이 이미 찍혀 있다
      const otherSeller = !paper && receipt.storeLabel && receipt.storeLabel !== tx.merchant;
      const withPics = receipt.photoCount > 0 || goods.some(g => g.photo);

      const itemList = () => h('ul', { class: `r-items${withPics ? ' has-pics' : ''}` }, goods.map(g => {
        const qty = g.unitPrice != null && g.quantity != null ? `${nf.format(g.unitPrice)}원 × ${nf.format(g.quantity)}` : null;
        const href = searchUrl(receipt.source, g.name);
        return h('li', { class: 'r-item' },
          withPics ? photo(g, 'pic-l') : null,
          h('div', { class: 'r-item-main' },
            h('span', { class: 'r-name' }, g.name),
            qty ? h('span', { class: 'r-qty' }, qty) : null,
            // 갤럭시 앱은 새 창 대신 휴대폰의 브라우저나 쇼핑 앱으로 넘긴다
            href ? h('a', { class: 'r-link', href, target: IN_APP ? null : '_blank', rel: 'noopener noreferrer', 'aria-label': `${g.name}, ${SEARCH_NAME[receipt.source]}에서 찾기` }, `${SEARCH_NAME[receipt.source]}에서 찾기`) : null,
          ),
          h('span', { class: 'r-price' }, `${nf.format(g.amount)}원`),
          (attached.get(g.lineNo) || []).map(d => h('div', { class: 'r-dc' }, h('span', {}, d.name), h('span', {}, `−${nf.format(Math.abs(d.amount))}원`))),
        );
      }));

      // 마트 영수증: 종이에 찍힌 순서 그대로 품목, 단가, 수량, 금액
      const minus = (n) => `${n < 0 ? '−' : ''}${nf.format(Math.abs(n))}`;
      const paperSheet = () => h('div', { class: 'paper' },
        h('p', { class: 'p-shop' }, receipt.storeLabel || tx.merchant),
        when ? h('p', { class: 'p-when' }, `${when.date.replaceAll('-', '. ')}. ${when.time}`) : null,
        h('table', { class: 'p-table' },
          h('thead', {}, h('tr', {}, ['품목', '단가', '수량', '금액'].map(t => h('th', { scope: 'col' }, t)))),
          h('tbody', {}, goods.map(g => [
            h('tr', {},
              h('td', {}, g.name),
              h('td', {}, g.unitPrice != null ? nf.format(g.unitPrice) : ''),
              h('td', {}, g.quantity != null ? nf.format(g.quantity) : ''),
              h('td', {}, nf.format(g.amount)),
            ),
            (attached.get(g.lineNo) || []).map(d => h('tr', { class: 'p-dc' }, h('td', { colspan: '3' }, d.name), h('td', {}, minus(d.amount)))),
          ])),
        ),
        h('div', { class: 'p-foot' },
          h('div', {}, h('span', {}, '상품 합계'), h('span', {}, nf.format(receipt.itemsTotal))),
          attachedSum ? h('div', {}, h('span', {}, '품목 할인'), h('span', {}, minus(attachedSum))) : null,
          loose.map(l => h('div', {}, h('span', {}, l.name), h('span', {}, minus(l.amount)))),
          h('div', { class: 'p-total' }, h('span', {}, '결제금액'), h('span', {}, `${nf.format(receipt.paidAmount)}원`)),
        ),
      );

      const sumRow = (name, amount, cls) => h('div', { class: cls || '' }, h('span', {}, name),
        h('span', {}, `${amount < 0 ? '−' : ''}${nf.format(Math.abs(amount))}원`));
      const sum = () => h('div', { class: 'r-sum' },
        sumRow('상품 합계', receipt.itemsTotal),
        attachedSum ? sumRow('품목 할인', attachedSum) : null,
        loose.map(l => sumRow(l.name, l.amount)),
        sumRow('결제금액', receipt.paidAmount, 'total'),
      );

      const kind = paper ? '영수증' : '주문';
      const matches = receipt.paidAmount === tx.amount;
      const check = matches
        ? h('p', { class: 'r-check' }, `${kind} 결제금액과 이 내역의 금액이 같아요. 남은 돈은 결제금액으로 셉니다.`)
        : h('p', { class: 'r-check is-off' }, `이 내역은 ${nf.format(tx.amount)}원인데 ${kind}은 ${nf.format(receipt.paidAmount)}원이에요. 내역을 고쳤다면 품목을 지우세요.`);

      const errorBox = h('p', { class: 'form-error', role: 'alert' });
      const edit = h('button', { class: 'btn btn-quiet', type: 'button' }, '내역 고치기');
      edit.addEventListener('click', () => { done(); openTxDialog(view, tx); });
      const drop = h('button', { class: 'btn btn-danger', type: 'button' }, '품목 지우기');
      let armed = false;
      drop.addEventListener('click', async () => {
        if (!armed) { armed = true; drop.textContent = '한 번 더 누르면 지워요'; return; }
        const ok = await run(drop, errorBox, () => handlers.dismissReceipt(tx.id), '지우지 못했어요. 인터넷 연결을 확인하세요.');
        if (ok) { done(); toast('품목을 지웠어요. 결제 내역은 그대로예요'); }
      });

      return h('div', { class: 'receipt' },
        h('div', { class: 'r-head' },
          h('p', { class: 'r-amount' }, `${nf.format(tx.amount)}원`),
          h('p', { class: 'r-meta' }, meta),
          otherSeller ? h('p', { class: 'r-meta' }, `판매처 ${receipt.storeLabel}`) : null,
          h('span', { class: 'r-src' }, `${from}에서 가져옴, 품목 ${goods.length}개`),
        ),
        paper ? paperSheet() : [itemList(), sum()],
        check,
        errorBox,
        h('div', { class: 'dialog-actions' }, edit, drop),
        h('p', { class: 'hint' }, '품목을 지워도 결제 내역은 남아요. 수집 폰도 이 결제의 품목을 다시 가져오지 않아요.'),
      );
    });
    if (paper) dialog.classList.add('is-paper');
  }

  /** 설정의 수집 폰 한 대: 마지막 소식과 가게별 상태 */
  function tabletCard(d, view, offBtn) {
    const st = d.status && typeof d.status === 'object' ? d.status : null;
    const heardAt = d.statusAt || d.lastUsedAt;
    const quiet = !heardAt || Date.now() - new Date(heardAt).getTime() > COLLECTOR_QUIET_MS;
    const who = view.members.find(m => m.id === d.memberId)?.name;
    const last = heardAt ? `마지막 소식 ${agoKo(heardAt, view.period.today)}` : '아직 소식 없음';
    const counts = [];
    if (st && Number(st.pending) > 0) counts.push(`품목 기다리는 결제 ${nf.format(st.pending)}건`);
    if (st && Number(st.unreadable) > 0) counts.push(`못 읽은 결제 ${nf.format(st.unreadable)}건`);

    const stores = st?.stores && typeof st.stores === 'object' ? st.stores : {};
    const keys = STORE_ORDER.filter(k => stores[k]);
    const storeList = keys.length
      ? h('ul', { class: 'store-list' }, keys.map(k => {
        const s = stores[k] || {};
        const state = s.state === 'not_ready' || !STORE_STATE[s.state] ? 'not_ready' : (s.enabled === false ? 'disabled' : s.state);
        // 한 번도 성공한 적이 없으면 '잘 읽고 있어요'라고 하지 않는다
        const untried = state === 'ok' && !s.last_ok_at;
        const tone = untried ? 'off' : state === 'ok' ? 'ok' : (state === 'disabled' || state === 'not_ready' ? 'off' : 'warn');
        const okAt = s.last_ok_at ? `, 마지막 성공 ${agoKo(s.last_ok_at, view.period.today)}` : '';
        return h('li', { class: `store is-${tone}` },
          h('span', { class: 'store-dot', 'aria-hidden': 'true' }),
          h('span', { class: 'store-name' }, STORE_NAME[k]),
          h('span', { class: 'store-state' }, untried ? '아직 가져온 품목이 없어요' : STORE_STATE[state] + (state === 'ok' ? okAt : '')),
        );
      }))
      : null;

    return h('li', { class: 'device device-tablet' },
      h('div', { class: 'device-row' },
        h('div', { class: 'device-main' }, h('b', {}, d.label || '연결된 수집 폰'), h('span', {}, [who, last].filter(Boolean).join(', '))),
        offBtn,
      ),
      quiet && heardAt ? h('p', { class: 'device-warn' }, '수집 폰이 2시간 넘게 소식이 없어요. 전원, 와이파이, 수집기 앱이 켜져 있는지 확인하세요.') : null,
      st?.screen_locked === true ? h('p', { class: 'device-warn' }, '수집 폰에 화면 잠금이 걸려 있어 쇼핑 앱을 열지 못했어요. 수집 폰의 설정 → 잠금 화면 → 화면 잠금 방식을 ‘없음’으로 바꿔 주세요.') : null,
      !heardAt ? h('p', { class: 'hint' }, '코드를 붙여 넣고 수집기 앱에서 접근성 권한을 켜면 여기에 가게별 상태가 보여요.') : null,
      counts.length ? h('p', { class: 'device-counts' }, counts.join(', ')) : null,
      storeList,
    );
  }

  function openSettings(view) {
    openDialog('설정', (done) => {
      const st = view.settings;
      const total = h('input', { class: 'input', type: 'text', inputmode: 'numeric', autocomplete: 'off' });
      total.value = nf.format(st.totalBudget);
      total.addEventListener('input', () => formatAmountInput(total));
      const grocery = h('input', { class: 'input', type: 'text', inputmode: 'numeric', autocomplete: 'off' });
      grocery.value = nf.format(st.groceryBudget);
      grocery.addEventListener('input', () => formatAmountInput(grocery));
      const startDay = h('select', { class: 'input' },
        Array.from({ length: 28 }, (_, i) => h('option', { value: i + 1, selected: st.monthStartDay === i + 1 }, i === 0 ? '매달 1일 (달력대로)' : `매달 ${i + 1}일`)));

      const otherHint = h('p', { class: 'hint' });
      const updateHint = () => {
        const t = Number(digitsOnly(total.value));
        const g = Number(digitsOnly(grocery.value));
        otherHint.textContent = g > t ? '장보기 예산이 전체보다 커요.' : `장보기는 전체 안에 들어가요. 그 밖의 생활비는 ${wonKo(t - g)}이에요.`;
      };
      total.addEventListener('input', updateHint);
      grocery.addEventListener('input', updateHint);
      updateHint();

      const budgetError = h('p', { class: 'form-error', role: 'alert' });
      const saveBudget = h('button', { class: 'btn btn-primary', type: 'submit' }, '예산 저장');
      const budgetForm = h('form', { class: 'dialog-form', style: { paddingBottom: '8px' }, novalidate: true },
        h('div', { class: 'grid-2' },
          h('label', { class: 'field' }, h('span', {}, '한 달 전체'), total),
          h('label', { class: 'field' }, h('span', {}, '그중 장보기'), grocery),
        ),
        otherHint,
        h('label', { class: 'field' }, h('span', {}, '한 달이 시작하는 날'), startDay),
        budgetError,
        h('div', { class: 'dialog-actions' }, saveBudget),
      );
      budgetForm.addEventListener('submit', async (e) => {
        e.preventDefault();
        const t = Number(digitsOnly(total.value));
        const g = Number(digitsOnly(grocery.value));
        if (!t) { budgetError.textContent = '전체 예산을 넣어 주세요.'; return; }
        if (g > t) { budgetError.textContent = '장보기 예산은 전체 예산보다 클 수 없어요.'; return; }
        const ok = await run(saveBudget, budgetError, () => handlers.saveSettings({ totalBudget: t, groceryBudget: g, monthStartDay: Number(startDay.value) }));
        if (ok) toast('예산을 저장했어요');
      });

      // 연결 코드 만들기 (갤럭시 카드 알림용 / 품목 수집 폰용)
      function codeMaker({ kind, label, buttonText, pasteHint, copiedText }) {
        const errorBox = h('p', { class: 'form-error', role: 'alert' });
        const area = h('div', { class: 'code-area' });
        const make = h('button', { class: 'btn btn-quiet btn-block', type: 'button' }, buttonText);
        make.addEventListener('click', async () => {
          let code = '';
          const ok = await run(make, errorBox, async () => { code = await handlers.createDeviceCode({ label, kind }); });
          if (!ok || !code) return;
          const copy = h('button', { class: 'btn btn-primary btn-block', type: 'button' }, '코드 복사');
          copy.addEventListener('click', async () => {
            try {
              await navigator.clipboard.writeText(code);
              toast(copiedText);
            } catch {
              toast('복사하지 못했어요. 코드를 길게 눌러 직접 복사하세요', 'error');
            }
          });
          area.replaceChildren(
            h('div', { class: 'code-box', 'aria-label': '연결 코드' }, code),
            copy,
            h('p', { class: 'hint' }, `${pasteHint} 이 창을 닫으면 코드는 다시 볼 수 없어요. 잃어버리면 새로 만들면 돼요.`),
          );
          make.hidden = true;
        });
        return { nodes: [make, area], errorBox };
      }

      function offButton(d, errorBox) {
        const off = h('button', { class: 'btn btn-danger', type: 'button' }, '끊기');
        let armed = false;
        off.addEventListener('click', async () => {
          if (!armed) { armed = true; off.textContent = '정말 끊기'; return; }
          const ok = await run(off, errorBox, () => handlers.revokeDevice(d.id));
          if (ok) { toast('연결을 끊었어요'); done(); }
        });
        return off;
      }

      const active = (view.devices || []).filter(d => !d.revoked);
      const phones = active.filter(d => d.kind !== 'collector');
      const tablets = active.filter(d => d.kind === 'collector');

      // 갤럭시 자동 입력
      const phoneCode = codeMaker({
        kind: 'card', label: '공동생활비 앱 (갤럭시)', buttonText: '연결 코드 만들기',
        pasteHint: '갤럭시 공동생활비 앱의 설정에서 "코드로 연결하기"를 눌러 붙여 넣으세요.',
        copiedText: '복사했어요. 공동생활비 앱에 붙여 넣으세요',
      });
      const phoneList = phones.length
        ? h('ul', { class: 'device-list' }, phones.map(d => {
          const who = view.members.find(m => m.id === d.memberId)?.name;
          const last = d.lastUsedAt ? `마지막으로 받은 때 ${dateKo(seoulTime(d.lastUsedAt)?.date, view.period.today)}` : '아직 받은 결제 없음';
          const waiting = Number.isInteger(d.status?.pending_review) && d.status.pending_review > 0 ? `안 정한 결제 ${nf.format(d.status.pending_review)}건` : null;
          return h('li', { class: 'device' },
            h('div', { class: 'device-main' }, h('b', {}, d.label || '연결된 기기'), h('span', {}, [who, last, waiting].filter(Boolean).join(', '))),
            offButton(d, phoneCode.errorBox),
          );
        }))
        : h('p', { class: 'hint' }, '아직 연결된 갤럭시가 없어요.');

      // 품목 수집 폰
      const tabletCode = codeMaker({
        kind: 'collector', label: '구매 내역 수집 폰', buttonText: '수집 폰 연결 코드 만들기',
        pasteHint: '수집 폰의 구매 내역 수집기 앱 첫 화면에 붙여 넣으세요.',
        copiedText: '복사했어요. 수집 폰의 수집기 앱에 붙여 넣으세요',
      });
      const tabletList = tablets.length
        ? h('ul', { class: 'device-list' }, tablets.map(d => tabletCard(d, view, offButton(d, tabletCode.errorBox))))
        : h('p', { class: 'hint' }, '아직 연결된 수집 폰이 없어요.');

      const signOut = h('button', { class: 'btn btn-quiet btn-block', type: 'button' }, '로그아웃');
      signOut.addEventListener('click', async () => {
        const ok = await run(signOut, null, () => handlers.signOut());
        if (ok) done();
      });

      return h('div', {},
        budgetForm,
        h('div', { class: 'dialog-form', style: { paddingTop: '0' } },
          h('hr', { class: 'divider' }),
          h('h3', { class: 'section-title' }, '갤럭시 자동 입력'),
          h('p', { class: 'hint' }, '갤럭시의 공동생활비 앱이 카드 결제마다 공동생활비인지 정해서 공동만 이 가계부에 넣어요. 개인 결제는 갤럭시에만 남아요. 앱의 설정에서 "이 폰 연결하기"를 누르면 바로 연결돼요. 그게 안 될 때만 연결 코드를 만들어 붙여 넣으세요.'),
          phoneList,
          ...phoneCode.nodes,
          phoneCode.errorBox,
          h('hr', { class: 'divider' }),
          h('h3', { class: 'section-title' }, '품목 수집 폰'),
          h('p', { class: 'hint' }, '집에 둔 수집 폰이 쇼핑 앱의 영수증·주문 상세를 열어 품목을 그 결제 밑에 붙여요. 온라인 주문은 상품 사진도 함께 붙여요. 수집 폰은 최근 35일 결제의 금액·시각·가게 이름만 읽고, 품목을 붙이는 것 말고는 내역을 바꾸지 못해요. 저녁 8시 30분에는 flex에서 내 출퇴근 시각을 읽어 갤럭시 앱에 넘겨요. 근무 기록은 이 웹앱에 보이지 않아요.'),
          tabletList,
          ...tabletCode.nodes,
          tabletCode.errorBox,
          h('hr', { class: 'divider' }),
          h('p', { class: 'hint' }, `${view.me?.name || ''} 계정으로 들어와 있어요.`),
          signOut,
        ),
      );
    });
  }

  return { showLoading, showConfigMissing, showLogin, showNotMember, render, toast };
}
