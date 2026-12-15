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
    const rows = view.summary.byMember.map(b => ({
      ...b,
      index: memberIndex.get(b.memberId) ?? 0,
      name: view.members.find(m => m.id === b.memberId)?.name ?? '',
    }));
    const sum = rows.reduce((a, r) => a + Math.max(0, r.spent), 0);
    const label = rows.map(r => `${r.name} ${wonKo(r.spent)}`).join(', ');
    return h('section', { class: 'split' },
      h('h2', {}, '누가 얼마나 냈나'),
      h('div', { class: 'split-bar', role: 'img', 'aria-label': sum ? label : '아직 낸 돈이 없어요' },
        sum ? rows.filter(r => r.spent > 0).map(r => h('div', { style: { flexGrow: String(r.spent), ...{ background: memberStyle(r.index).background } } })) : null,
      ),
      h('div', { class: 'split-legend', 'aria-hidden': 'true' },
        rows.map(r => h('div', {},
          h('span', { class: 'dot', style: { background: memberStyle(r.index).background } }),
          h('span', {}, `${r.name} `, h('b', {}, wonKo(r.spent))),
        )),
      ),
    );
  }

  function sheetSection(ctx) {
    const { view } = ctx;
    const txs = view.transactions;
    const list = txs.length
      ? h('ul', { class: 'tx-list' }, txs.map(t => h('li', {}, txRow(t, ctx))))
      : h('div', { class: 'empty' },
        h('b', {}, view.period.isCurrent ? '이번 기간 내역이 아직 없어요' : '이 기간에는 내역이 없어요'),
        view.period.isCurrent ? '공동생활비 카드로 결제하면 갤럭시 앱이 알아서 넣어요. 아이폰으로 낸 돈은 아래 버튼으로 기록하세요.' : null,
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
    const btn = h('button', { class: 'tx', type: 'button', 'aria-label': `${t.merchant || '이름 없는 지출'} ${refund ? '환불' : ''} ${wonKo(Math.abs(t.amount))}, ${memberName.get(t.payerId) || ''}, 고치기` },
      h('span', { class: 'who', style: memberStyle(idx), 'aria-hidden': 'true' }, shortName(memberName.get(t.payerId) || '?')),
      h('span', { class: 'tx-main', 'aria-hidden': 'true' },
        h('span', { class: 'tx-merchant' }, t.merchant || '이름 없는 지출'),
        h('span', { class: 'tx-meta' },
          metaParts.filter(Boolean).join(', '),
          t.source === 'auto' ? h('span', { class: 'auto', title: '카드 알림으로 자동 입력' }, ',', icon('bolt', 12), '카드 알림') : null,
        ),
      ),
      h('span', { class: `tx-amount${refund ? ' refund' : ''}`, 'aria-hidden': 'true' }, refund ? `+${nf.format(-t.amount)}` : `−${nf.format(t.amount)}`),
    );
    btn.addEventListener('click', () => openTxDialog(view, t));
    return btn;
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
        editing && tx.source === 'auto' ? h('p', { class: 'hint' }, '공동생활비 카드 알림으로 갤럭시 앱이 넣은 내역이에요. 분류나 낸 사람이 틀렸으면 여기서 고치세요.') : null,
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

      // 갤럭시 연결
      const deviceError = h('p', { class: 'form-error', role: 'alert' });
      const codeArea = h('div', { style: { display: 'flex', flexDirection: 'column', gap: '10px' } });
      const makeCode = h('button', { class: 'btn btn-quiet btn-block', type: 'button' }, '연결 코드 만들기');
      makeCode.addEventListener('click', async () => {
        let code = '';
        const ok = await run(makeCode, deviceError, async () => { code = await handlers.createDeviceCode({ label: '갤럭시 내 자산 앱' }); });
        if (!ok || !code) return;
        const copy = h('button', { class: 'btn btn-primary btn-block', type: 'button' }, '코드 복사');
        copy.addEventListener('click', async () => {
          try {
            await navigator.clipboard.writeText(code);
            toast('복사했어요. 내 자산 앱에 붙여 넣으세요');
          } catch {
            toast('복사하지 못했어요. 코드를 길게 눌러 직접 복사하세요', 'error');
          }
        });
        codeArea.replaceChildren(
          h('div', { class: 'code-box', 'aria-label': '연결 코드' }, code),
          copy,
          h('p', { class: 'hint' }, '갤럭시의 내 자산 앱 → 설정 → 공동생활비 가계부 연결에 붙여 넣으세요. 이 창을 닫으면 코드는 다시 볼 수 없어요. 잃어버리면 새로 만들면 돼요.'),
        );
        makeCode.hidden = true;
      });

      const active = (view.devices || []).filter(d => !d.revoked);
      const deviceList = active.length
        ? h('ul', { class: 'device-list' }, active.map(d => {
          const off = h('button', { class: 'btn btn-danger', type: 'button' }, '끊기');
          let armed = false;
          off.addEventListener('click', async () => {
            if (!armed) { armed = true; off.textContent = '정말 끊기'; return; }
            const ok = await run(off, deviceError, () => handlers.revokeDevice(d.id));
            if (ok) { toast('연결을 끊었어요'); done(); }
          });
          const who = view.members.find(m => m.id === d.memberId)?.name;
          const last = d.lastUsedAt ? `마지막으로 받은 때 ${dateKo(String(d.lastUsedAt).slice(0, 10), view.period.today)}` : '아직 받은 결제 없음';
          return h('li', { class: 'device' },
            h('div', { class: 'device-main' }, h('b', {}, d.label || '연결된 기기'), h('span', {}, [who, last].filter(Boolean).join(', '))),
            off,
          );
        }))
        : h('p', { class: 'hint' }, '아직 연결된 갤럭시가 없어요.');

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
          h('p', { class: 'hint' }, '공동생활비 카드로 결제하면 갤럭시의 내 자산 앱이 이 가계부에 바로 넣어요. 연결 코드를 만들어 그 앱에 한 번 붙여 넣으면 돼요.'),
          deviceList,
          makeCode,
          codeArea,
          deviceError,
          h('hr', { class: 'divider' }),
          h('p', { class: 'hint' }, `${view.me?.name || ''} 계정으로 들어와 있어요.`),
          signOut,
        ),
      );
    });
  }

  return { showLoading, showConfigMissing, showLogin, showNotMember, render, toast };
}
