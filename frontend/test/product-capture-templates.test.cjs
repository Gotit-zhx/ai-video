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
  const region = tab => panel(tab).querySelector('.ct-listing-region');
  const visible = () => [...root.querySelectorAll('[role="tabpanel"]:not([hidden])')];
  const input = (node, value) => {
    node.value = value;
    node.dispatchEvent(new window.Event('input', { bubbles: true }));
  };
  const key = (tab, name) => tab.dispatchEvent(new window.KeyboardEvent('keydown', { key: name, bubbles: true, cancelable: true }));
  const chooseRegion = (tab, value) => {
    const select = region(tab);
    select.value = value;
    select.dispatchEvent(new window.Event('change', { bubbles: true }));
  };
  return { document, writes, get, shopee, tiktok, panel, title, region, visible, input, key, chooseRegion };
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

test('the station picker configures one site per platform and edits the existing site in place', async t => {
  const template = storedTemplate();
  template.variants[0].listingProfiles.pop();
  const store = { template };
  const h = await workspace(t, store);
  assert.equal(h.get('#ct-add-listing-profile'), null);
  h.tiktok.click();
  assert.equal(h.region(h.tiktok).value, '');
  assert.equal(h.title(h.tiktok), null);
  h.get('#ct-save').click();
  await new Promise(setImmediate);
  assert.equal(h.writes.length, 0);

  h.chooseRegion(h.tiktok, 'MY');
  assert.equal(h.document.activeElement, h.title(h.tiktok));
  h.input(h.title(h.tiktok), 'New TikTok shirt');
  h.chooseRegion(h.tiktok, 'TH');
  assert.equal(h.panel(h.tiktok).querySelectorAll('.ct-listing-profile').length, 1);
  h.get('#ct-save').click();
  await new Promise(setImmediate);
  assert.deepEqual(h.writes[0].variants[0].listingProfiles.map(({ platform, region, title }) => [platform, region, title]),
    [['SHOPEE', 'PH', 'Shopee shirt'], ['TIKTOK_SHOP', 'TH', 'New TikTok shirt']]);

  h.panel(h.tiktok).querySelector('.ct-listing-profile > button').click();
  assert.equal(h.region(h.tiktok).value, '');
  assert.equal(h.document.activeElement, h.region(h.tiktok));
  h.get('#ct-save').click();
  await new Promise(setImmediate);
  assert.deepEqual(h.writes[1].variants[0].listingProfiles.map(({ platform }) => platform), ['SHOPEE']);
});

test('existing multiple sites stay stored and can be viewed individually, including in read-only mode', async t => {
  const store = { template: storedTemplate() };
  store.template.variants[0].listingProfiles.push({
    platform: 'TIKTOK_SHOP', region: 'TH', title: 'Thai TikTok shirt', price: 399, stock: 4, attributes: []
  });
  const h = await workspace(t, store);
  h.tiktok.click();
  assert.deepEqual([...h.region(h.tiktok).options].map(option => option.value), ['MY', 'TH']);
  h.chooseRegion(h.tiktok, 'TH');
  assert.equal(h.title(h.tiktok).value, 'Thai TikTok shirt');
  assert.equal(h.panel(h.tiktok).querySelectorAll('.ct-listing-profile').length, 1);
  assert.equal(h.document.activeElement, h.region(h.tiktok));
  h.input(h.title(h.tiktok), 'Updated Thai TikTok shirt');
  h.get('#ct-save').click();
  await new Promise(setImmediate);
  assert.deepEqual(h.writes[0].variants[0].listingProfiles.map(({ platform, region, title }) => [platform, region, title]),
    [['SHOPEE', 'PH', 'Shopee shirt'], ['TIKTOK_SHOP', 'MY', 'TikTok shirt'], ['TIKTOK_SHOP', 'TH', 'Updated Thai TikTok shirt']]);

  const readOnly = await workspace(t, store, false);
  readOnly.tiktok.click();
  assert.deepEqual(readOnly.visible(), [readOnly.panel(readOnly.tiktok)]);
  assert.equal(readOnly.region(readOnly.tiktok).disabled, false);
  readOnly.chooseRegion(readOnly.tiktok, 'TH');
  assert.equal(readOnly.title(readOnly.tiktok).value, 'Updated Thai TikTok shirt');
  assert.equal(readOnly.title(readOnly.tiktok).disabled, true);
  assert.equal(readOnly.writes.length, 0);
});
