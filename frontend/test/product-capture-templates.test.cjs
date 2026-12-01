const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { resolve } = require('node:path');
const { test } = require('node:test');
const { JSDOM } = require('../../scripts/ci/qa/node_modules/jsdom');

const html = readFileSync(resolve(__dirname, '../index.html'), 'utf8');
const script = readFileSync(resolve(__dirname, '../product-capture-templates.js'), 'utf8');

function storedTemplate() {
  return {
    id: 'capture-template', name: 'Shirt template', description: '', version: 1,
    variants: [{
      id: 'shirt', name: 'Shirt', imageId: 'image', styleCode: 'A01',
      colors: [{ id: 'black', name: 'Black', colorCode: 'BK', hex: '#111111' }],
      sizes: [],
      listingProfiles: [
        { platform: 'SHOPEE', region: 'PH', title: 'Shopee shirt', price: 299, stock: 12, attributes: [] },
        { platform: 'TIKTOK_SHOP', region: 'MY', title: 'TikTok shirt', price: 49, stock: 9, attributes: [] }
      ]
    }]
  };
}

async function workspace(t, store, canEdit = true) {
  const { window } = new JSDOM(html, { url: 'https://example.test/', runScripts: 'outside-only' });
  t.after(() => window.close());
  const { document } = window;
  const root = document.querySelector('#capture-template-workspace');
  const writes = [];
  root.hidden = false;
  window.currentUser = { organizationId: 'company' };
  window.hasAnyPermission = () => canEdit;
  window.api = async (path, request) => {
    assert.match(path, /^\/api\/v1\/product-capture-templates/);
    if (request.method === 'PUT') {
      const body = JSON.parse(request.body);
      writes.push(body);
      store.template = { ...store.template, ...body, version: store.template.version + 1 };
      return { success: true, data: structuredClone(store.template) };
    }
    return { success: true, data: { items: [structuredClone(store.template)], total: 1 } };
  };
  window.eval(script);
  await new Promise(setImmediate);
  const get = selector => root.querySelector(selector);
  const shopee = get('#ct-listing-tab-shopee');
  const tiktok = get('#ct-listing-tab-tiktok');
  const panel = tab => document.getElementById(tab.getAttribute('aria-controls'));
  const title = tab => panel(tab).querySelector('input[maxlength="255"]');
  const visible = () => [...root.querySelectorAll('[role="tabpanel"]:not([hidden])')];
  const input = (node, value) => {
    node.value = value;
    node.dispatchEvent(new window.Event('input', { bubbles: true }));
  };
  const key = (tab, name) => tab.dispatchEvent(new window.KeyboardEvent('keydown', { key: name, bubbles: true, cancelable: true }));
  return { document, writes, get, shopee, tiktok, panel, title, visible, input, key };
}

test('capture template shows one platform and saves both platforms together after switching', async t => {
  const store = { template: storedTemplate() };
  const h = await workspace(t, store);
  const section = h.get('.ct-listing-section');
  assert.equal(h.get('.ct-editor-heading').nextElementSibling, section);
  assert.equal(section.querySelectorAll('details').length, 0);
  assert.deepEqual(h.visible(), [h.panel(h.shopee)]);
  assert.equal(h.title(h.shopee).value, 'Shopee shirt');

  h.input(h.title(h.shopee), 'Updated Shopee shirt');
  h.tiktok.click();
  assert.deepEqual(h.visible(), [h.panel(h.tiktok)]);
  assert.equal(h.tiktok.getAttribute('aria-selected'), 'true');
  assert.equal(h.shopee.tabIndex, -1);
  h.input(h.title(h.tiktok), 'Updated TikTok shirt');
  h.key(h.tiktok, 'ArrowLeft');
  assert.equal(h.document.activeElement, h.shopee);
  assert.deepEqual(h.visible(), [h.panel(h.shopee)]);
  assert.equal(h.title(h.shopee).value, 'Updated Shopee shirt');
  assert.equal(h.writes.length, 0);

  h.get('#ct-save').click();
  await new Promise(setImmediate);
  assert.equal(h.writes.length, 1);
  assert.deepEqual(h.writes[0].variants[0].listingProfiles.map(({ platform, title, stock }) => [platform, title, stock]),
    [['SHOPEE', 'Updated Shopee shirt', 12], ['TIKTOK_SHOP', 'Updated TikTok shirt', 9]]);

  const reopened = await workspace(t, store);
  assert.equal(reopened.title(reopened.shopee).value, 'Updated Shopee shirt');
  reopened.tiktok.click();
  assert.equal(reopened.title(reopened.tiktok).value, 'Updated TikTok shirt');
});

test('add and remove affect the selected platform and read-only users can switch tabs', async t => {
  const store = { template: storedTemplate() };
  const h = await workspace(t, store);
  h.tiktok.click();
  h.get('#ct-add-listing-profile').click();
  const rows = h.panel(h.tiktok).querySelectorAll('.ct-listing-profile');
  assert.equal(rows.length, 2);
  assert.equal(h.panel(h.shopee).querySelectorAll('.ct-listing-profile').length, 1);
  assert.equal(h.document.activeElement, rows[1].querySelector('select'));
  assert.equal(h.document.activeElement.value, 'PH');
  rows[0].querySelector(':scope > button').click();
  h.get('#ct-save').click();
  await new Promise(setImmediate);
  assert.deepEqual(h.writes[0].variants[0].listingProfiles.map(({ platform, region }) => [platform, region]),
    [['SHOPEE', 'PH'], ['TIKTOK_SHOP', 'PH']]);

  const readOnly = await workspace(t, store, false);
  readOnly.tiktok.click();
  assert.deepEqual(readOnly.visible(), [readOnly.panel(readOnly.tiktok)]);
  assert.equal(readOnly.title(readOnly.tiktok).disabled, true);
  assert.equal(readOnly.get('#ct-add-listing-profile').disabled, true);
});
