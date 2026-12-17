const DAY_MS = 24 * 60 * 60 * 1000;

function parseDay(iso) {
  if (typeof iso !== 'string' || !/^\d{4}-\d{2}-\d{2}$/.test(iso) || iso.startsWith('0000-')) {
    throw new Error('날짜를 YYYY-MM-DD 형식으로 입력해 주세요.');
  }
  const date = new Date(`${iso}T00:00:00.000Z`);
  if (!Number.isFinite(date.getTime()) || date.toISOString().slice(0, 10) !== iso) {
    throw new Error('실제로 존재하는 날짜를 입력해 주세요.');
  }
  return date;
}

function dayString(date) {
  if (!Number.isFinite(date.getTime())) throw new Error('계산할 수 없는 날짜입니다.');
  const iso = date.toISOString().slice(0, 10);
  parseDay(iso);
  return iso;
}

export function todayInSeoul(now = new Date()) {
  const parts = new Intl.DateTimeFormat('en-US', {
    timeZone: 'Asia/Seoul', year: 'numeric', month: '2-digit', day: '2-digit',
  }).formatToParts(now);
  const values = Object.fromEntries(parts.map(({ type, value }) => [type, value]));
  return `${values.year.padStart(4, '0')}-${values.month}-${values.day}`;
}

export function periodFor(todayISO, monthStartDay, offset = 0) {
  const today = parseDay(todayISO);
  if (!Number.isInteger(monthStartDay) || monthStartDay < 1 || monthStartDay > 28) {
    throw new Error('예산 시작일은 1일부터 28일 사이여야 합니다.');
  }
  if (!Number.isSafeInteger(offset)) throw new Error('기간 이동 값이 올바르지 않습니다.');

  const startDate = new Date(today);
  startDate.setUTCDate(monthStartDay);
  startDate.setUTCMonth(startDate.getUTCMonth() + (today.getUTCDate() < monthStartDay ? -1 : 0) + offset);
  const endDate = new Date(startDate);
  endDate.setUTCMonth(endDate.getUTCMonth() + 1);
  endDate.setUTCDate(endDate.getUTCDate() - 1);

  const start = dayString(startDate);
  const end = dayString(endDate);
  const isCurrent = start <= todayISO && todayISO <= end;
  const label = monthStartDay === 1
    ? `${startDate.getUTCMonth() + 1}월`
    : `${startDate.getUTCMonth() + 1}월 ${monthStartDay}일 ~ ${endDate.getUTCMonth() + 1}월 ${endDate.getUTCDate()}일`;

  return {
    label, start, end, today: todayISO, isCurrent,
    daysLeft: isCurrent ? Math.round((endDate - today) / DAY_MS) + 1 : 0,
  };
}

export function summarize(transactions, settings, members, period, transfers = []) {
  let totalSpent = 0;
  let grocerySpent = 0;
  const byId = new Map(members.map(({ id }) => [id, { memberId: id, paid: 0, sent: 0, received: 0 }]));
  for (const { amount, category, payerId } of transactions) {
    totalSpent += amount;
    if (category === 'grocery') grocerySpent += amount;
    if (byId.has(payerId)) byId.get(payerId).paid += amount;
  }
  for (const { amount, fromMemberId, toMemberId, sentOn } of transfers) {
    if (!(sentOn >= period.start && sentOn <= period.end)) continue;
    if (byId.has(fromMemberId)) byId.get(fromMemberId).sent += amount;
    if (byId.has(toMemberId)) byId.get(toMemberId).received += amount;
  }
  const bucket = (budget, spent) => ({ budget, spent, left: budget - spent });
  const total = bucket(settings.totalBudget, totalSpent);
  return {
    total,
    grocery: bucket(settings.groceryBudget, grocerySpent),
    other: bucket(settings.totalBudget - settings.groceryBudget, totalSpent - grocerySpent),
    byMember: members.map(({ id }) => {
      const member = byId.get(id);
      return { ...member, spent: member.paid + member.sent - member.received };
    }),
    perDayLeft: period.isCurrent && period.daysLeft > 0
      ? Math.floor(Math.max(0, total.left) / period.daysLeft)
      : null,
  };
}
