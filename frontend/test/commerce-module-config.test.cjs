const {test}=require('node:test');
const assert=require('node:assert/strict');
const fs=require('node:fs');
const vm=require('node:vm');

function fixture() {
  let module='CAPTURE',org='org';
  const requests=[];
  const window={};
  const context=vm.createContext({window,commerceDataModule:()=>module});
  vm.runInContext(fs.readFileSync(require.resolve('../product-listing-templates.js'),'utf8'),context);
  // init attaches DOM controls; the API context is injected before its event binding.
  const elements=new Map();
  const element=()=>({addEventListener(){},close(){},querySelectorAll:()=>[],dataset:{}});
  context.document={getElementById:id=>{if(!elements.has(id))elements.set(id,element());return elements.get(id);},querySelectorAll:()=>[]};
  window.ProductListingTemplates.init({
    getUser:()=>({organizationId:org}),canEdit:()=>true,
    api:(path,options)=>new Promise((resolve,reject)=>requests.push({path,options,resolve,reject})),
  });
  return {api:window.ProductListingTemplates,requests,module:value=>module=value,org:value=>org=value};
}
function response(name) {
  return {data:[{platform:'SHOPEE',name},{platform:'TIKTOK_SHOP',name}]};
}
test('configuration caches are independent for every module and pin request headers',async()=>{
  const f=fixture();
  for(const module of ['CAPTURE','FISSION','TEMPLATES','ADS','ASSETS']) {
    f.module(module);
    assert.equal(f.api.get('SHOPEE'),null);
    const pending=f.api.ensure();
    const request=f.requests.at(-1);
    assert.equal(request.options.headers['X-Commerce-Module'],module);
    request.resolve(response(module));
    await pending;
    assert.equal(f.api.get('SHOPEE').name,module);
    const count=f.requests.length;
    await f.api.ensure();
    assert.equal(f.requests.length,count);
  }
});
test('a late old-module response cannot overwrite a new module configuration',async()=>{
  const f=fixture();
  const capture=f.api.ensure();
  f.module('FISSION');
  const fission=f.api.ensure();
  f.requests[1].resolve(response('Fission'));
  await fission;
  f.requests[0].resolve(response('Capture'));
  await assert.rejects(capture,/已变更/);
  assert.equal(f.api.get('SHOPEE').name,'Fission');
});
test('a late old-organization response cannot populate another organization',async()=>{
  const f=fixture();
  const first=f.api.ensure();
  f.org('another');
  const second=f.api.ensure();
  f.requests[1].resolve(response('Another'));
  await second;
  f.requests[0].resolve(response('Old'));
  await assert.rejects(first,/已变更/);
  assert.equal(f.api.get('SHOPEE').name,'Another');
});

test('switching and saving a style preserves each platform’s existing chart and description', async () => {
  const {JSDOM} = require('../../scripts/ci/qa/node_modules/jsdom');
  const dom = new JSDOM(fs.readFileSync(require.resolve('../index.html'), 'utf8'), {runScripts:'outside-only'});
  const {window} = dom;
  try {
    window.eval(fs.readFileSync(require.resolve('../product-listing-templates.js'),'utf8'));
    const byId = id => window.document.getElementById(id);
    const style = {
      name:'Company template',version:5,enabled:false,
      weightGrams:250,packageLengthCm:30,packageWidthCm:25,packageHeightCm:2
    };
    const writes = [];
    const platforms = ['SHOPEE', 'TIKTOK_SHOP'];
    const stored = platforms.map(platform => ({...style,platform,description:platform+' description',
      sizeChartImageKey:platform+' chart'}));
    let load;
    const response = new Promise(resolve => { load = resolve; });
    window.ProductListingTemplates.init({
      getUser:() => ({organizationId:'org'}), canEdit:() => true, getCapture:() => null,
      api: async (url, options) => {
        if (url.includes('/shops')) return {data:[]};
        if (options.method !== 'PUT') return response;
        const body = JSON.parse(options.body);
        writes.push({url,body});
        const saved = stored.find(item => url.split('?')[0].endsWith('/'+item.platform));
        Object.assign(saved,body,{version:6});
        return {data:{...saved}};
      }
    });
    let activePlatform = 'SHOPEE';
    const scope = {id:'style-a',exists:() => true,ensureSaved:async () => {},
      getPlatform:() => activePlatform,onPlatformChange:target => { activePlatform=target; }};
    const settings = window.ProductListingTemplates;
    settings.mountInline(byId('ct-listing-host'),scope);
    activePlatform = 'TIKTOK_SHOP';
    assert.equal(settings.selectInlinePlatform(activePlatform),true);
    load({data:stored.map(item => ({...item}))});
    await new Promise(setImmediate);
    assert.equal(byId('ct-listing-host').querySelector('input[type="file"]'),null);
    assert.equal(byId('product-bulk-size-chart-file').type,'file');
    const description = byId('listing-template-description');
    assert.equal(description.value,'TIKTOK_SHOP description');
    assert.equal(byId('listing-template-enabled').closest('label').hidden,true);
    assert.equal(byId('listing-template-enabled').checked,true);
    assert.equal(byId('listing-template-description-priority').hidden,false);
    description.value='TikTok edited';
    window.document.querySelector('[data-listing-platform="SHOPEE"]').click();
    assert.equal(activePlatform,'SHOPEE');
    assert.equal(description.value,'SHOPEE description');
    description.value='Shopee draft';
    window.document.querySelector('[data-listing-platform="TIKTOK_SHOP"]').click();
    assert.equal(activePlatform,'TIKTOK_SHOP');
    assert.equal(description.value,'TikTok edited');
    byId('product-listing-template-form').dispatchEvent(new window.Event('submit',{bubbles:true,cancelable:true}));
    await new Promise(setImmediate);
    assert.equal(writes.length,1);
    assert.equal(writes[0].url,'/api/v1/product-listing-templates/TIKTOK_SHOP?captureTemplateId=style-a');
    assert.equal(writes[0].body.description,'TikTok edited');
    assert.equal(writes[0].body.enabled,true);
    settings.selectInlinePlatform('SHOPEE');
    assert.equal(description.value,'Shopee draft');
    byId('product-listing-template-form').dispatchEvent(new window.Event('submit',{bubbles:true,cancelable:true}));
    await new Promise(setImmediate);
    assert.equal(writes.length,2);
    assert.equal(writes[1].url,'/api/v1/product-listing-templates/SHOPEE?captureTemplateId=style-a');
    assert.equal(writes[1].body.description,'Shopee draft');
    assert.ok(writes.every(({body}) => !Object.hasOwn(body,'sizeChartImageKey')));
    assert.deepEqual(stored.map(item => item.sizeChartImageKey),['SHOPEE chart','TIKTOK_SHOP chart']);
  } finally {
    window.close();
  }
});
