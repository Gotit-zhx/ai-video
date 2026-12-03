const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { test } = require('node:test');
const { resolve } = require('node:path');
const { JSDOM } = require('../../scripts/ci/qa/node_modules/jsdom');

const html = readFileSync(resolve(__dirname, '../index.html'), 'utf8');
const source = readFileSync(resolve(__dirname, '../product-print-capture.js'), 'utf8');
const captureId = '11111111-2222-4333-8444-555555555555';
const otherCaptureId = '22222222-2222-4333-8444-555555555555';
const endpoint = '/api/v1/product-print-capture';
const flush = () => new Promise(setImmediate);
const photos = ['a', 'b', 'c'].map(id => ({id, url: `/${id}.png`}));
const result = imageId => ({id: `print-${imageId}`, imageId, status: 'READY', imageUrl: `/print-${imageId}.png`});

const shortSleeve = {id: 'style', name: '短袖', variants: [{image: '/base.png', styleCode: 'A01'}]};

async function workspace(t, submit, history = [], styles = {ready: [shortSleeve], editable: [shortSleeve]},
                         recover = async entry => entry, retryBanana = async entry => entry, analyze = () => [{side:'FRONT', description:'胸前印花'}]) {
  const dom = new JSDOM(html, {
    url: `https://example.test/#product-print-capture?capture=${captureId}`,
    runScripts: 'outside-only'
  });
  t.after(() => dom.window.close());
  const { window } = dom;
  const get = name => window.document.querySelector(`#pc-${name}`);
  const submissions = [];
  const resultLookups = [];
  const drafts = [];
  const bulk = [];
  const sourceReads = [];
  const uploads = [];
  const removals = [];
  let remaining = photos.slice();
  window.HTMLDialogElement.prototype.showModal = function () { this.open = true; };
  window.HTMLDialogElement.prototype.close = function () { this.open = false; };
  window.HTMLCanvasElement.prototype.toBlob = function (callback) {
    callback(new window.Blob(['fixture'], {type: 'image/png'}));
  };
  window.openProductBulkUpload = async (history, draft) => bulk.push({history, draft});
  window.currentUser = { organizationId: 'company', userId: 'user' };
  window.hasAnyPermission = () => true;
  window.Image = class {
    naturalWidth = 2;
    naturalHeight = 2;
    async decode() {}
  };
  window.HTMLCanvasElement.prototype.getContext = () => ({
    drawImage() {}, clearRect() {}, getImageData: () => ({data: new Uint8Array(16).fill(255)})
  });
  window.api = async (path, options) => {
    const success = data => ({success: true, data});
    const captures = [{id: captureId, title: '示例', sourcePlatform: 'SHOPEE'},
      {id: otherCaptureId, title: '新款', sourcePlatform: 'TIKTOK_SHOP'}];
    if (path === endpoint) return success(captures);
    if (path === endpoint + '/uploads') {
      uploads.push(options.body);
      return success({captureId});
    }
    if (path.startsWith(`${endpoint}/${captureId}/images/`)) {
      assert.equal(options.method, 'DELETE');
      const id = path.split('/').at(-1);
      removals.push(id);
      remaining = remaining.filter(photo => photo.id !== id);
      return success({captureId, title: captures[0].title, images: remaining});
    }
    const selected = captures.find(item => path === `${endpoint}/${item.id}`);
    if (selected) {
      sourceReads.push(path);
      return success({captureId: selected.id, title: selected.title, images: selected.id === captureId ? remaining : photos});
    }
    if (path === `${endpoint}/${captureId}/results`) return success(history);
    if (path === `${endpoint}/${otherCaptureId}/results`) return success([]);
    const lookup = history.find(entry => path === `${endpoint}/results/${entry.id}/archive`);
    if (lookup) {
      assert.equal(options.method, 'POST');
      resultLookups.push(lookup.id);
      return success(await recover(lookup, history));
    }
    const rejected = history.find(entry => path === `${endpoint}/results/${entry.id}/banana`);
    if (rejected) {
      assert.equal(options.method, 'POST');
      assert.equal(JSON.parse(options.body).confirmed, true);
      return success(await retryBanana(rejected, history));
    }
    if (path.startsWith('/api/v1/product-capture-templates?')) {
      const items = path.includes('readyOnly=true') ? styles.ready : styles.editable;
      if (!items) throw new Error('款式暂不可用');
      return success({total: items.length, items});
    }
    if (path === `${endpoint}/${captureId}/production`) {
      drafts.push(options.body);
      return success({id: 'draft-id', title: '印花上衣', status: 'READY', stock: 18});
    }
    if (path === `${endpoint}/${captureId}/analyze-print-sides`) {
      const {imageId,confirmed} = JSON.parse(options.body);
      assert.equal(confirmed,true);
      return success({imageId, prints: await analyze(imageId)});
    }
    assert.equal(path, `${endpoint}/${captureId}/extract`);
    const imageId = JSON.parse(options.body).imageId;
    assert.equal(JSON.parse(options.body).confirmed, true);
    const {sourceSide} = JSON.parse(options.body);
    submissions.push({imageId, sourceSide, key: options.headers['Idempotency-Key']});
    return success(await submit(imageId, history, sourceSide));
  };
  window.document.querySelector('#print-capture-workspace').hidden = false;
  window.eval(source);
  await flush();

  return {
    window, get, drafts, bulk, sourceReads, uploads, removals,
    submissions, resultLookups,
    resultButtons: () => [...get('results').querySelectorAll('[data-result]')],
    sourceImages: () => [...get('source-images').querySelectorAll('input')],
    extract: async () => {
      if (get('extract').textContent.startsWith('识别')) {
        get('confirm-model').click();
        get('extract').click();
        await flush();
      }
      get('confirm-model').click();
      get('extract').click();
      await flush();
    },
    chooseStyle: async (id = 'style') => {
      get('style').value = id;
      get('style').dispatchEvent(new window.Event('change'));
      await flush();
    }
  };
}

test('the selected capture toggles all left-side details while preserving the preview and selections', async t => {
  const app = await workspace(t, result, [result('a')]);
  await app.chooseStyle();
  const toggle = app.get('recent-toggle');
  const panel = app.get('capture-panel');
  const row = app.get('current-capture');
  const details = ['search', 'source-section', 'print-section', 'result-section'].map(app.get);
  const hiddenInWorkspace = element => element.closest('#print-capture-workspace [hidden]');
  app.sourceImages()[1].click();
  app.get('search').value = '示例';
  assert.equal(toggle.getAttribute('aria-controls'), panel.id);
  assert.equal(row.getAttribute('aria-controls'), panel.id);
  assert.equal(toggle.getAttribute('aria-expanded'), 'true');
  assert.equal(hiddenInWorkspace(app.get('canvas')), null);
  assert.ok(details.every(detail => !hiddenInWorkspace(detail)));

  app.sourceImages()[1].focus();
  toggle.click();
  assert.equal(panel.hidden, true);
  assert.equal(toggle.getAttribute('aria-expanded'), 'false');
  assert.equal(hiddenInWorkspace(row), null);
  assert.ok(details.every(detail => hiddenInWorkspace(detail) === panel));
  assert.equal(app.window.document.activeElement, toggle);
  assert.equal(app.get('product-title').textContent, '示例');
  assert.equal(hiddenInWorkspace(app.get('canvas')), null);

  toggle.click();
  assert.equal(panel.hidden, false);
  assert.equal(toggle.getAttribute('aria-expanded'), 'true');
  assert.equal(app.get('search').value, '示例');

  row.focus();
  row.click();
  assert.equal(panel.hidden, true);
  assert.equal(toggle.getAttribute('aria-expanded'), 'false');
  assert.equal(row.getAttribute('aria-expanded'), 'false');
  assert.equal(row.hidden, false);
  assert.equal(app.window.document.activeElement, row);
  assert.equal(hiddenInWorkspace(app.get('canvas')), null);
  assert.equal(app.get('style').value, shortSleeve.id);
  assert.equal(app.sourceReads.length, 1);

  row.click();
  assert.equal(panel.hidden, false);
  assert.ok(details.every(detail => !hiddenInWorkspace(detail)));
  assert.equal(app.sourceImages()[1].checked, true);
  assert.equal(row.getAttribute('aria-expanded'), 'true');
  assert.equal(row.getAttribute('aria-current'), 'true');
  assert.equal(app.get('search').value, '示例');
  assert.equal(app.sourceReads.length, 1);

  app.get('search').value = '新款';
  app.get('search').dispatchEvent(new app.window.Event('input'));
  assert.equal(app.get('current-capture-title').textContent, '示例');
  assert.equal(row.hidden, false);
  app.get('recent').querySelector('button').click();
  await flush();
  assert.equal(panel.hidden, false);
  assert.equal(app.get('current-capture-title').textContent, '新款');
  assert.equal(app.get('current-capture-platform').textContent, 'TikTok Shop');
  assert.equal(app.get('recent').children.length, 0);
  assert.deepEqual(app.sourceReads, [`${endpoint}/${captureId}`, `${endpoint}/${otherCaptureId}`]);
});

test('deleting selected source images persists when reopened and keeps earlier print results', async t => {
  const app = await workspace(t, result, [result('a')]);
  const removeButtons = () => [...app.get('source-images').querySelectorAll('button')];
  app.window.confirm = () => false;
  removeButtons()[1].click();
  await flush();
  assert.deepEqual(app.removals, []);

  app.window.confirm = () => true;
  app.sourceImages()[1].click();
  app.get('confirm-model').click();
  removeButtons()[1].click();
  await flush();
  assert.deepEqual(app.removals, ['b']);
  assert.deepEqual(app.sourceImages().map(input => input.value), ['a', 'c']);
  assert.equal(app.get('confirm-model').checked, false);
  assert.deepEqual(app.resultButtons().map(button => button.dataset.result), ['print-a']);

  app.get('recent').querySelector('button').click();
  await flush();
  app.get('recent').querySelector('button').click();
  await flush();
  assert.deepEqual(app.sourceImages().map(input => input.value), ['a', 'c']);
  removeButtons()[0].click();
  await flush();
  removeButtons()[0].click();
  await flush();
  assert.deepEqual(app.removals, ['b', 'a', 'c']);
  assert.equal(app.get('photo-count').textContent, '0');
  assert.match(app.get('source-status').textContent, /暂无商品图/);
  assert.deepEqual(app.resultButtons().map(button => button.dataset.result), ['print-a']);
  assert.deepEqual(app.submissions, []);
});

test('a batch continues after one refusal and completed prints remain selectable', async t => {
  const app = await workspace(t, (imageId, history) => {
    if (imageId === 'b') {
      history.push({id: 'rejection-b', imageId, status: 'REJECTED', message: '图片内容未通过服务商审核'});
      throw Object.assign(new Error('图片内容未通过服务商审核；同一请求不会自动重试生图'), {status: 409});
    }
    const saved = result(imageId);
    history.push(saved);
    return saved;
  });
  for (const input of app.sourceImages()) input.click();
  assert.equal(app.get('extract').textContent, '识别 3 张图的印花面');
  assert.equal(app.get('extract').disabled, true);
  await app.extract();
  assert.deepEqual(app.submissions.map(entry => entry.imageId), ['a', 'b', 'c']);
  assert.equal(new Set(app.submissions.map(entry => entry.key)).size, 3);
  assert.match(app.get('results').textContent, /未通过服务商审核/);
  assert.equal(app.resultButtons().length, 2);
  assert.equal(app.get('confirm-model').checked, false);
  await app.chooseStyle();
  assert.equal(app.get('canvas').hidden, false);
  app.resultButtons()[1].click();
  await flush();
  assert.equal(app.get('canvas').hidden, false);
  assert.equal(app.get('style').value, 'style');
  assert.equal(app.resultButtons()[1].getAttribute('aria-pressed'), 'true');
  app.sourceImages()[0].click();
  await flush();
  assert.equal(app.resultButtons()[0].getAttribute('aria-pressed'), 'true');
  assert.equal(app.get('extract').disabled, true);
  assert.equal(app.submissions.length, 3);
});

test('opening a saved capture restores ready and uncertain results without calling the model', async t => {
  const app = await workspace(t, () => assert.fail('prior extraction must not submit again'), [
    result('a'), {id: 'pending-b', imageId: 'b', status: 'UNKNOWN'}
  ]);
  assert.equal(app.resultButtons()[0].dataset.result, 'print-a');
  assert.match(app.get('results').textContent, /结果待核查/);
  assert.equal(app.sourceImages()[1].disabled, true);
  app.get('refresh-results').click();
  await flush();
  assert.equal(app.resultButtons().length, 1);
  assert.equal(app.submissions.length, 0);
  assert.deepEqual(app.resultLookups, ['pending-b']);
});

test('refresh recovers only the original unsettled request and shows the recovered image', async t => {
  const rejected = {id: 'rejected-b', imageId: 'b', status: 'REJECTED', message: '第三方内容限制'};
  const pending = {id: 'pending-c', imageId: 'c', status: 'UNKNOWN'};
  const app = await workspace(t, () => assert.fail('refresh must not submit generation'),
    [result('a'), rejected, pending], undefined, (entry, history) => {
      assert.equal(entry.id, pending.id);
      const recovered = {...result('c'), id: pending.id};
      history[2] = recovered;
      return recovered;
    });
  app.get('refresh-results').click();
  await flush();
  assert.deepEqual(app.resultLookups, ['pending-c']);
  assert.deepEqual(app.resultButtons().map(button => button.dataset.result), ['print-a', 'pending-c']);
  assert.match(app.get('results').textContent, /第三方内容限制/);
  assert.equal(app.submissions.length, 0);
});

test('a historic refusal switches to Banana only after confirming the selected image', async t => {
  const rejected = {id: 'rejected-b', imageId: 'b', status: 'REJECTED', bananaRetry: true};
  let bananaCalls = 0;
  const app = await workspace(t, () => assert.fail('primary request must not be resubmitted'),
    [rejected], undefined, undefined, (entry, history) => {
      assert.equal(entry.id, rejected.id);
      bananaCalls++;
      const recovered = {...result('b'), id: rejected.id};
      history[0] = recovered;
      return recovered;
    });
  const button = app.get('results').querySelector('button');
  assert.equal(button.textContent, '用 Banana 提取');
  app.window.confirm = () => false;
  button.click();
  await flush();
  assert.equal(bananaCalls, 0);
  app.window.confirm = () => true;
  button.click();
  await flush();
  assert.equal(bananaCalls, 1);
  assert.equal(app.resultButtons()[0].dataset.result, rejected.id);
  assert.equal(app.submissions.length, 0);
});

test('a saved print is previewed before a style is selected, even without a usable style', async t => {
  const app = await workspace(t, () => assert.fail('history is read only'), [result('a')], {ready: [], editable: []});
  assert.equal(app.get('canvas').hidden, false);
  assert.equal(app.get('canvas').dataset.preview, 'artwork');
  assert.equal(app.get('composition-heading').textContent, '印花预览');
  assert.equal(app.get('arrange').disabled, true);
  assert.equal(app.get('download').disabled, true);
  assert.match(app.get('template-state').textContent, /上传款式底图/);
});

test('a draft with a base image can be selected before its style name is filled in', async t => {
  const draft = {id: 'draft', draft: true, name: 'txu', variants: [{name: '', image: '/draft.png', styleCode: 'B02'}]};
  const app = await workspace(t, () => assert.fail('style selection is read only'), [result('a')], {
    ready: [shortSleeve],
    editable: [
      {...shortSleeve, draft: true, name: '未完成修改', variants: []},
      draft,
      {id: 'empty-draft', draft: true, name: '没有底图', variants: [{}]}
    ]
  });
  const labels = [...app.get('style').options].map(option => option.textContent);
  assert.deepEqual(labels, ['选择款式', '短袖 · A01', 'txu · B02 · 草稿']);
  await app.chooseStyle('draft');
  assert.equal(app.get('canvas').dataset.preview, 'composition');
  assert.equal(app.get('download').disabled, false);
  await app.chooseStyle('');
  assert.equal(app.get('canvas').dataset.preview, 'artwork');
  assert.equal(app.get('download').disabled, true);
});

test('a template read failure does not hide a loaded print', async t => {
  const app = await workspace(t, () => assert.fail('history is read only'), [result('a')], {ready: [], editable: null});
  assert.equal(app.get('canvas').hidden, false);
  assert.equal(app.get('canvas').dataset.preview, 'artwork');
  assert.match(app.get('template-state').textContent, /款式读取失败/);
});

test('a network failure without a saved attempt can be retried with the same key', async t => {
  let calls = 0;
  const app = await workspace(t, imageId => {
    if (++calls === 1) throw new Error('网络异常');
    return result(imageId);
  });
  app.sourceImages()[0].click();
  await app.extract();
  assert.match(app.get('results').textContent, /网络异常/);
  app.sourceImages()[0].click();
  await app.extract();
  assert.equal(app.submissions.length, 2);
  assert.equal(app.submissions[0].key, app.submissions[1].key);
  assert.equal(app.resultButtons().length, 1);
});


test('outline dragging and resizing update placement and the adjusted PNG goes to shop selection', async t => {
  const latest = {...shortSleeve, version: 3, variants: [{...shortSleeve.variants[0], colors: [{name: '黑色', colorCode: 'BK'}, {name: '红色', colorCode: 'RED'}], sizes: [{name: 'Small'}, {name: 'Medium'}]}]};
  const app = await workspace(t, () => assert.fail('production must not extract again'), [result('a')],
    {ready: [shortSleeve], editable: [latest]});
  const {get, window} = app;
  assert.equal(get('produce').disabled, true);
  await app.chooseStyle();
  const box = get('print-box');
  box.setPointerCapture = () => {};
  get('canvas').getBoundingClientRect = () => ({left: 0, top: 0, width: 100, height: 100});
  function pointer(target, type, clientX, clientY) {
    const event = new window.MouseEvent(type, {bubbles: true, button: 0, clientX, clientY});
    Object.defineProperty(event, 'pointerId', {value: 1});
    target.dispatchEvent(event);
  }
  pointer(box, 'pointerdown', 40, 40);
  pointer(box, 'pointermove', 50, 45);
  assert.ok(Number(get('x').value) > 50);
  assert.ok(Number(get('y').value) > 43);
  pointer(box, 'lostpointercapture', 50, 45);
  pointer(get('print-resize'), 'pointerdown', 60, 60);
  pointer(box, 'pointermove', 70, 70);
  assert.ok(Number(get('size').value) > 26);
  get('produce').click();
  assert.equal(get('production-form'), null);
  await flush();
  assert.equal(app.drafts.length, 1);
  assert.equal(app.drafts[0].get('image').name, 'composition.png');
  const settings = app.drafts[0].get('settings');
  assert.equal(settings.type, 'application/json');
  const settingsJson = await new Promise(resolve => {
    const reader = new window.FileReader();
    reader.onload = () => resolve(JSON.parse(reader.result));
    reader.readAsText(settings);
  });
  assert.deepEqual(settingsJson, {resultId: 'print-a', templateId: 'style', templateVersion: 3, templateOnly:true});
  assert.equal(app.bulk[0].draft.id, 'draft-id');
  assert.equal(app.bulk[0].draft.printProduction, true);
  assert.equal(get('production-status').hidden, true);
});

test('selected styles keep independent placements and submit their own PNGs in template order', async t => {
  const styles = [{id:'tee', name:'星花印花', version:7, variants:[
    {id:'slant',name:'斜肩款',styleCode:'A12',image:'/slant.png'},
    {id:'crew',name:'圆领款',styleCode:'B02',image:'/crew.png'}
  ]}];
  const app = await workspace(t, () => assert.fail('saved print'), [result('a')], {ready:styles,editable:styles});
  const {window, get} = app;
  const images = new WeakMap();
  window.HTMLCanvasElement.prototype.getContext = function() {
    const target = this;
    return {
      clearRect() { images.set(target, {}); },
      drawImage(source, ...args) {
        const frame = images.get(target) || {};
        if (source.src) frame.base = new URL(source.src).pathname;
        if (args.length === 8) frame.x = args[4];
        images.set(target, frame);
      }
    };
  };
  window.HTMLCanvasElement.prototype.toBlob = function(cb) {
    cb(new window.Blob([JSON.stringify(images.get(this))], {type:'image/png'}));
  };
  function chooseSize(value) {
    get('x').value = value;
    get('x').dispatchEvent(new window.Event('input'));
  }
  async function edit(id) {
    get('preview-variant').value = id;
    get('preview-variant').dispatchEvent(new window.Event('change'));
    await flush();
  }
  const read = blob => new Promise(resolve => {
    const reader = new window.FileReader();
    reader.onload = () => resolve(JSON.parse(reader.result));
    reader.readAsText(blob);
  });
  await app.chooseStyle('tee');
  assert.equal(get('variants').hidden, false);
  assert.equal(get('variant-choices').querySelectorAll('input:checked').length,2);
  get('arrange').click();
  chooseSize(10);
  await edit('crew');
  assert.equal(get('placement').hidden, false);
  assert.equal(get('x').value,'50');
  chooseSize(90);
  await edit('slant');
  assert.equal(get('x').value,'10');
  get('produce').click();
  await flush();
  assert.equal(app.drafts.length,1);
  const submission = app.drafts[0];
  assert.deepEqual((await read(submission.get('settings'))).variantIds,['slant','crew']);
  const frames = await Promise.all(submission.getAll('image').map(read));
  assert.deepEqual(frames.map(frame=>frame.base),['/slant.png','/crew.png']);
  assert.ok(frames[0].x < frames[1].x);
  assert.equal(app.bulk.length,1);
  assert.equal(app.bulk[0].draft.printVariantCount,2);
  get('variant-choices').querySelector('[value="slant"]').click();
  await flush();
  assert.equal(get('preview-variant').value,'crew');
  assert.equal(get('x').value,'90');
  get('produce').click();
  await flush();
  const subset = app.drafts[1];
  assert.deepEqual((await read(subset.get('settings'))).variantIds,['crew']);
  assert.equal(subset.getAll('image').length,1);
  assert.equal((await read(subset.get('image'))).base,'/crew.png');
  get('variant-choices').querySelector('[value="crew"]').click();
  await flush();
  assert.equal(get('produce').disabled,true);
  assert.equal(get('canvas').dataset.preview,'artwork');
});

test('a failed secondary style image never creates a partial listing draft', async t => {
  const styles = [{id:'tee', name:'双版型', version:1, variants:[
    {id:'slant',name:'斜肩款',styleCode:'A12',image:'/slant.png'},
    {id:'crew',name:'圆领款',styleCode:'B02',image:'/crew.png'}
  ]}];
  const app = await workspace(t, () => assert.fail('saved print'), [result('a')], {ready:styles,editable:styles});
  await app.chooseStyle('tee');
  app.window.Image.prototype.decode = async function() { if (this.src.endsWith('/crew.png')) throw Error('unavailable'); };
  app.get('produce').click();
  await flush();
  assert.match(app.get('production-status').textContent,/圆领款.*底图读取失败/);
  assert.equal(app.drafts.length,0);
  assert.equal(app.bulk.length,0);
  assert.equal(app.get('produce').disabled,false);
});

test('switching print results blocks submission until the new composition is ready', async t => {
  const app = await workspace(t, result, [result('a'), result('b')]);
  await app.chooseStyle();
  const {get, window} = app;
  let finishLoading;
  window.Image.prototype.decode = function () {
    return new Promise(resolve => { finishLoading = resolve; });
  };
  assert.equal(get('produce').disabled, false);
  app.resultButtons().find(button => button.dataset.result === 'print-b').click();
  assert.equal(get('produce').disabled, true);
  get('produce').click();
  await flush();
  assert.equal(app.drafts.length, 0);

  finishLoading();
  await flush();
  assert.equal(get('produce').disabled, false);
  get('produce').click();
  await flush();
  assert.equal(app.drafts.length, 1);
  const settings = await new Promise(resolve => {
    const reader = new window.FileReader();
    reader.onload = () => resolve(JSON.parse(reader.result));
    reader.readAsText(app.drafts[0].get('settings'));
  });
  assert.equal(settings.resultId, 'print-b');
});

test('image upload reopens the same extraction workspace and waits for paid confirmation', async t => {
  const app = await workspace(t, result);
  const {get, window} = app;
  const input = get('upload-files');
  get('recent-toggle').click();
  assert.equal(get('capture-panel').hidden, true);
  assert.equal(get('capture-panel').contains(input), false);
  assert.equal(get('upload-dialog').open, false);
  get('upload').click();
  assert.equal(get('upload-dialog').open, true);
  assert.ok(get('upload-dialog').contains(input));
  assert.equal(input.disabled, false);
  Object.defineProperty(input, 'files', {value:[new window.File(['image'], 'print.png', {type:'image/png'})]});
  input.dispatchEvent(new window.Event('change'));
  await flush();
  assert.equal(app.uploads.length, 1);
  assert.equal(get('upload-dialog').open, false);
  assert.equal(app.uploads[0].getAll('files')[0].name, 'print.png');
  assert.equal(app.sourceImages().filter(input => input.checked).length, 3);
  assert.equal(app.get('extract').disabled, true);
  assert.equal(app.submissions.length, 0);
  await app.extract();
  assert.deepEqual(app.submissions.map(item => item.imageId), ['a', 'b', 'c']);
});

test('uploading files reserves the workspace until the new capture is loaded', async t => {
  const app = await workspace(t, () => assert.fail('old capture must not start another extraction'), [result('a')]);
  await app.chooseStyle();
  const {window, get} = app;
  app.sourceImages()[1].click();
  get('confirm-model').click();
  const originalApi = window.api;
  let finishUpload;
  window.api = (path, options) => path === endpoint + '/uploads'
    ? new Promise(resolve => { finishUpload = () => resolve({success: true, data: {captureId: otherCaptureId}}); })
    : originalApi(path, options);
  const input = get('upload-files');
  get('upload').click();
  Object.defineProperty(input, 'files', {value: [new window.File(['image'], 'new.png', {type: 'image/png'})]});
  input.dispatchEvent(new window.Event('change'));
  assert.equal(get('extract').disabled, true);
  assert.equal(get('produce').disabled, true);
  assert.equal(input.disabled, true);
  get('extract').click();
  get('produce').click();
  finishUpload();
  await flush();
  assert.equal(get('current-capture-title').textContent, '新款');
  assert.equal(input.disabled, false);
  assert.equal(get('confirm-model').checked, false);
  assert.equal(app.submissions.length, 0);
  assert.equal(app.drafts.length, 0);
  assert.ok(window.location.hash.endsWith(otherCaptureId));
});

test('upload dialog accepts a dropped or pasted image and keeps validation errors visible', async t => {
  const app = await workspace(t, result);
  const {get, window} = app;
  const dialog = get('upload-dialog');
  const file = (name, type) => new window.File(['fixture'], name, {type});
  const send = (type, property, files) => {
    const event = new window.Event(type, {cancelable: true});
    Object.defineProperty(event, property, {value: {files}});
    dialog.dispatchEvent(event);
    assert.equal(event.defaultPrevented, true);
  };
  get('upload').click();
  send('drop', 'dataTransfer', [file('invalid.txt', 'text/plain')]);
  assert.match(get('upload-status').textContent, /支持 PNG/);
  assert.equal(dialog.open, true);
  assert.equal(app.uploads.length, 0);
  send('drop', 'dataTransfer', [file('dropped.png', 'image/png')]);
  await flush();
  assert.equal(dialog.open, false);
  get('upload').click();
  send('paste', 'clipboardData', [file('pasted.png', 'image/png')]);
  await flush();
  assert.equal(dialog.open, false);
  assert.deepEqual(app.uploads.map(upload => upload.get('files').name), ['dropped.png', 'pasted.png']);
});

test('returning after replacing the template base image recomposes before allowing a new draft', async t => {
  const initial = {...shortSleeve, version: 1};
  const styles = {ready: [initial], editable: [initial]};
  const app = await workspace(t, result, [result('a')], styles);
  await app.chooseStyle();
  const {get, window} = app;
  get('x').value = '58';
  get('x').dispatchEvent(new window.Event('input'));
  const replacement = {...shortSleeve, version: 2, variants: [{styleCode: 'A01', image: '/new-base.png'}]};
  // The complete template can be saved between the two reads.
  styles.editable = [replacement];
  let finishDecode;
  window.Image.prototype.decode = function () {
    assert.ok(this.src.endsWith('/new-base.png'));
    return new Promise(resolve => { finishDecode = resolve; });
  };
  window.dispatchEvent(new window.CustomEvent('heyi:commerce-section-entered', {detail: {route: 'product-print-capture'}}));
  await flush();
  assert.equal(get('produce').disabled, true);
  get('produce').click();
  assert.equal(app.drafts.length, 0);
  assert.equal(get('style').value, 'style');
  finishDecode();
  await flush();
  assert.equal(get('produce').disabled, false);
  assert.equal(get('canvas').dataset.preview, 'composition');
  assert.equal(get('x').value, '58');
  get('produce').click();
  await flush();
  assert.equal(app.drafts.length, 1);
  const settings = await new Promise(resolve => {
    const reader = new window.FileReader();
    reader.onload = () => resolve(JSON.parse(reader.result));
    reader.readAsText(app.drafts[0].get('settings'));
  });
  assert.equal(settings.templateVersion, 2);
});

test('changing organizations while encoding multiple styles discards the pending submission', async t => {
  const template = {id: 'tee', version: 1, variants: [
    {id: 'first', name: '斜肩款', image: '/first.png'},
    {id: 'second', name: '圆领款', image: '/second.png'}
  ]};
  const app = await workspace(t, result, [result('a')], {ready: [template], editable: [template]});
  await app.chooseStyle('tee');
  let finishDecode;
  app.window.Image.prototype.decode = function () {
    assert.ok(this.src.endsWith('/second.png'));
    return new Promise(resolve => { finishDecode = resolve; });
  };
  app.get('produce').click();
  await flush();
  assert.equal(app.get('variant-choices').disabled, true);
  assert.equal(typeof finishDecode, 'function');
  app.window.currentUser.organizationId = 'another-company';
  app.window.dispatchEvent(new app.window.Event('heyi:company-reset'));
  finishDecode();
  await flush();
  assert.equal(app.drafts.length, 0);
  assert.equal(app.bulk.length, 0);
});

test('returning to a template reduced to one new style auto-selects its only base', async t => {
  const template = {id: 'tee', version: 1, variants: [
    {id: 'first', name: '斜肩款', image: '/first.png'},
    {id: 'second', name: '圆领款', image: '/second.png'}
  ]};
  const styles = {ready: [template], editable: [template]};
  const app = await workspace(t, result, [result('a')], styles);
  await app.chooseStyle('tee');
  styles.editable = [{...template, version: 2, variants: [{id: 'third', name: '长袖款', image: '/third.png'}]}];
  app.window.dispatchEvent(new app.window.CustomEvent('heyi:commerce-section-entered', {
    detail: {route: 'product-print-capture'}
  }));
  await flush();
  assert.equal(app.get('variants').hidden, true);
  assert.equal(app.get('canvas').dataset.preview, 'composition');
  assert.equal(app.get('produce').disabled, false);
  app.get('produce').click();
  await flush();
  assert.equal(app.drafts.length, 1);
  assert.equal(app.bulk[0].draft.printVariantCount, 1);
});

const reversibleStyle = {id: 'both-sides', name:'短袖', version:7, variants: [
  {id:'shirt', name:'T 恤', styleCode:'A01', image:'/front.png', backImage:'/back.png'}
]};
const readPngFixture = (window, file) => new Promise(resolve => {
  const reader = new window.FileReader();
  reader.onload = () => resolve(JSON.parse(reader.result));
  reader.readAsText(file);
});

test('one photo with distinct front and back prints waits for review, then extracts both with distinct keys', async t => {
  const submit = (imageId, history, sourceSide) => {
    const row = {...result(imageId), id:imageId + sourceSide, sourceSide};
    history.push(row);
    return row;
  };
  const page = await workspace(t, submit, [], undefined, undefined, undefined,
    () => [{side:'FRONT', description:'胸前字母'}, {side:'BACK', description:'背后蝴蝶'}]);
  page.sourceImages()[0].click();
  page.get('confirm-model').click();
  page.get('extract').click();
  await flush();
  assert.equal(page.submissions.length,0);
  assert.equal(page.get('analysis-choices').querySelector('select').value,'BOTH');
  assert.match(page.get('analysis-choices').textContent,/胸前字母.*背后蝴蝶/);
  assert.equal(page.get('extract').disabled,true);
  await page.extract();
  assert.deepEqual(page.submissions.map(item=>item.sourceSide),['FRONT','BACK']);
  assert.equal(new Set(page.submissions.map(item=>item.key)).size,2);
  assert.match(page.get('results').textContent,/商品图 1 · 正面.*商品图 1 · 背面/);
});

test('analysis with no print skips extraction, and the operator can correct the detected face', async t => {
  const page = await workspace(t, result, [], undefined, undefined, undefined, () => []);
  page.sourceImages()[0].click();
  await page.extract();
  const choice = page.get('analysis-choices').querySelector('select');
  assert.equal(choice.value,'NONE');
  assert.equal(page.submissions.length,0);
  assert.equal(page.get('extract').disabled, true);
  choice.value='BACK'; choice.dispatchEvent(new page.window.Event('change'));
  if (!page.get('confirm-model').checked) page.get('confirm-model').click();
  page.get('extract').click(); await flush();
  assert.deepEqual(page.submissions.map(item=>item.sourceSide), ['BACK']);
});

test('a front print can be applied to the back alone, then a different print independently added on the front', async t => {
  const rows = ['a','b'].map(id => ({...result(id),sourceSide:'FRONT'}));
  const app = await workspace(t, result, rows, {ready:[reversibleStyle],editable:[reversibleStyle]});
  const {window, get} = app;
  const frames = new WeakMap();
  window.HTMLCanvasElement.prototype.getContext = function() {
    const target = this;
    return {
      getImageData: () => ({data:new Uint8Array(16).fill(255)}),
      clearRect() { frames.delete(target); },
      drawImage(source, ...args) {
        const frame = frames.get(target) || {};
        if (source.src) frame.image = new URL(source.src).pathname;
        else { frame.print = frames.get(source)?.image || 'initial-art'; frame.x = args[4]; }
        frames.set(target,frame);
      }
    };
  };
  window.HTMLCanvasElement.prototype.toBlob = function(cb) {
    cb(new window.Blob([JSON.stringify(frames.get(this))], {type:'image/png'}));
  };
  async function change(name,value) {
    get(name).value = value;
    get(name).dispatchEvent(new window.Event('change'));
    await flush();
  }
  await app.chooseStyle('both-sides');
  await change('side-print','');
  assert.equal(get('produce').disabled,true);
  await change('edit-side','BACK');
  await change('side-print','print-a');
  get('x').value = '80'; get('x').dispatchEvent(new window.Event('input'));
  await change('edit-side','FRONT');
  assert.equal(get('side-print').value,'');
  assert.equal(get('print-box').hidden,true);
  get('produce').click(); await flush();
  const first = app.drafts[0];
  assert.deepEqual((await readPngFixture(window, first.get('settings'))).printSides,
    [{variantId:'shirt',frontResultId:null,backResultId:'print-a'}]);
  assert.deepEqual(await readPngFixture(window,first.get('image')), {image:'/front.png'});
  assert.equal((await readPngFixture(window,first.get('backImage'))).print,'/print-a.png');
  await change('side-print','print-b');
  get('x').value = '20'; get('x').dispatchEvent(new window.Event('input'));
  await change('edit-side','BACK');
  assert.equal(get('x').value,'80');
  get('produce').click(); await flush();
  const second=app.drafts[1];
  assert.deepEqual((await readPngFixture(window,second.get('settings'))).printSides,
    [{variantId:'shirt',frontResultId:'print-b',backResultId:'print-a'}]);
  const front=await readPngFixture(window,second.get('image')), back=await readPngFixture(window,second.get('backImage'));
  assert.equal(front.image,'/front.png'); assert.equal(front.print,'/print-b.png');
  assert.equal(back.image,'/back.png'); assert.equal(back.print,'/print-a.png');
  assert.ok(front.x < back.x);
});

test('a front-only variant disables the back and records an explicit front-only configuration', async t => {
  const template={...reversibleStyle,variants:[{id:'front-only', name:'单面', image:'/front.png'}]};
  const app=await workspace(t,result,[result('a')],{ready:[template],editable:[template]});
  await app.chooseStyle(template.id);
  assert.equal(app.get('edit-side').querySelector('[value=BACK]').disabled,true);
  app.get('produce').click(); await flush();
  const body=app.drafts[0];
  assert.equal(body.getAll('backImage').length,0);
  assert.deepEqual((await readPngFixture(app.window,body.get('settings'))).printSides,
    [{variantId:'front-only',frontResultId:'print-a',backResultId:null}]);
});

test('a saved legacy print can explicitly request another face without guessing or resubmitting its original extraction', async t => {
  const prior=result('a');
  const app=await workspace(t, (imageId, history, sourceSide) => {
    const next={...result(imageId),id:'new-back',sourceSide}; history.push(next); return next;
  }, [prior],undefined,undefined,undefined,()=>[{side:'FRONT',description:'胸口字母'},{side:'BACK',description:'背后花纹'}]);
  const {get,window}=app;
  get('results').querySelector('[aria-label$="识别其他面"]').click();
  get('confirm-model').click(); get('extract').click(); await flush();
  const choice=get('analysis-choices').querySelector('select');
  assert.equal(choice.value,'');
  assert.equal(get('extract').disabled,true);
  choice.value='BACK'; choice.dispatchEvent(new window.Event('change'));
  await app.extract();
  assert.deepEqual(app.submissions.map(row=>row.sourceSide),['BACK']);
  assert.deepEqual(app.resultButtons().map(button=>button.dataset.result),['print-a','new-back']);
});


test('retrying archive keeps a recovered back print on the back even with a legacy reply', async t => {
  const history = [{...result('a'), status: 'ARCHIVE_PENDING', sourceSide: 'BACK', imageUrl: null}];
  const app = await workspace(t, result, history, {ready: [reversibleStyle], editable: [reversibleStyle]},
    async () => ({id: 'print-a', status: 'READY', imageUrl: '/print-a.png', sourceSide: null}));
  const retry = [...app.get('results').querySelectorAll('button')].find(button => button.textContent === '重试归档');
  retry.click();
  await flush();
  await app.chooseStyle('both-sides');
  assert.equal(app.get('edit-side').value, 'BACK');
  assert.equal(app.get('side-print').value, 'print-a');
  app.get('produce').click();
  await flush();
  assert.deepEqual((await readPngFixture(app.window, app.drafts[0].get('settings'))).printSides,
    [{variantId: 'shirt', frontResultId: null, backResultId: 'print-a'}]);
});

test('retrying archive preserves a manually moved print and its unset original face', async t => {
  const history = [{...result('a'), status: 'ARCHIVE_PENDING', sourceSide: 'BACK'}];
  const app = await workspace(t, result, history, {ready: [reversibleStyle], editable: [reversibleStyle]},
    async () => ({id: 'print-a', status: 'READY', imageUrl: '/print-a.png', sourceSide: 'BACK'}));
  await app.chooseStyle('both-sides');
  async function change(name, value) {
    const select = app.get(name);
    select.value = value;
    select.dispatchEvent(new app.window.Event('change'));
    await flush();
  }
  await change('side-print', '');
  await change('edit-side', 'FRONT');
  await change('side-print', 'print-a');
  const retry = [...app.get('results').querySelectorAll('button')].find(button => button.textContent === '重试归档');
  retry.click();
  await flush();
  assert.equal(app.get('edit-side').value, 'FRONT');
  assert.equal(app.get('side-print').value, 'print-a');
  app.get('produce').click();
  await flush();
  assert.deepEqual((await readPngFixture(app.window, app.drafts[0].get('settings'))).printSides,
    [{variantId: 'shirt', frontResultId: 'print-a', backResultId: null}]);
});
