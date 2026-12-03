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
  // jsdom provides the dialog element but not the native modal lifecycle.
  const dialogPrototype = window.HTMLDialogElement.prototype;
  dialogPrototype.showModal ??= function () { this.open = true; };
  dialogPrototype.close ??= function () {
    if (!this.open) return;
    this.open = false;
    this.dispatchEvent(new window.Event('close'));
  };
  const root = document.querySelector('#capture-template-workspace');
  const writes = [];
  root.hidden = false;
  window.currentUser = { organizationId: 'company' };
  window.hasAnyPermission = () => canEdit;
  window.api = async (path, request) => {
    assert.match(path, /^\/api\/v1\/product-capture-templates/);
    if (path.endsWith('/images') && request.method === 'POST') {
      return {success:true, data:{id:'second-image', imageUrl:'/images/second', filename:'crew.png'}};
    }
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
  const attribute = key => get('#ct-attribute-' + key);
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
  return { document, writes, get, shopee, tiktok, panel, title, attribute, region, visible, input, key, chooseRegion };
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

  assert.doesNotMatch(h.panel(h.tiktok).textContent, /删除此站点/);
});

test('all fixed attributes are shared by every style and platform and survive reload', async t => {
  const template = storedTemplate();
  const second = structuredClone(template.variants[0]);
  Object.assign(second, {id:'crew', name:'Crew neck', styleCode:'B02', listingProfiles:[]});
  template.variants.push(second);
  const store = {template};
  const h = await workspace(t, store);
  const values = {
    material:'混纺', fit:'宽松', pattern:'纯色', sleeveType:'常规袖', style:'休闲', neckline:'圆领',
    sizeType:'常规', careInstructions:'手洗', season:'夏季', quantityPerPack:'1', garmentLength:'常规',
    occasion:'日常', sleeveLength:'短袖', design:'荷叶边', design2:'水钻'
  };
  const shared = h.get('#ct-fixed-attributes');
  assert.equal(shared.closest('.ct-listing-section'), h.get('.ct-listing-section'));
  assert.equal(shared.closest('details,[role=tabpanel]'), null);
  assert.equal(shared.querySelectorAll('input').length, Object.keys(values).length);
  assert.equal(h.attribute('design').labels[0].textContent, '设计（款式）');
  assert.equal(h.attribute('design2').labels[0].textContent, '设计（装饰）');
  for (const [key, value] of Object.entries(values)) {
    assert.equal(h.attribute(key).value, '');
    h.input(h.attribute(key), value);
  }
  h.tiktok.click();
  h.get('#ct-select-style').value = 'crew';
  h.get('#ct-select-style').dispatchEvent(new h.document.defaultView.Event('change'));
  assert.equal(h.get('#ct-variant-name').value,'Crew neck');
  assert.equal(h.attribute('neckline').value,'圆领');
  h.input(h.attribute('style'), '运动');
  values.style = '运动';
  h.get('#ct-save').click();
  await new Promise(setImmediate);
  assert.deepEqual(h.writes.at(-1).fixedAttributes, values);
  assert.ok(h.writes.at(-1).variants.every(style => !('fixedAttributes' in style)));
  const reopened = await workspace(t, store, false);
  for (const [key, value] of Object.entries(values)) {
    assert.equal(reopened.attribute(key).value, value);
    assert.equal(reopened.attribute(key).disabled, true);
  }
});

test('legacy station materials remain untouched until the shared material is set or explicitly cleared', async t => {
  const store = {template:storedTemplate()};
  const profiles = store.template.variants[0].listingProfiles;
  profiles[0].material = 'Linen';
  profiles[1].material = 'Cotton';
  const h = await workspace(t, store);
  assert.equal(h.attribute('material').value, '');
  assert.match(h.get('#ct-material-note').textContent, /原站点材质不同/);
  h.input(h.attribute('pattern'), '条纹');
  h.get('#ct-save').click();
  await new Promise(setImmediate);
  assert.deepEqual(h.writes.at(-1).fixedAttributes, {pattern:'条纹'});
  assert.deepEqual(h.writes.at(-1).variants[0].listingProfiles.map(profile => profile.material), ['Linen','Cotton']);
  h.input(h.attribute('material'), '混纺');
  assert.equal(h.get('#ct-material-note'), null);
  h.get('#ct-save').click();
  await new Promise(setImmediate);
  const reopened = await workspace(t, store);
  assert.equal(reopened.attribute('material').value, '混纺');
  reopened.input(reopened.attribute('material'), '');
  reopened.get('#ct-save').click();
  await new Promise(setImmediate);
  assert.deepEqual(reopened.writes[0].fixedAttributes, {pattern:'条纹', material:''});
  assert.deepEqual(reopened.writes[0].variants[0].listingProfiles.map(profile => profile.material), ['','']);
});

test('matching legacy materials are shown without writing a shared value on unrelated edits', async t => {
  const store = {template:storedTemplate()};
  for (const profile of store.template.variants[0].listingProfiles) profile.material='Cotton';
  const h = await workspace(t, store);
  assert.equal(h.attribute('material').value,'Cotton');
  h.input(h.attribute('neckline'), '圆领');
  h.get('#ct-save').click();
  await new Promise(setImmediate);
  assert.deepEqual(h.writes[0].fixedAttributes,{neckline:'圆领'});
  assert.deepEqual(h.writes[0].variants[0].listingProfiles.map(profile => profile.material),['Cotton','Cotton']);
});

test('listing profiles hide attribute editing and preserve existing attributes on save', async t => {
  const template = storedTemplate();
  const attributes = [{id:'123', values:[{id:'456', name:''}]}];
  template.variants[0].listingProfiles[0].attributes = attributes;
  const h = await workspace(t, {template});
  for (const tab of [h.shopee, h.tiktok]) {
    tab.click();
    assert.doesNotMatch(h.panel(tab).textContent, /类目属性|添加属性|删除此站点|补填缺少的必填属性/);
    assert.match(h.panel(tab).textContent, /读取官方类目/);
  }
  h.shopee.click();
  h.input(h.title(h.shopee), 'New Shopee title');
  h.get('#ct-save').click();
  await new Promise(setImmediate);
  assert.deepEqual(h.writes[0].variants[0].listingProfiles[0].attributes, attributes);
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

test('the color list never renders the last color’s size fields below its row', async t => {
  const template = storedTemplate();
  const names = ['S', 'M', 'L', 'XL', '2XL', '3XL'];
  template.variants[0].colors.push({
    id:'white', name:'白色', hex:'#FFFFFF', colorCode:'WH',
    sizes:names.map((name, i) => ({id:'w' + i, name, sizeCode:name, chestCm:66 + 2 * i}))
  });
  const h = await workspace(t, {template});
  const list = h.get('#ct-colors');
  assert.equal(list.querySelector('.ct-size-row, input[type=number]'), null,
    'Previously saved white size fields belong only in the explicitly opened dialog');
  assert.equal(list.querySelectorAll('button[aria-haspopup=dialog]').length, 2);
  assert.equal(h.document.querySelector('dialog[open]'), null);
  const white = openSizes(h,'white');
  assert.equal(white.closest('#ct-colors'),null);
  assert.deepEqual([...white.querySelectorAll('.ct-size-row input[placeholder="如 M"]')].map(input=>input.value),names);
  assert.equal(list.querySelector('.ct-size-copy, .ct-size-row'),null);
  white.dispatchEvent(new h.document.defaultView.Event('cancel', {cancelable:true}));
  assert.equal(white.open,false);
  assert.equal(h.document.activeElement,sizeButton(h,'white'));
  assert.equal(h.document.querySelector('.ct-size-row'),null);
});

function sizeButton(h, id) {
  return h.get('#ct-colors button[aria-haspopup=dialog][data-color-id="' + id + '"]');
}

function closeSizes(h) {
  const chart = h.get('#ct-size-dialog');
  if (chart.open) h.get('#ct-size-close').click();
  assert.equal(chart.open, false);
}

function openSizes(h, id) {
  closeSizes(h);
  const target = sizeButton(h, id);
  assert.ok(target, 'Size button for ' + id);
  target.click();
  const chart = h.get('#ct-size-dialog');
  assert.equal(chart.open, true);
  return chart;
}

function chooseCopyTargets(chart, ...ids) {
  const menu = chart.querySelector('.ct-size-copy');
  assert.equal(menu.hidden, false);
  menu.open = true;
  for (const id of ids) {
    const option = [...menu.querySelectorAll('input[type="checkbox"]')].find(input => input.value === id);
    assert.ok(option, 'target color ' + id);
    option.click();
  }
  return menu.querySelector('button');
}

test('A10 copies ready sizes to only the checked destination colors on explicit action', async t => {
  const template = storedTemplate();
  const names = ['S', 'M', 'L', 'XL', '2XL', '3XL'];
  const filled = names.map((name, i) => ({id:'w' + i, name, sizeCode:name, chestCm:98 + i * 4, lengthCm:59 + i, shoulderCm:null, sleeveCm:20 + i}));
  const blanks = names.map((_, i) => ({id:'empty' + i, name:'', sizeCode:''}));
  template.variants[0].colors = [
    {id:'apr', name:'杏色', hex:'#F5EBD2', colorCode:'APR', sizes:blanks},
    {id:'white', name:'白色', hex:'#FFFFFF', colorCode:'WH', sizes:[...filled, {id:'new', name:''}]},
    {id:'black', name:'黑色', hex:'#222222', colorCode:'BK', sizes:[{id:'unfinished', name:'', chestCm:108}]},
    {id:'red', name:'红色', hex:'#BB0000', colorCode:'RD', sizes:[{id:'red-xs', name:'XS', chestCm:95}]},
    {id:'gray', name:'灰色', hex:'#888888', colorCode:'GY', sizes:[{id:'gray-L', name:'L', chestCm:110}]}
  ];
  template.variants.push({...storedTemplate().variants[0], id:'crew', name:'圆领', styleCode:'B02', listingProfiles:[]});
  const store = {template}, h = await workspace(t, store);
  const summary = chart => chart.querySelector('.ct-size-summary').textContent;
  const apricot = openSizes(h, 'apr');
  assert.match(summary(apricot), /尺码（0）.*6 行待填写/);
  assert.equal(apricot.querySelector('.ct-size-copy').hidden, true);
  assert.equal(apricot.querySelector('.ct-size-row input').value, '');
  assert.equal(openSizes(h, 'red').querySelector('.ct-size-row input').value, 'XS');
  const white = openSizes(h, 'white');
  assert.match(summary(white), /尺码（6）.*S、M、L、XL、2XL、3XL.*1 行待填写/);
  assert.ok(!white.querySelector('[aria-label="尺码来源"]'));
  chooseCopyTargets(white, 'apr', 'red');
  const choices = [...white.querySelectorAll('.ct-size-copy input[type="checkbox"]')];
  assert.deepEqual(choices.map(option => option.value), ['all', 'apr', 'black', 'red', 'gray']);
  assert.equal(h.writes.length, 0);
  // Dismissing a selection alone must leave both destinations intact.
  assert.equal(openSizes(h, 'apr').querySelector('.ct-size-row input').value, '');
  assert.equal(openSizes(h, 'red').querySelector('.ct-size-row input').value, 'XS');
  chooseCopyTargets(openSizes(h, 'white'), 'apr', 'red').click();
  assert.equal(white.open,true);
  assert.equal(white.querySelector('.ct-size-copy input:checked'), null);
  assert.equal(openSizes(h,'apr').querySelectorAll('.ct-size-row').length, 6);
  assert.equal(openSizes(h,'white').querySelectorAll('.ct-size-row').length, 7);
  assert.equal(openSizes(h,'black').querySelectorAll('.ct-size-row').length, 1);
  assert.equal(h.writes.length, 0);
  const picker = h.get('#ct-select-style');
  for (const id of ['crew','shirt']) {
    picker.value = id;
    picker.dispatchEvent(new h.document.defaultView.Event('change'));
    assert.equal(h.get('#ct-size-dialog').open, false);
  }
  chooseCopyTargets(openSizes(h, 'apr'), 'black').click();
  closeSizes(h);
  h.get('#ct-save').click();
  await new Promise(setImmediate);
  const [a,w,b,red,gray] = h.writes[0].variants[0].colors;
  assert.deepEqual(a.sizes.map(({id,...rest})=>rest), filled.map(({id,...rest})=>rest));
  assert.deepEqual(red.sizes.map(({id,...rest})=>rest), filled.map(({id,...rest})=>rest));
  assert.equal(new Set([...a.sizes,...w.sizes,...b.sizes,...red.sizes].map(s=>s.id)).size,26);
  assert.deepEqual(gray.sizes, [{id:'gray-L', name:'L', chestCm:110}]);
  assert.deepEqual(b.sizes.at(-1), {id:'unfinished',name:'',chestCm:108});
  const reopened = await workspace(t, store);
  assert.deepEqual([...openSizes(reopened,'apr').querySelectorAll('.ct-size-row')]
    .map(row=>[...row.querySelectorAll('input')].map(e=>e.value)), filled.map(s=>[s.name,s.sizeCode,String(s.chestCm),String(s.lengthCm),'',String(s.sleeveCm)]));
});

test('only the selected color opens in the size dialog and blank rows do not create sizes', async t => {
  const template = storedTemplate();
  const first = template.variants[0];
  const medium = {id:'m', name:'Medium', sizeCode:'M', chestCm:102};
  first.colors[0].sizes = [medium];
  first.colors.push({id:'gray', name:'Gray', colorCode:'GY', hex:'#777777', sizes:[]});
  const second = structuredClone(first);
  Object.assign(second, {id:'crew', name:'Crew', styleCode:'B02', listingProfiles:[]});
  template.variants.push(second);
  const store = {template}, h = await workspace(t, store);
  const emptyRow = chart => {
    const rows = chart.querySelectorAll('.ct-size-row');
    assert.equal(rows.length, 1);
    assert.deepEqual([...rows[0].querySelectorAll('input')].map(input => input.value), Array(6).fill(''));
    assert.equal(rows[0].querySelector('button:not([hidden])'), null);
    return rows[0];
  };
  const selectStyle = id => {
    const picker = h.get('#ct-select-style');
    picker.value = id;
    picker.dispatchEvent(new h.document.defaultView.Event('change'));
  };
  const save = async () => { h.get('#ct-save').click(); await new Promise(setImmediate); };
  assert.equal(h.get('#ct-colors .ct-size-row'),null);
  for (const [id, name] of [['black','Black'],['gray','Gray']]) {
    const trigger = sizeButton(h, id);
    assert.ok(trigger.getAttribute('aria-label').includes(name));
    assert.equal(trigger.closest('.ct-color-item').querySelector('input[placeholder="颜色名称"]').value, name);
    const chart = openSizes(h, id);
    assert.ok(h.get('#ct-size-title').textContent.includes(name));
    if (id === 'gray') emptyRow(chart);
    else assert.equal(chart.querySelector('.ct-size-row input').value, 'Medium');
    closeSizes(h);
    assert.equal(h.document.activeElement, trigger);
    assert.equal(h.get('.ct-size-row'), null);
  }
  openSizes(h, 'black');
  selectStyle('crew');
  assert.equal(h.get('#ct-size-dialog').open, false);
  emptyRow(openSizes(h,'gray'));
  selectStyle('shirt');
  assert.equal(h.get('#ct-size-dialog').open, false);
  await save();
  assert.equal(h.writes.length, 0);

  h.get('#ct-add-color').click();
  const added = [...h.document.querySelectorAll('#ct-colors button[aria-haspopup=dialog]')].at(-1);
  emptyRow(openSizes(h, added.dataset.colorId));
  const gray = openSizes(h, 'gray');
  const firstMeasurement = emptyRow(gray).querySelector('input[type="number"]');
  firstMeasurement.focus();
  h.input(firstMeasurement, '9');
  assert.equal(h.document.activeElement, gray.querySelector('input[type="number"]'));
  h.input(h.document.activeElement, '95');
  h.input(gray.querySelector('.ct-size-row input[placeholder="如 M"]'), 'S');
  assert.equal(gray.querySelectorAll('.ct-size-row').length, 1);
  closeSizes(h);
  await save();
  const [blackSaved, graySaved, newSaved] = h.writes.at(-1).variants[0].colors;
  assert.deepEqual(blackSaved.sizes, [medium]);
  assert.equal(graySaved.sizes.length, 1);
  assert.equal(graySaved.sizes[0].name, 'S');
  assert.equal(graySaved.sizes[0].chestCm, 95);
  assert.deepEqual(newSaved.sizes, []);
  assert.deepEqual(h.writes.at(-1).variants[1].colors, second.colors);

  openSizes(h,'gray').querySelector('.ct-size-row button').click();
  emptyRow(gray);
  closeSizes(h);
  await save();
  assert.deepEqual(h.writes.at(-1).variants[0].colors.map(c => c.sizes), [[medium], [], []]);
  const reopened = await workspace(t, store);
  assert.equal(reopened.get('.ct-size-row'),null);
  emptyRow(openSizes(reopened,'gray'));
});

test('leaving the capture page or resetting the organization releases the active size dialog', async t => {
  const h = await workspace(t, {template:storedTemplate()});
  const win = h.document.defaultView;
  const dialog = openSizes(h,'black');
  win.dispatchEvent(new win.CustomEvent('heyi:commerce-section-entered', {
    detail:{route:'product-print-capture'}
  }));
  assert.equal(dialog.open,false);
  assert.equal(dialog.querySelector('.ct-size-row'),null);
  win.dispatchEvent(new win.CustomEvent('heyi:commerce-section-entered', {
    detail:{route:'product-capture-templates'}
  }));
  openSizes(h,'black');
  // The login shell closes open dialogs directly before resetting the workspace.
  dialog.close();
  win.dispatchEvent(new win.Event('heyi:company-reset'));
  assert.equal(dialog.open,false);
  assert.equal(dialog.querySelector('.ct-size-row'),null);
  assert.equal(h.writes.length,0);
});

test('duplicate sizes, invalid codes and measurement-only drafts do not become copyable SKUs', async t => {
  const template = storedTemplate(), variant = template.variants[0];
  const draftRows = [
    {id:'conflict1', name:'Small', sizeCode:'S'}, {id:'conflict2', name:'小号', sizeCode:'s'},
    {id:'same1', name:'Medium', sizeCode:'M1'}, {id:'same2', name:'medium', sizeCode:'M2'},
    {id:'unknown', name:'特大号', sizeCode:''}, {id:'invalid',name:'XL',sizeCode:'X-L'},
    {id:'noName', name:'', chestCm:107}
  ];
  variant.colors[0].sizes = [...draftRows, {id:'implicit',name:'L',sizeCode:''}];
  variant.colors.push(
    {id:'apr', name:'杏色', hex:'#F5EBD2', colorCode:'APR', sizes:[]},
    {id:'white', name:'白色', hex:'#FFFFFF', colorCode:'WH', sizes:[{id:'unfinished',name:'',sizeCode:'L'}]}
  );
  const h = await workspace(t, {template});
  const summary = id => openSizes(h,id).querySelector('.ct-size-summary').textContent;
  assert.match(summary('black'), /尺码（1）.*L.*7 行待填写/);
  assert.match(summary('white'), /尺码（0）.*1 行待填写/);
  chooseCopyTargets(openSizes(h,'black'), 'all').click();
  assert.match(h.get('#ct-size-dialog [role=status]:not([hidden])').textContent, /同名或同编码/);
  assert.equal(openSizes(h,'apr').querySelector('.ct-size-row input').value, '');
  assert.equal(openSizes(h,'white').querySelector('input[maxlength="16"]').value, 'L');
  chooseCopyTargets(openSizes(h,'black'), 'apr').click();
  assert.equal(openSizes(h,'apr').querySelectorAll('.ct-size-row').length,1);
  closeSizes(h);
  h.get('#ct-save').click();
  await new Promise(setImmediate);
  const [black,apricot,white] = h.writes[0].variants[0].colors;
  assert.deepEqual(black.sizes.slice(0,7),draftRows);
  assert.equal(apricot.sizes[0].name, 'L');
  assert.deepEqual(white.sizes, [{id:'unfinished',name:'',sizeCode:'L'}]);
});

test('only a ready size enables choosing a destination and invalid measurements disable copying', async t => {
  const template = storedTemplate(), colors = template.variants[0].colors;
  colors[0].sizes = [{id:'draft-s',name:''}];
  colors.push({id:'white',name:'白色',hex:'#FFFFFF',colorCode:'WH',sizes:[{id:'m',name:'M'}]});
  const h = await workspace(t, {template});
  const chart = openSizes(h,'black'), menu = chart.querySelector('.ct-size-copy');
  const action = menu.querySelector('button');
  assert.equal(menu.hidden,true);
  h.input(chart.querySelector('.ct-size-row input'), 'S');
  assert.equal(action.textContent,'复制尺码');
  assert.equal(menu.querySelector('input:checked'),null);
  assert.equal(action.disabled,true);
  const chest = chart.querySelector('input[type="number"]');
  chooseCopyTargets(chart,'white');
  assert.equal(action.disabled,false);
  for (const value of ['-2','1000','90.001']) {
    h.input(chest,value);
    assert.match(chart.querySelector('.ct-size-summary').textContent,/尺码（0）/);
    assert.equal(menu.hidden,true);
  }
  h.input(chest,'98.01');
  assert.equal(action.textContent,'复制尺码');
  assert.equal(menu.hidden,false);
  assert.equal(menu.querySelector('input:checked'),null);
  assert.match(chart.querySelector('.ct-size-summary').textContent,/尺码（1）/);
});

test('color size edits and copies preserve independent rows and legacy shared sizes after reload', async t => {
  const template = storedTemplate();
  const variant = template.variants[0];
  variant.colors.push({id:'red', name:'Red', hex:'#CC2211', colorCode:'RD'},
    {id:'gray', name:'Gray', hex:'#777777', colorCode:'GY', sizes:[]});
  variant.sizes = [{id:'legacy-m', name:'M', sizeCode:'M', chestCm:102, lengthCm:60, shoulderCm:40, sleeveCm:21}];
  const store = {template};
  const h = await workspace(t, store);
  const chest = root => root.querySelector('.ct-size-row input[type=number]');
  assert.equal(chest(openSizes(h, 'black')).value, '102');
  assert.equal(chest(openSizes(h, 'red')).value, '102');
  assert.equal(chest(openSizes(h, 'gray')).value, '');

  h.input(chest(openSizes(h, 'black')), '104');
  assert.equal(chest(openSizes(h, 'red')).value, '102');
  const copy = destination => {
    const source = openSizes(h, 'black');
    chooseCopyTargets(source, destination).click();
    assert.equal(source.open, true);
  };
  copy('gray');
  assert.equal(chest(openSizes(h, 'gray')).value, '104');
  assert.equal(chest(openSizes(h, 'red')).value, '102');
  copy('all');
  h.input(chest(openSizes(h, 'red')), '105');
  assert.equal(chest(openSizes(h, 'black')).value, '104');
  closeSizes(h);
  h.get('#ct-save').click();
  await new Promise(setImmediate);

  const groups = h.writes[0].variants[0].colors.map(color => color.sizes[0]);
  assert.equal(new Set(groups.map(size => size.id)).size, 3);
  assert.deepEqual(groups.map(size => [size.name, size.sizeCode, size.chestCm, size.lengthCm, size.shoulderCm, size.sleeveCm]),
    [['M','M',104,60,40,21], ['M','M',105,60,40,21], ['M','M',104,60,40,21]]);
  const reopened = await workspace(t, store);
  assert.deepEqual(['black','red','gray'].map(id => chest(openSizes(reopened, id)).value), ['104','105','104']);
});

test('multiple styles independently keep base images, colors and sizes and share listing details across a reload', async t => {
  const template = storedTemplate();
  template.variants[0].sizes = [{id:'old-m', name:'M', sizeCode:'M', chestCm:102}];
  const store = {template}, h = await workspace(t, store), win = h.document.defaultView;
  const selectStyle = (page,index) => {
    const picker = page.get('#ct-select-style');
    picker.selectedIndex = index;
    picker.dispatchEvent(new page.document.defaultView.Event('change', {bubbles:true}));
  };
  h.get('#ct-copy-style').click();
  assert.equal(h.get('#ct-select-style').options.length,2);
  assert.equal(h.get('#ct-select-style').selectedIndex,1);
  assert.equal(h.get('#ct-product-image').hidden,true);
  assert.equal(h.get('#ct-style-code').value,'');
  h.input(h.get('#ct-variant-name'),'Crew neck');
  h.input(h.get('#ct-style-code'),'B02');
  const newColor = h.get('#ct-colors button[aria-haspopup=dialog]').dataset.colorId;
  h.input(openSizes(h,newColor).querySelector('.ct-size-row input[type=number]'),'112');
  closeSizes(h);
  h.input(h.title(h.shopee),'Shared listing');
  h.get('#ct-save').click();
  await new Promise(setImmediate);
  assert.equal(h.writes.at(-1).draft,true);
  const files = [new win.File(['png'],'crew.png',{type:'image/png'})];
  Object.defineProperty(h.get('#ct-image-input'),'files',{value:files, configurable:true});
  h.get('#ct-image-input').dispatchEvent(new win.Event('change'));
  await new Promise(setImmediate);
  h.get('#ct-save').click();
  await new Promise(setImmediate);
  const saved = h.writes.at(-1);
  assert.equal(saved.draft,false);
  assert.deepEqual(saved.variants.map(s=>[s.styleCode,s.imageId,s.colors[0].sizes[0].chestCm]),
    [['A01','image',102],['B02','second-image',112]]);
  assert.notEqual(saved.variants[0].colors[0].sizes[0].id,saved.variants[1].colors[0].sizes[0].id);
  assert.deepEqual(saved.variants[1].listingProfiles,[]);
  assert.equal(saved.variants[0].listingProfiles[0].title,'Shared listing');

  const reopened = await workspace(t,store);
  selectStyle(reopened,1);
  assert.equal(reopened.get('#ct-variant-name').value,'Crew neck');
  assert.equal(reopened.title(reopened.shopee).value,'Shared listing');
  selectStyle(reopened,0);
  reopened.document.defaultView.confirm = () => true;
  reopened.get('#ct-remove-style').click();
  reopened.get('#ct-save').click();
  await new Promise(setImmediate);
  assert.deepEqual(reopened.writes[0].variants.map(s=>s.styleCode),['B02']);
  assert.deepEqual(reopened.writes[0].removedVariantIds,[saved.variants[0].id]);
  assert.equal(reopened.writes[0].variants[0].listingProfiles[0].title,'Shared listing');
});

test('read-only users can switch styles and new styles start with independent empty settings', async t => {
  const template = storedTemplate(), second = structuredClone(template.variants[0]);
  Object.assign(second,{id:'hood', name:'Hood',styleCode:'B02',listingProfiles:[]});
  second.colors[0].sizes = [{id:'s', name:'Small', sizeCode:'S', chestCm:66}];
  template.variants.push(second);
  const reader = await workspace(t,{template},false);
  assert.equal(reader.get('#ct-select-style').disabled,false);
  reader.get('#ct-select-style').value = 'hood';
  reader.get('#ct-select-style').dispatchEvent(new reader.document.defaultView.Event('change'));
  assert.equal(reader.get('#ct-variant-name').value,'Hood');
  assert.equal(reader.get('#ct-add-style').disabled,true);
  const readOnly = openSizes(reader,'black');
  assert.equal(readOnly.querySelector('.ct-size-row input').value,'Small');
  assert.ok([...readOnly.querySelectorAll('input,button')].filter(el=>el.id!=='ct-size-close')
    .every(el=>el.disabled || el.closest('[hidden]')), 'read-only dialog cannot modify sizes');
  assert.equal(reader.get('#ct-size-close').disabled,false);
  closeSizes(reader);
  assert.equal(reader.writes.length,0);
  const h = await workspace(t,{template});
  h.get('#ct-add-style').click();
  assert.equal(h.get('#ct-variant-name').value,'');
  assert.equal(h.get('#ct-colors input[placeholder="颜色名称"]').value,'');
  h.input(h.get('#ct-variant-name'),'SHIRT');
  h.input(h.get('#ct-style-code'),'A01');
  assert.equal(h.get('#ct-variant-name').getAttribute('aria-invalid'),'true');
  assert.equal(h.get('#ct-style-code').getAttribute('aria-invalid'),'true');
  h.get('#ct-save').click();
  await new Promise(setImmediate);
  assert.equal(h.writes.at(-1).draft,true);
});
