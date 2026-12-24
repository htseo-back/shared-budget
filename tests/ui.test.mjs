import assert from 'node:assert/strict';
import test from 'node:test';
import { searchUrl, storeOf } from '../docs/js/ui.js';

test('가맹점 이름으로 수집 가게를 고르고, 앱이 다른 이마트 계열은 고르지 않는다', () => {
  for (const [merchant, store] of [
    ['롯데쇼핑 롯데마트', 'lottemart'], ['이마트 가상점', 'emart'], ['(주)이마트', 'emart'],
    ['쿠팡이츠', 'coupangeats'], ['쿠팡', 'coupang'], ['네이버페이', 'naverpay'],
    ['이마트24 가상점', null], ['이마트에브리데이', null], ['트레이더스 가상점', null], ['가상 빵집', null],
  ]) assert.equal(storeOf(merchant) ?? null, store, merchant);
});

test('상품 찾기 주소는 상품 이름만 담고, 사진 없는 가게에는 만들지 않는다', () => {
  assert.equal(searchUrl('coupang', '[특가]  가상 우유 1L & 2개'),
    `https://m.coupang.com/nm/search?q=${encodeURIComponent('가상 우유 1L & 2개')}`);
  assert.equal(new URL(searchUrl('naverpay', '가'.repeat(200))).searchParams.get('query').length, 60);
  for (const source of ['lottemart', 'emart', 'baemin', 'coupangeats', 'unknown']) assert.equal(searchUrl(source, '가상 상품'), null);
  assert.equal(searchUrl('coupang', '  '), null);
});
