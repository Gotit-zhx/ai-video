import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import vm from 'node:vm';

const worker = readFileSync(new URL('../../browser-extension/src/background/service-worker.js', import.meta.url), 'utf8')
  .replace(/^import[\s\S]*?from\s+["'][^"']+["'];\n/gm, '');
const productUrl = 'https://shopee.ph/product/105/209';
const captureId = '11111111-2222-4333-8444-555555555555';
const sender = { id: 'print-extension', frameId: 0, url: productUrl, tab: { id: 1, url: productUrl } };
const message = {
  type: 'HEYI_CAPTURE_PRINT_SOURCE',
  payload: {
    sourceUrl: 'https://shopee.ph/product/400/999',
    title: ' 花朵印花 ',
    images: ['https://cdn.example.com/first.png', 'http://cdn.example.com/invalid.png', 'https://cdn.example.com/first.png'],
    skus: [{ id: 'excluded' }],
    videos: ['excluded']
  }
};

function startWorker(shortName) {
  const requests = [];
  const tabs = [];
  let listener;
  const noop = () => {};
  const context = vm.createContext({
    URL,
    chrome: {
      runtime: {
        id: sender.id,
        getManifest: () => ({ short_name: shortName }),
        onInstalled: { addListener: noop },
        onStartup: { addListener: noop },
        onMessage: { addListener: callback => { listener = callback; } }
      },
      storage: {},
      tabs: { create: async options => tabs.push(options.url) }
    },
    MESSAGE_TYPES: { CAPTURE: 'HEYI_CAPTURE_PRODUCT' },
    ApiError: class extends Error {
      constructor(message, status, code) {
        super(message);
        this.status = status;
        this.code = code;
      }
    },
    readAuth: async () => ({ baseUrl: 'https://hoyee.org.cn' }),
    restrictStorageToExtensionPages: async () => {},
    deduplicateVideos: () => [],
    createPrintSource: async payload => {
      requests.push(JSON.parse(JSON.stringify(payload)));
      return { id: captureId };
    }
  });
  vm.runInContext(worker, context);
  return {
    requests, tabs,
    send: (request, from = sender) => new Promise(resolve => listener(request, from, resolve))
  };
}

test('v2 sends the active product identity and images, then opens the matching capture record', async () => {
  const { send, requests, tabs } = startWorker('赫逸印花采集 v2.0');
  const response = await send(message);
  assert.equal(response.ok, true);
  assert.equal(response.data.id, captureId);
  assert.deepEqual(requests, [{ sourceUrl: productUrl, title: '花朵印花', images: ['https://cdn.example.com/first.png'] }]);
  assert.deepEqual(tabs, [`https://hoyee.org.cn/#product-print-capture?capture=${captureId}`]);
});

test('v2 discards listing facts even if they appear in a capture message', async () => {
  const { send, requests } = startWorker('赫逸印花采集 v2.0');
  const product = {
    sourceUrl: 'https://shopee.ph/product/400/999', sourceProductId: '209', sourceShopId: '105',
    sourcePlatform: 'SHOPEE', title: '花朵印花', description: 'Cotton', categoryName: 'T-Shirts',
    currency: 'PHP', priceMin: 120, priceMax: 165, skus: [
      {externalSkuId: '111', price: 120, originalPrice: 150, stock: 0, attributes: {Color: 'Black', Size: 'M'}},
      {externalSkuId: '112', price: 165, originalPrice: 190, stock: 8, attributes: {Color: 'Red', Size: 'L'}}
    ],
    skuCompleteness: {complete: true, expectedCount: 2, capturedCount: 2, variantDimensionCount: 2}
  };
  assert.equal((await send({...message, payload: {...message.payload, product}})).ok, true);
  assert.deepEqual(Object.keys(requests[0]).sort(), ['images', 'sourceUrl', 'title']);
  assert.equal(requests[0].sourceUrl, productUrl);
});

test('v2 collects only variant images and excludes inherited main images', async () => {
  const source = readFileSync(new URL('../src/content/capture-print.js', import.meta.url), 'utf8')
    .replace('  sync();', '  globalThis.collectFixture = collect;');
  const extracted = {
    title: 'Original title', description: 'Original description',
    images: [
      {role:'MAIN', url:'https://cdn.example.com/main.png'},
      {role:'GALLERY', url:'https://cdn.example.com/gallery.png'},
      {role:'VARIANT', url:'https://cdn.example.com/red.png'}
    ],
    skus: [
      {imageUrl:'https://cdn.example.com/black.png', imageSource:'SKU'},
      {imageUrl:'https://cdn.example.com/main.png', imageSource:'PRODUCT_MAIN', imageInherited:true}
    ]
  };
  const context = vm.createContext({
    HeyiCollector: {
      adapters: [{matchesPage: () => true, blockedReason: () => '', extract: async () => extracted}],
      planListingImages: images => ({images})
    },
    document: {querySelector: () => ({})}, location: {href:productUrl}, window: {setInterval() {}}
  });
  vm.runInContext(source, context);
  assert.deepEqual(JSON.parse(JSON.stringify(await context.collectFixture(productUrl))), {
    images:['https://cdn.example.com/red.png', 'https://cdn.example.com/black.png']
  });
  extracted.images = extracted.images.slice(0, 2);
  extracted.skus = extracted.skus.slice(1);
  await assert.rejects(context.collectFixture(productUrl), /未读取到 SKU 图片/);
});

test('the two editions only handle their own capture messages and require the active top frame', async () => {
  const legacy = startWorker('赫逸商品一键采集');
  assert.equal((await legacy.send(message)).error.code, 'WRONG_EDITION');
  const v2 = startWorker('赫逸印花采集 v2.0');
  assert.equal((await v2.send({ type: 'HEYI_CAPTURE_PRODUCT' })).error.code, 'WRONG_EDITION');
  assert.equal((await v2.send(message, { ...sender, frameId: 1 })).error.code, 'CONTENT_SCRIPT_REQUIRED');
  assert.equal((await v2.send(message, { ...sender, id: 'unknown' })).error.code, 'UNTRUSTED_SENDER');
  assert.equal(v2.requests.length, 0);
  assert.equal(legacy.requests.length, 0);
});
