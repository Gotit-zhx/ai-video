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
      if (store.beforeWrite) await store.beforeWrite(body);
      if (store.handleWrite) return store.handleWrite(body);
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

test('listing profiles hide category selection and preserve existing site attributes on save', async t => {
  const template = storedTemplate();
  const attributes = [{id:'123', values:[{id:'456', name:''}]}];
  template.variants[0].listingProfiles[0].attributes = attributes;
  template.variants[0].listingProfiles[0].categoryId = '123';
  const h = await workspace(t, {template});
  for (const tab of [h.shopee, h.tiktok]) {
    tab.click();
    assert.doesNotMatch(h.panel(tab).textContent, /类目属性|添加属性|删除此站点|补填缺少的必填属性/);
    assert.doesNotMatch(h.panel(tab).textContent, /官方类目编号|读取官方类目/);
  }
  h.shopee.click();
  h.input(h.title(h.shopee), 'New Shopee title');
  h.get('#ct-save').click();
  await new Promise(setImmediate);
  assert.deepEqual(h.writes[0].variants[0].listingProfiles[0].attributes, attributes);
  assert.equal(h.writes[0].variants[0].listingProfiles[0].categoryId, undefined);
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

test('a color arrow opens its own inline chart and never opens the master dialog', async t => {
  const template = storedTemplate();
  const names = ['S', 'M', 'L', 'XL', '2XL', '3XL'];
  template.variants[0].colors.push({
    id:'white', name:'白色', hex:'#FFFFFF', colorCode:'WH',
    sizes:names.map((name, i) => ({id:'w' + i, name, sizeCode:name, chestCm:66 + 2 * i}))
  });
  const h = await workspace(t, {template});
  const list = h.get('#ct-colors');
  assert.equal(list.querySelector('.ct-size-row, input[type=number]'), null);
  const arrow = sizeButton(h,'white');
  assert.equal(arrow.textContent.trim(),'');
  assert.ok(arrow.querySelector('svg path'));
  assert.equal(arrow.title,'白色 · 配置尺码');
  assert.equal(arrow.getAttribute('aria-label'),arrow.title);
  const white = openSizes(h,'white');
  assert.equal(white.closest('.ct-color-item'), arrow.closest('.ct-color-item'));
  assert.equal(sizeButton(h,'black').getAttribute('aria-expanded'),'false');
  assert.deepEqual([...white.querySelectorAll('.ct-size-row input[placeholder="如 M"]')].map(input=>input.value),names);
  assert.equal(white.querySelector('.ct-size-copy'),null);
  arrow.click();
  assert.ok(white.hidden);
  assert.equal(arrow.getAttribute('aria-expanded'),'false');
  assert.equal(list.querySelector('.ct-size-row'),null);
  assert.equal(h.writes.length,0);
});

function sizeButton(h, id) {
  return h.get('.ct-size-open[data-color-id="' + id + '"]');
}

function closeSizes(h) {
  const dialog = h.get('#ct-size-dialog');
  if (dialog.open) h.get('#ct-size-close').click();
  assert.equal(dialog.open, false);
}

function openSizes(h, id) {
  closeSizes(h);
  const target = sizeButton(h, id);
  assert.ok(target, 'Size button for ' + id);
  if (target.getAttribute('aria-expanded') === 'false') target.click();
  const panel = h.document.getElementById(target.getAttribute('aria-controls'));
  assert.equal(target.getAttribute('aria-expanded'),'true');
  assert.equal(panel.hidden,false);
  assert.equal(h.get('#ct-size-dialog').open,false);
  return panel;
}

async function saveInline(h) {
  h.get('#ct-save').click();
  await new Promise(setImmediate);
}

function reviewElement(h) {
  return h.get('#ct-size-review:not([hidden])');
}

function reviewColors(h, group) {
  const id = group === 'changed' ? 'ct-size-overwrites' : 'ct-size-additions';
  return [...reviewElement(h).querySelectorAll('#' + id + ' li')].map(item=>item.textContent.trim());
}

async function previewSizes(h) {
  h.get('#ct-size-save').click();
  await new Promise(setImmediate);
  assert.ok(reviewElement(h),'selected changes must be reviewed before submission');
}

async function confirmSizes(h) {
  h.get('#ct-size-confirm').click();
  await new Promise(setImmediate);
}

async function saveSizes(h) {
  const button = h.get('#ct-size-save');
  assert.ok(button,'save the current size dialog');
  button.click();
  await new Promise(setImmediate);
  if (reviewElement(h)) await confirmSizes(h);
}

test('size edits and empty target additions stay private until the operator confirms the application', async t => {
  const template = storedTemplate();
  const colors = template.variants[0].colors;
  colors[0].sizes = [{id:'s', name:'S', sizeCode:'S', chestCm:66}];
  colors.push(
    {id:'red', name:'红色', hex:'#BB0000', colorCode:'RD', sizes:[]},
    {id:'gray', name:'灰色', hex:'#777777', colorCode:'GY', sizes:[]}
  );
  template.masterSizes = structuredClone(template.variants[0].colors[0].sizes);
  const store = {template}, h = await workspace(t, store);
  const dialog = openMasterSizes(h);
  const save = dialog.querySelector('#ct-size-save');
  assert.ok(save, 'save in the dialog header');
  assert.equal(save.closest('header').parentElement, dialog);
  assert.equal(save.textContent.trim(),'保存');
  assert.equal(dialog.querySelector('.ct-size-copy button'),null);
  chooseCopyTargets(dialog,'red');
  h.input(dialog.querySelector('input[type=number]'),'70');
  await new Promise(resolve => setTimeout(resolve,700));
  assert.equal(h.writes.length,0);
  await previewSizes(h);
  assert.deepEqual(reviewColors(h,'changed'),[]);
  assert.deepEqual(reviewColors(h,'empty'),['红色']);
  assert.equal(h.get('#ct-size-confirm').textContent.trim(),'确认应用');
  assert.equal(h.writes.length,0);
  h.get('#ct-size-back').click();
  assert.equal(dialog.querySelector('input[type=number]').value,'70');
  assert.equal(dialog.querySelector('input[value=red]').checked,true);
  assert.equal(h.writes.length,0);
  await previewSizes(h);
  await confirmSizes(h);
  assert.equal(dialog.open,false);
  assert.equal(h.writes.length,1);
  assert.deepEqual(store.template.variants[0].colors.map(c=>c.sizes.map(s=>s.chestCm)),[[66],[70],[]]);
  assert.notEqual(store.template.variants[0].colors[0].sizes[0].id,store.template.variants[0].colors[1].sizes[0].id);
});

function chooseCopyTargets(chart, ...ids) {
  const menu = chart.querySelector('.ct-size-copy');
  assert.equal(menu.hidden, false);
  menu.open = true;
  for (const id of ids) {
    const option = [...menu.querySelectorAll('input[type="checkbox"]')].find(input => input.value === id);
    assert.ok(option, 'target color ' + id);
    option.click();
  }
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
  template.masterSizes = structuredClone(filled);
  const store = {template}, h = await workspace(t, store);
  const summary = chart => chart.querySelector('.ct-size-summary').textContent;
  const apricot = openSizes(h, 'apr');
  assert.match(summary(apricot), /尺码（0）.*6 行待填写/);
  assert.equal(apricot.querySelector('.ct-size-copy'),null);
  assert.equal(apricot.querySelector('.ct-size-row input').value, '');
  assert.equal(openSizes(h, 'red').querySelector('.ct-size-row input').value, 'XS');
  const white = openSizes(h, 'white');
  assert.match(summary(white), /尺码（6）.*S、M、L、XL、2XL、3XL.*1 行待填写/);
  assert.ok(!white.querySelector('[aria-label="尺码来源"]'));
  const master = openMasterSizes(h);
  chooseCopyTargets(master, 'apr', 'red');
  const choices = [...master.querySelectorAll('.ct-size-copy input[type="checkbox"]')];
  assert.deepEqual(choices.map(option => option.value), ['all', 'apr', 'white', 'black', 'red', 'gray']);
  assert.equal(h.writes.length, 0);
  // Dismissing a selection alone must leave both destinations intact.
  assert.equal(openSizes(h, 'apr').querySelector('.ct-size-row input').value, '');
  assert.equal(openSizes(h, 'red').querySelector('.ct-size-row input').value, 'XS');
  chooseCopyTargets(openMasterSizes(h), 'apr', 'red');
  await saveSizes(h);
  assert.equal(master.open,false);
  assert.equal(h.writes.length,1);
  assert.equal(openSizes(h,'apr').querySelectorAll('.ct-size-row').length, 6);
  assert.equal(openSizes(h,'white').querySelectorAll('.ct-size-row').length, 7);
  assert.equal(openSizes(h,'black').querySelectorAll('.ct-size-row').length, 1);
  assert.equal(h.writes.length, 1);
  const picker = h.get('#ct-select-style');
  for (const id of ['crew','shirt']) {
    picker.value = id;
    picker.dispatchEvent(new h.document.defaultView.Event('change'));
    assert.equal(h.get('#ct-size-dialog').open, false);
  }
  chooseCopyTargets(openMasterSizes(h), 'black');
  await saveSizes(h);
  assert.equal(h.writes.length,2);
  const [a,w,b,red,gray] = h.writes.at(-1).variants[0].colors;
  assert.deepEqual(a.sizes.map(({id,...rest})=>rest), filled.map(({id,...rest})=>rest));
  assert.deepEqual(red.sizes.map(({id,...rest})=>rest), filled.map(({id,...rest})=>rest));
  assert.equal(new Set([...a.sizes,...w.sizes,...b.sizes,...red.sizes].map(s=>s.id)).size,26);
  assert.deepEqual(gray.sizes, [{id:'gray-L', name:'L', chestCm:110}]);
  assert.deepEqual(b.sizes.at(-1), {id:'unfinished',name:'',chestCm:108});
  const reopened = await workspace(t, store);
  assert.deepEqual([...openSizes(reopened,'apr').querySelectorAll('.ct-size-row')]
    .map(row=>[...row.querySelectorAll('input')].map(e=>e.value)), filled.map(s=>[s.name,s.sizeCode,String(s.chestCm),String(s.lengthCm),'',String(s.sleeveCm)]));
});

test('bulk review distinguishes every actual size difference and fills only confirmed destinations', async t => {
  const template = storedTemplate(), variant = template.variants[0];
  const source = [
    {id:'s',name:'Small',sizeCode:'S',chestCm:66,lengthCm:48,shoulderCm:28,sleeveCm:20},
    {id:'m',name:'Medium',sizeCode:'M',chestCm:68,lengthCm:50,shoulderCm:29,sleeveCm:21}
  ];
  variant.colors[0].sizes = source;
  const addTarget = (id,name,alter) => {
    const rows = source.map(row=>({...row,id:id+'-'+row.id}));
    alter(rows);
    variant.colors.push({id,name,colorCode:id.toUpperCase(),hex:'#777777',sizes:rows});
  };
  addTarget('name','蓝色',rows=>{rows[0].name='Petite';});
  addTarget('code','红色',rows=>{rows[0].sizeCode='XS';});
  addTarget('chest','灰色',rows=>{rows[0].chestCm=65;});
  addTarget('length','紫色',rows=>{rows[0].lengthCm=47;});
  addTarget('shoulder','棕色',rows=>{rows[0].shoulderCm=27;});
  addTarget('sleeve','粉色',rows=>{rows[0].sleeveCm=19;});
  addTarget('count','黄色',rows=>{rows.pop();});
  addTarget('order','橙色',rows=>{rows.reverse();});
  addTarget('same','黑白色',rows=>{rows[0].chestCm='66.0';});
  addTarget('empty','米色',rows=>{rows.length=0;});
  addTarget('untouched','绿色',rows=>{rows[0].chestCm=60;});
  const second = structuredClone(variant);
  Object.assign(second,{id:'hood',name:'Hood',styleCode:'B02',listingProfiles:[]});
  template.variants.push(second);
  const before = structuredClone(variant.colors);
  template.masterSizes = structuredClone(template.variants[0].colors[0].sizes);
  const h = await workspace(t,{template});
  const chart = openMasterSizes(h);
  chooseCopyTargets(chart,...variant.colors.slice(1,-1).map(color=>color.id));
  await previewSizes(h);
  assert.equal(h.writes.length,0);
  const changedNames = variant.colors.slice(1,9).map(color=>color.name);
  assert.deepEqual(reviewColors(h,'changed'),changedNames);
  assert.equal(h.get('#ct-size-confirm').textContent.trim(),'确认覆盖');
  assert.deepEqual(reviewColors(h,'empty'),['米色']);
  assert.doesNotMatch(reviewElement(h).textContent,/绿色/);
  h.get('#ct-size-back').click();
  assert.ok(chart.open);
  assert.equal(h.writes.length,0);
  assert.equal(chart.querySelectorAll('.ct-size-copy input:checked').length,10);
  await previewSizes(h);
  await confirmSizes(h);
  assert.equal(chart.open,false);
  assert.equal(h.writes.length,1);
  const [saved,other] = h.writes[0].variants;
  assert.deepEqual(other.colors,second.colors);
  assert.deepEqual(saved.colors[0].sizes,source);
  for (const id of ['same','untouched']) {
    assert.deepEqual(saved.colors.find(color=>color.id===id).sizes,before.find(color=>color.id===id).sizes);
  }
  const fields = rows=>rows.map(({id,...rest})=>rest);
  for (const id of ['name','code','chest','length','shoulder','sleeve','count','order','empty']) {
    assert.deepEqual(fields(saved.colors.find(color=>color.id===id).sizes),fields(source));
  }
});

test('a saved deletion and measurement override appear in the next bulk review after reopening', async t => {
  const template = storedTemplate(), colors = template.variants[0].colors;
  const source = [{id:'s',name:'S',sizeCode:'S',chestCm:66},{id:'m',name:'M',sizeCode:'M',chestCm:68}];
  colors[0].sizes = source;
  template.masterSizes = structuredClone(source);
  for (const [id,name] of [['red','红色'],['gray','灰色'],['blue','蓝色']]) {
    colors.push({id,name,hex:'#AAAAAA',colorCode:id.toUpperCase(),sizes:source.map(row=>({...row,id:id+row.id}))});
  }
  const store = {template}, h = await workspace(t,store);
  const red = openSizes(h,'red');
  red.querySelectorAll('.ct-size-row')[1].querySelector('button').click();
  await saveInline(h);
  const gray = openSizes(h,'gray');
  h.input(gray.querySelector('input[type=number]'),'70');
  await saveInline(h);
  assert.equal(h.writes.length,2);
  const before = structuredClone(store.template);
  const fresh = await workspace(t,store), black = openMasterSizes(fresh);
  chooseCopyTargets(black,'all');
  await previewSizes(fresh);
  assert.equal(fresh.writes.length,0);
  assert.deepEqual(reviewColors(fresh,'changed'),['红色','灰色']);
  assert.deepEqual(reviewColors(fresh,'empty'),[]);
  black.dispatchEvent(new fresh.document.defaultView.Event('cancel',{cancelable:true}));
  assert.ok(black.open,'Escape backs out of the review');
  assert.equal(black.querySelector('.ct-size-copy input[value=red]').checked,true);
  assert.equal(black.querySelector('input[type=number]').value,'66');
  closeSizes(fresh);
  assert.equal(fresh.writes.length,0);
  assert.deepEqual(store.template,before);
  assert.equal(openSizes(fresh,'red').querySelectorAll('.ct-size-row').length,1);
  assert.equal(openSizes(fresh,'gray').querySelector('input[type=number]').value,'70');
});

test('matching sizes with distinct internal IDs and equivalent measurements need no replacement', async t => {
  const template = storedTemplate(), colors = template.variants[0].colors;
  const source = [{id:'s',name:'Small',sizeCode:'S',chestCm:66,shoulderCm:null}];
  const target = [{id:'red-s',name:'Small',sizeCode:'S',chestCm:'66.00',shoulderCm:''}];
  colors[0].sizes = source;
  colors.push({id:'red',name:'红色',hex:'#BB0000',colorCode:'RD',sizes:target});
  template.masterSizes = structuredClone(template.variants[0].colors[0].sizes);
  const store = {template}, h = await workspace(t,store);
  chooseCopyTargets(openMasterSizes(h),'red');
  await saveSizes(h);
  assert.equal(h.writes.length,0,'A matched chart is already applied and keeps its row IDs');
  assert.equal(h.get('#ct-size-dialog').open,false);
  assert.deepEqual(store.template.variants[0].colors[1].sizes,target);
});

test('closing or escaping discards edited sizes and targets, including across an unrelated autosave', async t => {
  const template = storedTemplate(), colors = template.variants[0].colors;
  colors[0].sizes = [{id:'s',name:'S',sizeCode:'S',chestCm:66}];
  colors.push({id:'gray',name:'Gray',hex:'#777777',colorCode:'GY',sizes:[]});
  template.masterSizes = structuredClone(template.variants[0].colors[0].sizes);
  const store = {template}, h = await workspace(t,store);
  const win = h.document.defaultView;
  h.input(h.title(h.shopee),'An unrelated title edit');
  const dialog = openMasterSizes(h);
  h.input(dialog.querySelector('input[type=number]'),'70');
  chooseCopyTargets(dialog,'gray');
  await new Promise(resolve=>setTimeout(resolve,750));
  assert.equal(h.writes.length,1);
  assert.equal(h.writes[0].variants[0].listingProfiles[0].title,'An unrelated title edit');
  assert.deepEqual(h.writes[0].variants[0].colors.map(c=>c.sizes.map(s=>s.chestCm)),[[66],[]]);
  closeSizes(h);
  for (const id of ['black','gray']) {
    assert.equal(openSizes(h,id).querySelector('input[type=number]').value,id==='black'?'66':'');
  }
  openMasterSizes(h);
  h.input(dialog.querySelector('input[type=number]'),'72');
  chooseCopyTargets(dialog,'gray');
  dialog.dispatchEvent(new win.Event('cancel',{cancelable:true}));
  assert.equal(dialog.open,false);
  assert.equal(openSizes(h,'black').querySelector('input[type=number]').value,'66');
  assert.equal(dialog.querySelector('.ct-size-copy input:checked'),null);
  closeSizes(h);
  h.get('#ct-save').click();
  await new Promise(setImmediate);
  assert.equal(h.writes.length,1);
});

test('one pending size save resists duplicate clicks and a failed request can be retried', async t => {
  const template = storedTemplate(), colors = template.variants[0].colors;
  colors[0].sizes = [{id:'m',name:'M',sizeCode:'M',chestCm:100}];
  colors.push({id:'white',name:'White',hex:'#FFFFFF',colorCode:'WH',sizes:[]});
  let failRequest;
  const store = {template,beforeWrite:()=>new Promise((resolve,reject)=>{failRequest=reject;})};
  template.masterSizes = structuredClone(template.variants[0].colors[0].sizes);
  const h = await workspace(t,store);
  const dialog = openMasterSizes(h), save = h.get('#ct-size-save');
  h.input(dialog.querySelector('input[type=number]'),'108');
  chooseCopyTargets(dialog,'white');
  await previewSizes(h);
  const confirm = h.get('#ct-size-confirm');
  confirm.click();
  confirm.click();
  await new Promise(setImmediate);
  assert.equal(h.writes.length,1);
  assert.equal(save.disabled,true);
  failRequest(new Error('测试连接中断'));
  await new Promise(setImmediate);
  assert.equal(dialog.open,true);
  assert.equal(save.disabled,false);
  assert.equal(dialog.querySelector('input[type=number]').value,'108');
  assert.equal(dialog.querySelector('input[value=white]').checked,true);
  assert.ok(dialog.querySelector('[role=status]:not([hidden])').textContent.trim());
  assert.deepEqual(store.template.variants[0].colors.map(c=>c.sizes.map(s=>s.chestCm)),[[100],[]]);
  delete store.beforeWrite;
  h.input(dialog.querySelector('input[type=number]'),'110');
  await saveSizes(h);
  assert.equal(dialog.open,false);
  assert.equal(h.writes.length,2);
  assert.deepEqual(store.template.variants[0].colors.map(c=>c.sizes.map(s=>s.chestCm)),[[100],[110]]);
});

test('abandoning a failed size save leaves subsequent template edits free of those sizes', async t => {
  const template = storedTemplate(), colors = template.variants[0].colors;
  colors[0].sizes = [{id:'m',name:'M',chestCm:100}];
  colors.push({id:'red',name:'红色',hex:'#BB0000',colorCode:'RD',sizes:[]});
  const store = {template, beforeWrite:()=>{throw new Error('暂时无法保存');}};
  template.masterSizes = structuredClone(template.variants[0].colors[0].sizes);
  const h = await workspace(t,store), dialog = openMasterSizes(h);
  h.input(dialog.querySelector('input[type=number]'),'108');
  chooseCopyTargets(dialog,'red');
  await saveSizes(h);
  assert.equal(dialog.open,true);
  closeSizes(h);
  delete store.beforeWrite;
  h.input(h.title(h.shopee),'Changed after cancel');
  h.get('#ct-save').click();
  await new Promise(setImmediate);
  assert.equal(h.writes.length,2);
  assert.deepEqual(h.writes[1].variants[0].colors.map(c=>c.sizes.map(s=>s.chestCm)),[[100],[]]);
});

test('retrying after a committed save loses its response reuses the exact copied rows', async t => {
  const template = storedTemplate(), colors = template.variants[0].colors;
  colors[0].sizes = [{id:'s',name:'S',sizeCode:'S',chestCm:66},{id:'m',name:'M',sizeCode:'M',chestCm:68}];
  colors.push({id:'red',name:'红色',hex:'#BB0000',colorCode:'RD',sizes:[]});
  let committed;
  const store = {template, handleWrite(body) {
    if (!committed) {
      committed = body;
      store.template = {...store.template,...body,version:template.version+1};
      throw new Error('响应在服务端保存成功后中断');
    }
    const {version, ...payload} = body;
    const {version:firstVersion, ...saved} = committed;
    assert.ok(version === firstVersion || version === store.template.version);
    assert.deepEqual(payload,saved,'An identical retry must keep its copied row IDs');
    return {success:true,data:structuredClone(store.template)};
  }};
  template.masterSizes = structuredClone(template.variants[0].colors[0].sizes);
  const h = await workspace(t,store);
  const dialog = openMasterSizes(h);
  chooseCopyTargets(dialog,'red');
  await saveSizes(h);
  assert.equal(dialog.open,true);
  assert.equal(store.template.variants[0].colors[1].sizes.length,2);
  await saveSizes(h);
  assert.equal(h.writes.length,2);
  assert.deepEqual(h.writes[1].variants,h.writes[0].variants, 'Every copied row ID survives a retry');
  assert.equal(dialog.open,false);
  const red = openSizes(h,'red');
  assert.equal(red.querySelectorAll('.ct-size-row').length,2);
  assert.equal(red.querySelector('input[type=number]').value,'66');
});

test('a size save follows an in-flight template save with its acknowledged version', async t => {
  const template = storedTemplate();
  template.variants[0].colors[0].sizes = [{id:'s',name:'S',sizeCode:'S',chestCm:66}];
  let releaseFirst;
  const store = {template, beforeWrite:()=>new Promise(resolve=>{releaseFirst=resolve;})};
  template.masterSizes = structuredClone(template.variants[0].colors[0].sizes);
  const h = await workspace(t,store);
  h.input(h.title(h.shopee),'Updated title');
  h.get('#ct-save').click();
  await new Promise(setImmediate);
  assert.equal(h.writes.length,1);
  const dialog = openMasterSizes(h);
  h.input(dialog.querySelector('input[type=number]'),'72');
  h.get('#ct-size-save').click();
  await new Promise(setImmediate);
  assert.equal(h.writes.length,1);
  delete store.beforeWrite;
  releaseFirst();
  await new Promise(setImmediate);
  assert.equal(dialog.open,false);
  assert.equal(h.writes.length,2);
  assert.deepEqual(h.writes.map(body=>body.version), [1,2]);
  assert.equal(h.writes[1].variants[0].listingProfiles[0].title,'Updated title');
  assert.equal(h.writes[1].variants[0].styleMasterSizes[0].chestCm,72);
  assert.equal(h.writes[1].variants[0].colors[0].sizes[0].chestCm,66);
});

test('each selected color expands inline and blank rows do not create sizes', async t => {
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
    assert.equal(chart.closest('.ct-color-item'),trigger.closest('.ct-color-item'));
    if (id === 'gray') emptyRow(chart);
    else assert.equal(chart.querySelector('.ct-size-row input').value, 'Medium');
    trigger.click();
    assert.equal(chart.hidden, true);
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
  const added = [...h.document.querySelectorAll('#ct-colors .ct-size-open')].at(-1);
  emptyRow(openSizes(h, added.dataset.colorId));
  const gray = openSizes(h, 'gray');
  const firstMeasurement = emptyRow(gray).querySelector('input[type="number"]');
  firstMeasurement.focus();
  h.input(firstMeasurement, '9');
  assert.equal(h.document.activeElement, gray.querySelector('input[type="number"]'));
  h.input(h.document.activeElement, '95');
  h.input(gray.querySelector('.ct-size-row input[placeholder="如 M"]'), 'S');
  assert.equal(gray.querySelectorAll('.ct-size-row').length, 1);
  await saveInline(h);
  const [blackSaved, graySaved, newSaved] = h.writes.at(-1).variants[0].colors;
  assert.deepEqual(blackSaved.sizes, [medium]);
  assert.equal(graySaved.sizes.length, 1);
  assert.equal(graySaved.sizes[0].name, 'S');
  assert.equal(graySaved.sizes[0].chestCm, 95);
  assert.deepEqual(newSaved.sizes, []);
  assert.deepEqual(h.writes.at(-1).variants[1].colors, second.colors);

  openSizes(h,'gray').querySelector('.ct-size-row button').click();
  emptyRow(gray);
  await saveInline(h);
  assert.deepEqual(h.writes.at(-1).variants[0].colors.map(c => c.sizes), [[medium], [], []]);
  const reopened = await workspace(t, store);
  assert.equal(reopened.get('.ct-size-row'),null);
  emptyRow(openSizes(reopened,'gray'));
});

test('leaving the capture page or resetting the organization releases the active size dialog', async t => {
  const h = await workspace(t, {template:storedTemplate()});
  const win = h.document.defaultView;
  const dialog = openMasterSizes(h);
  win.dispatchEvent(new win.CustomEvent('heyi:commerce-section-entered', {
    detail:{route:'product-print-capture'}
  }));
  assert.equal(dialog.open,false);
  assert.equal(dialog.querySelector('.ct-size-row'),null);
  win.dispatchEvent(new win.CustomEvent('heyi:commerce-section-entered', {
    detail:{route:'product-capture-templates'}
  }));
  openMasterSizes(h);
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
  template.masterSizes = structuredClone(variant.colors[0].sizes);
  variant.colors.push(
    {id:'apr', name:'杏色', hex:'#F5EBD2', colorCode:'APR', sizes:[]},
    {id:'white', name:'白色', hex:'#FFFFFF', colorCode:'WH', sizes:[{id:'unfinished',name:'',sizeCode:'L'}]}
  );
  const h = await workspace(t, {template});
  const summary = id => openSizes(h,id).querySelector('.ct-size-summary').textContent;
  assert.match(summary('black'), /尺码（1）.*L.*7 行待填写/);
  assert.match(summary('white'), /尺码（0）.*1 行待填写/);
  chooseCopyTargets(openMasterSizes(h), 'all');
  await saveSizes(h);
  assert.equal(h.get('#ct-size-dialog').open,true);
  assert.equal(h.writes.length,0);
  assert.match(h.get('#ct-size-dialog [role=status]:not([hidden])').textContent, /同名或同编码/);
  assert.equal(openSizes(h,'apr').querySelector('.ct-size-row input').value, '');
  assert.equal(openSizes(h,'white').querySelector('input[maxlength="16"]').value, 'L');
  chooseCopyTargets(openMasterSizes(h), 'apr');
  await saveSizes(h);
  assert.equal(h.writes.length,1);
  assert.equal(openSizes(h,'apr').querySelectorAll('.ct-size-row').length,1);
  closeSizes(h);
  const [black,apricot,white] = h.writes[0].variants[0].colors;
  assert.deepEqual(black.sizes.slice(0,7),draftRows);
  assert.equal(apricot.sizes[0].name, 'L');
  assert.deepEqual(white.sizes, [{id:'unfinished',name:'',sizeCode:'L'}]);
});

test('only a ready size enables choosing a destination and invalid measurements disable copying', async t => {
  const template = storedTemplate(), colors = template.variants[0].colors;
  colors[0].sizes = [{id:'draft-s',name:''}];
  colors.push({id:'white',name:'白色',hex:'#FFFFFF',colorCode:'WH',sizes:[{id:'m',name:'M'}]});
  template.masterSizes = structuredClone(template.variants[0].colors[0].sizes);
  const h = await workspace(t, {template});
  const chart = openMasterSizes(h), menu = chart.querySelector('.ct-size-copy');
  assert.equal(menu.hidden,true);
  h.input(chart.querySelector('.ct-size-row input'), 'S');
  assert.equal(menu.querySelector('input:checked'),null);
  const chest = chart.querySelector('input[type="number"]');
  chooseCopyTargets(chart,'white');
  for (const value of ['-2','1000','90.001']) {
    h.input(chest,value);
    assert.match(chart.querySelector('.ct-size-summary').textContent,/尺码（0）/);
    assert.equal(menu.hidden,true);
  }
  h.input(chest,'98.01');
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
  template.masterSizes = structuredClone(variant.sizes);
  const store = {template};
  const h = await workspace(t, store);
  const chest = root => root.querySelector('.ct-size-row input[type=number]');
  assert.equal(chest(openSizes(h, 'black')).value, '102');
  assert.equal(chest(openSizes(h, 'red')).value, '102');
  assert.equal(chest(openSizes(h, 'gray')).value, '');

  const black = openMasterSizes(h);
  h.input(chest(black), '104');
  chooseCopyTargets(black,'gray');
  await saveSizes(h);
  assert.equal(black.open,false);
  assert.equal(chest(openSizes(h, 'gray')).value, '104');
  assert.equal(chest(openSizes(h, 'red')).value, '102');
  chooseCopyTargets(openMasterSizes(h),'all');
  await saveSizes(h);
  h.input(chest(openSizes(h, 'red')), '105');
  await saveInline(h);
  assert.equal(chest(openSizes(h, 'black')).value, '104');
  closeSizes(h);

  const groups = h.writes.at(-1).variants[0].colors.map(color => color.sizes[0]);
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
  const newColor = h.get('#ct-colors .ct-size-open').dataset.colorId;
  h.input(openSizes(h,newColor).querySelector('.ct-size-row input[type=number]'),'112');
  await saveInline(h);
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
  const readOnlyArrow = sizeButton(reader,'black');
  assert.equal(readOnlyArrow.textContent.trim(),'');
  assert.equal(readOnlyArrow.getAttribute('aria-label'),'Black · 查看尺码');
  assert.equal(reader.get('#ct-size-bulk').hidden,true);
  const readOnly = openSizes(reader,'black');
  assert.equal(readOnly.querySelector('.ct-size-row input').value,'Small');
  assert.ok([...readOnly.querySelectorAll('input,button')].filter(el=>el.id!=='ct-size-close')
    .every(el=>el.disabled || el.closest('[hidden]')), 'read-only charts cannot modify sizes');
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

function openMasterSizes(h) {
  closeSizes(h);
  const trigger = h.get('#ct-size-bulk');
  assert.equal(trigger.tagName,'BUTTON');
  assert.equal(trigger.hidden,false);
  trigger.click();
  const dialog = h.get('#ct-size-dialog');
  assert.equal(dialog.open,true);
  assert.equal(h.get('#ct-size-title').textContent.trim(),'全局尺码');
  return dialog;
}

function switchSizeStyle(h, value) {
  const selector = h.get('#ct-select-style');
  selector.value = value;
  selector.dispatchEvent(new h.document.defaultView.Event('change',{bubbles:true}));
}

test('a deliberately empty master starts with an editable row and may be saved as a draft', async t => {
  const template = storedTemplate(), first = template.variants[0];
  template.masterSizes = [];
  const white = {id:'white',name:'白色',colorCode:'WH',hex:'#FFFFFF',
    sizes:[{id:'white-m',name:'Medium',sizeCode:'M',chestCm:70}]};
  first.colors.push(white);
  first.sizes = [{id:'legacy',name:'Small',sizeCode:'S',chestCm:60}];
  const store = {template}, h = await workspace(t,store);
  const dialog = openMasterSizes(h);
  assert.deepEqual([...dialog.querySelectorAll('.ct-size-row input')].map(input=>input.value),Array(6).fill(''));
  const bulk = h.get('#ct-size-bulk');
  closeSizes(h);
  assert.equal(h.document.activeElement,bulk);
  assert.equal(h.writes.length,0);
  openMasterSizes(h);
  h.input(dialog.querySelector('input[type=number]'),'64');
  await saveSizes(h);
  assert.equal(h.writes.length,1);
  assert.equal(h.writes[0].draft,true,'Incomplete master charts must use the draft save protocol');
  assert.equal(h.writes[0].variants[0].styleMasterSizes[0].chestCm,64);
  assert.deepEqual(h.writes[0].variants[0].sizes,first.sizes);
  assert.deepEqual(h.writes[0].variants[0].colors[1].sizes,white.sizes);
  const reopened = await workspace(t,store);
  const reopenedMaster = openMasterSizes(reopened);
  assert.equal(reopenedMaster.querySelector('input[type=number]').value,'64');
  assert.equal(reopenedMaster.querySelector('.ct-size-row input').value,'');
});

test('finishing an inherited draft chart saves a completed style even if the legacy snapshot is incomplete', async t => {
  const template = storedTemplate();
  const oldChart = [{id:'draft-s',name:'',sizeCode:'',chestCm:64}];
  template.masterSizes = oldChart;
  const store = {template}, h = await workspace(t,store);
  const master = openMasterSizes(h);
  const [name, code] = master.querySelectorAll('.ct-size-row input');
  h.input(name,'Small');
  h.input(code,'S');
  await saveSizes(h);
  const [body] = h.writes;
  assert.equal(body.draft,false);
  assert.deepEqual(body.variants[0].styleMasterSizes,[{...oldChart[0],name:'Small',sizeCode:'S'}]);
  assert.deepEqual(body.masterSizes,oldChart);
});

test('legacy templates seed independent master charts that apply only to selected colors in the active style', async t => {
  const template = storedTemplate(), first = template.variants[0];
  first.colors[0].sizes = [{id:'black-m',name:'Medium',sizeCode:'M',chestCm:60}];
  first.colors.push({id:'white',name:'白色',colorCode:'WH',hex:'#FFFFFF',sizes:[]});
  const second = structuredClone(first);
  Object.assign(second,{id:'hood',name:'Hood',styleCode:'B02',listingProfiles:[]});
  second.colors[0].sizes[0].chestCm=59;
  template.variants.push(second);
  template.masterSizes = [{id:'master-m',name:'Medium',sizeCode:'M',chestCm:65}];
  const store = {template}, h = await workspace(t,store);
  let master = openMasterSizes(h);
  const chest = root=>root.querySelector('input[type=number]');
  assert.equal(chest(master).value,'65');
  h.input(chest(master),'72');
  await saveSizes(h);
  assert.equal(h.writes.length,1);
  assert.equal(h.writes[0].variants[0].styleMasterSizes[0].chestCm,72);
  for (const [i,style] of [first,second].entries()) assert.deepEqual(h.writes[0].variants[i].colors,style.colors);
  const page = await workspace(t,store);
  switchSizeStyle(page,'hood');
  master = openMasterSizes(page);
  assert.equal(chest(master).value,'65');
  assert.equal(page.get('#ct-size-save').textContent.trim(),'保存');
  assert.equal(master.querySelector('.ct-size-copy').open,true);
  assert.deepEqual([...master.querySelectorAll('.ct-size-copy input')].map(input=>input.value),['all','black','white']);
  chooseCopyTargets(master,'white');
  assert.equal(page.get('#ct-size-save').textContent.trim(),'应用');
  await previewSizes(page);
  assert.deepEqual(reviewColors(page,'empty'),['白色']);
  assert.equal(page.writes.length,0);
  await confirmSizes(page);
  assert.equal(page.writes.length,1);
  const saved = page.writes[0];
  assert.deepEqual(saved.variants[0].colors,first.colors);
  assert.deepEqual(saved.variants[1].colors[0],second.colors[0]);
  assert.equal(saved.variants[1].colors[1].sizes[0].chestCm,65);
  assert.notEqual(saved.variants[1].colors[1].sizes[0].id,saved.variants[1].styleMasterSizes[0].id);
  const white = openSizes(page,'white');
  page.input(chest(white),'75');
  await saveInline(page);
  const fresh = await workspace(t,store);
  switchSizeStyle(fresh,'hood');
  assert.equal(chest(openMasterSizes(fresh)).value,'65');
  assert.equal(chest(openSizes(fresh,'white')).value,'75');
  switchSizeStyle(fresh,'shirt');
  assert.equal(chest(openMasterSizes(fresh)).value,'72');
  assert.equal(chest(openSizes(fresh,'white')).value,'');
});

test('inline color measurements autosave and an open chart refreshes after a confirmed master update', async t => {
  const template = storedTemplate();
  const colorSize = {id:'black-s',name:'Small',sizeCode:'S',chestCm:66};
  template.variants[0].colors[0].sizes = [colorSize];
  template.masterSizes = [{...colorSize,id:'master-s',chestCm:72}];
  const store = {template}, h = await workspace(t,store);
  const inline = openSizes(h,'black');
  h.input(inline.querySelector('input[type=number]'),'68');
  await new Promise(resolve=>setTimeout(resolve,750));
  assert.equal(h.writes.length,1);
  assert.equal(h.writes[0].variants[0].colors[0].sizes[0].chestCm,68);
  assert.equal(h.writes[0].variants[0].styleMasterSizes[0].chestCm,72);
  chooseCopyTargets(openMasterSizes(h),'black');
  await previewSizes(h);
  assert.deepEqual(reviewColors(h,'changed'),['Black']);
  assert.equal(inline.querySelector('input[type=number]').value,'68');
  await confirmSizes(h);
  assert.equal(h.writes.length,2);
  assert.equal(h.get('#ct-size-dialog').open,false);
  assert.equal(inline.hidden,false);
  assert.equal(inline.querySelector('input[type=number]').value,'72');
  inline.querySelector('.ct-size-row button').click();
  await saveInline(h);
  assert.deepEqual(h.writes.at(-1).variants[0].colors[0].sizes,[]);
  assert.equal(h.writes.at(-1).variants[0].styleMasterSizes[0].chestCm,72);
});

test('新增版型 independently copies the selected master and color charts, including edits and empty charts', async t => {
  const template = storedTemplate(), source = template.variants[0];
  const fullRow = {id:'master-s', name:'Small', sizeCode:'S', chestCm:66, lengthCm:48, shoulderCm:28, sleeveCm:28};
  template.masterSizes = [{...fullRow,id:'legacy-s',chestCm:52}];
  source.styleMasterSizes = [fullRow,{...fullRow,id:'master-m',name:'Medium',sizeCode:'M',chestCm:68}];
  source.colors[0].sizes = [{...fullRow,id:'black-s',chestCm:61}];
  const store = {template}, h = await workspace(t,store);
  const chest = root => root.querySelector('input[type=number]');
  const fields = rows => rows.map(({id,...values}) => values);
  assert.equal(h.get('#ct-copy-style').textContent.trim(),'新增版型');
  h.get('#ct-copy-style').click();
  const copyId = h.get('#ct-select-style').value;
  const master = openMasterSizes(h);
  assert.equal(master.querySelectorAll('.ct-size-row').length,2);
  assert.equal(chest(master).value,'66');
  h.input(chest(master),'80');
  await saveSizes(h);
  const [original, copied] = h.writes.at(-1).variants;
  assert.deepEqual(original.styleMasterSizes,source.styleMasterSizes);
  assert.deepEqual(fields(copied.styleMasterSizes),[{...fields(source.styleMasterSizes)[0],chestCm:80},fields(source.styleMasterSizes)[1]]);
  assert.deepEqual(fields(copied.colors[0].sizes),fields(source.colors[0].sizes));
  const ids = [original, copied].flatMap(style => [...style.styleMasterSizes,...style.colors[0].sizes].map(row => row.id));
  assert.equal(new Set(ids).size,ids.length);
  assert.notEqual(copied.colors[0].id,source.colors[0].id);

  const reopened = await workspace(t,store);
  assert.equal(chest(openMasterSizes(reopened)).value,'66');
  closeSizes(reopened);
  switchSizeStyle(reopened,copyId);
  assert.equal(chest(openMasterSizes(reopened)).value,'80');
  closeSizes(reopened);
  reopened.get('#ct-add-style').click();
  assert.equal(chest(openMasterSizes(reopened)).value,'');
  closeSizes(reopened);
  reopened.get('#ct-copy-style').click();
  assert.equal(chest(openMasterSizes(reopened)).value,'');
  closeSizes(reopened);
  reopened.get('#ct-save').click();
  await new Promise(setImmediate);
  assert.deepEqual(reopened.writes[0].variants.slice(2).map(style => style.styleMasterSizes),[[],[]]);
  assert.deepEqual(reopened.writes[0].masterSizes,template.masterSizes);
});

test('a style accepts a second image, can clear its back, and always keeps its original front', async t => {
  const store = {template:storedTemplate()};
  store.template.variants[0].image = '/images/front';
  const page = await workspace(t, store), win = page.document.defaultView;
  const file = new win.File(['back'], 'back.png', {type: 'image/png'});
  const input = page.get('#ct-back-input');
  Object.defineProperty(input, 'files', {value:[file]});
  input.dispatchEvent(new win.Event('change'));
  await new Promise(setImmediate);
  assert.match(page.get('#ct-back-image').src, /images\/second$/);
  assert.match(page.get('#ct-product-image').src, /images\/front$/);
  page.get('#ct-save').click();
  await new Promise(setImmediate);
  assert.equal(page.writes[0].variants[0].backImageId, 'second-image');
  assert.equal(page.writes[0].variants[0].imageId, 'image');
  Object.assign(store.template.variants[0], {image:'/images/front',backImage:'/images/second',backFilename:'back.png'});
  const reopened = await workspace(t, store);
  assert.equal(reopened.get('#ct-back-filename').textContent, 'back.png');
  reopened.get('#ct-remove-back').click();
  reopened.get('#ct-save').click();
  await new Promise(setImmediate);
  assert.equal(reopened.get('#ct-back-image').hidden, true);
  assert.equal(reopened.writes[0].variants[0].backImageId, '');
  assert.equal(reopened.writes[0].variants[0].imageId, 'image');
});
