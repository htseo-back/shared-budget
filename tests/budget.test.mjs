import test from 'node:test';
import assert from 'node:assert/strict';
import { periodFor, summarize, todayInSeoul } from '../docs/js/budget.js';

const cases = [
  ['1일 시작', '2026-12-14', 1, 0, '2026-12-01', '2026-12-31', 18, '12월'],
  ['월 첫날', '2026-12-01', 1, 0, '2026-12-01', '2026-12-31', 31, '12월'],
  ['월 마지막 날 포함', '2026-12-31', 1, 0, '2026-12-01', '2026-12-31', 1, '12월'],
  ['25일 시작 직전', '2026-12-24', 25, 0, '2026-11-25', '2026-12-24', 1, '11월 25일 ~ 12월 24일'],
  ['25일 시작과 연말', '2026-12-25', 25, 0, '2026-12-25', '2027-01-24', 31, '12월 25일 ~ 1월 24일'],
  ['연초 이전 연도', '2027-01-01', 25, 0, '2026-12-25', '2027-01-24', 24, '12월 25일 ~ 1월 24일'],
  ['평년 2월', '2027-02-01', 1, 0, '2027-02-01', '2027-02-28', 28, '2월'],
  ['윤년 2월', '2028-02-28', 1, 0, '2028-02-01', '2028-02-29', 2, '2월'],
  ['2월 28일 시작', '2027-02-28', 28, 0, '2027-02-28', '2027-03-27', 28, '2월 28일 ~ 3월 27일'],
  ['이전 달 offset', '2027-01-10', 1, -1, '2026-12-01', '2026-12-31', 0, '12월'],
  ['다음 달 offset', '2026-12-10', 1, 1, '2027-01-01', '2027-01-31', 0, '1월'],
  ['25일 이전 기간', '2026-12-14', 25, -1, '2026-10-25', '2026-11-24', 0, '10월 25일 ~ 11월 24일'],
  ['25일 다음 기간', '2026-12-14', 25, 1, '2026-12-25', '2027-01-24', 0, '12월 25일 ~ 1월 24일'],
];
for (const [name, today, day, offset, start, end, daysLeft, label] of cases) {
  test(name, () => {
    assert.deepEqual(periodFor(today, day, offset), {
      label, start, end, today, isCurrent: daysLeft > 0, daysLeft,
    });
  });
}

test('서울 자정 경계는 실행 환경 시간대와 무관하다', () => {
  assert.equal(todayInSeoul(new Date('2026-12-14T14:59:59Z')), '2026-12-14');
  assert.equal(todayInSeoul(new Date('2026-12-14T15:00:00Z')), '2026-12-15');
  assert.equal(todayInSeoul(new Date('2026-12-31T15:00:00Z')), '2027-01-01');
});

test('실제 날짜, 시작일, 정수 offset을 검증한다', () => {
  for (const date of ['2026-02-29', '2026-04-31', '2026-1-01', '2026-13-01', '0000-01-01', '']) {
    assert.throws(() => periodFor(date, 1), /날짜/);
  }
  for (const day of [0, 29, 1.5, '1', NaN]) {
    assert.throws(() => periodFor('2026-12-14', day), /시작일/);
  }
  assert.throws(() => periodFor('2026-12-14', 1, 0.5), /기간 이동/);
});

const settings = { totalBudget: 700000, groceryBudget: 400000, monthStartDay: 1 };
const members = [{ id: 'b', name: '둘' }, { id: 'a', name: '하나' }, { id: 'c', name: '셋' }];
const period = periodFor('2026-12-14', 1);

test('취소를 합산하고 장보기는 전체 예산에 포함되며 결제자 순서와 0원을 보존한다', () => {
  const transactions = [
    { amount: 150000, category: 'grocery', payerId: 'a' },
    { amount: -20000, category: 'grocery', payerId: 'a' },
    { amount: 30000, category: 'other', payerId: 'b' },
    { amount: -10000, category: 'other', payerId: 'b' },
  ];
  assert.deepEqual(summarize(transactions, settings, members, period), {
    total: { budget: 700000, spent: 150000, left: 550000 },
    grocery: { budget: 400000, spent: 130000, left: 270000 },
    other: { budget: 300000, spent: 20000, left: 280000 },
    byMember: [
      { memberId: 'b', spent: 20000, paid: 20000, sent: 0, received: 0 },
      { memberId: 'a', spent: 130000, paid: 130000, sent: 0, received: 0 },
      { memberId: 'c', spent: 0, paid: 0, sent: 0, received: 0 },
    ],
    perDayLeft: 30555,
  });
});

test('빈 장부도 모든 결제자의 0원과 예산을 보여 준다', () => {
  const result = summarize([], settings, members, period);
  assert.equal(result.total.left, 700000);
  assert.equal(result.other.budget, 300000);
  assert.deepEqual(result.byMember, members.map(({ id }) => ({ memberId: id, spent: 0, paid: 0, sent: 0, received: 0 })));
  assert.equal(result.perDayLeft, Math.floor(700000 / 18));
});

test('예산 초과 left는 음수이고 하루 잔액은 0원이다', () => {
  const result = summarize([
    { amount: 500000, category: 'grocery', payerId: 'a' },
    { amount: 400000, category: 'other', payerId: 'b' },
  ], settings, members, period);
  assert.equal(result.total.left, -200000);
  assert.equal(result.grocery.left, -100000);
  assert.equal(result.other.left, -100000);
  assert.equal(result.perDayLeft, 0);
});

test('취소만 있는 달은 순지출 음수도 그대로 보존한다', () => {
  const result = summarize([{ amount: -5000, category: 'grocery', payerId: 'a' }], settings, members, period);
  assert.equal(result.total.spent, -5000);
  assert.equal(result.total.left, 705000);
  assert.equal(result.byMember[1].spent, -5000);
});

test('과거와 미래 기간의 하루 잔액은 null이다', () => {
  for (const offset of [-1, 1]) {
    const result = summarize([], settings, members, periodFor('2026-12-14', 1, offset));
    assert.equal(result.perDayLeft, null);
  }
});

test('송금은 두 사람의 실제 부담액만 조정하고 지출·예산·하루 잔액에는 더하지 않는다', () => {
  const transactions = [
    { amount: 400000, category: 'grocery', payerId: 'a' },
    { amount: 150000, category: 'other', payerId: 'a' },
    { amount: 50000, category: 'other', payerId: 'b' },
  ];
  const transfers = [{ amount: 250000, fromMemberId: 'b', toMemberId: 'a', sentOn: '2026-12-14' }];
  const original = structuredClone({ transactions, transfers });
  const { byMember, ...totals } = summarize(transactions, settings, members, period, transfers);
  assert.deepEqual(byMember, [
    { memberId: 'b', paid: 50000, sent: 250000, received: 0, spent: 300000 },
    { memberId: 'a', paid: 550000, sent: 0, received: 250000, spent: 300000 },
    { memberId: 'c', paid: 0, sent: 0, received: 0, spent: 0 },
  ]);
  const { byMember: withoutTransfers, ...expectedTotals } = summarize(transactions, settings, members, period);
  assert.deepEqual(totals, expectedTotals);
  assert.equal(totals.total.spent, 600000);
  assert.deepEqual({ transactions, transfers }, original);
});

test('기간 밖 송금은 제외하고 시작·끝 날짜와 여러 양방향 송금을 합산한다', () => {
  const customPeriod = periodFor('2026-12-14', 25);
  const transfer = { amount: 100, fromMemberId: 'a', toMemberId: 'b' };
  const result = summarize([], settings, members, customPeriod, [
    { ...transfer, sentOn: '2026-11-24', amount: 9000 },
    { ...transfer, sentOn: '2026-11-25' },
    { ...transfer, sentOn: '2026-12-24', amount: 200 },
    { ...transfer, sentOn: '2026-12-25', amount: 9000 },
    { ...transfer, sentOn: '2026-12-01', fromMemberId: 'b', toMemberId: 'a', amount: 50 },
  ]);
  assert.deepEqual(result.byMember, [
    { memberId: 'b', paid: 0, sent: 50, received: 300, spent: -250 },
    { memberId: 'a', paid: 0, sent: 300, received: 50, spent: 250 },
    { memberId: 'c', paid: 0, sent: 0, received: 0, spent: 0 },
  ]);
  assert.equal(result.total.spent, 0);
});
