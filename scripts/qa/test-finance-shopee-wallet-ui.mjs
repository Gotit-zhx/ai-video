import fs from 'node:fs/promises';
import assert from 'node:assert/strict';

const {JSDOM}=await import(process.env.JSDOM_MODULE||'jsdom');
const index=await fs.readFile(new URL('../../frontend/index.html',import.meta.url),'utf8');
assert.match(index,/data-finance-route="ads"[^\n]+\n\s*<a[^\n]+data-finance-route="shopee-wallet"/);
const dom=new JSDOM('<main id="finance-page"></main>',{
  url:'https://example.test/?start=2026-11-01&end=2026-11-30#finance-shopee-wallet',
  runScripts:'outside-only',pretendToBeVisual:true,
});
const {window:w}=dom,d=w.document,root=d.querySelector('#finance-page');
const selected=[];
const shop={id:'ph-shop',name:'SOFTRY MALL 菲律宾店',platform:'SHOPEE',currency:'PHP',region:'PH',timezone:'Asia/Manila',group_id:'maternal'};
const total={shop_id:shop.id,shop_name:shop.name,region:'PH',currency:'PHP',amount:180544,payments:546,date_complete:true,
  covered_days:30,requested_days:30,covered_from:'2026-11-01',covered_to:'2026-11-30',sync_status:'SUCCESS'};
w.currentUser={organizationId:'qa',userId:'reader',permissions:['finance:view']};
w.matchMedia=()=>({matches:false});
w.api=async(path)=>{
  const url=new URL(path,'https://example.test'),q=Object.fromEntries(url.searchParams);
  assert.equal(url.pathname,'/api/v1/finance/shopee-wallet');
  selected.push(q);
  const row=q.displayCurrency==='CNY'?{...total,currency:'CNY',amount:18054.4}:total;
  return {data:{shops:[shop],groups:[{id:'maternal',name:'母婴'}],currencies:['PHP'],summary:[row],
    totals:[{...row,partial:false}],coveredShops:1,selectedShops:1,pageSize:50,page:Number(q.page),firstDay:'2026-11-01',
    detailCount:q.shopId?546:0,details:q.shopId?[{shop_id:shop.id,transaction_id:'291223781234567890',status:'COMPLETED',
      transaction_type:'SPM_DEDUCT',description:'Top Up',business_date:'2026-11-30',occurred_at:'2026-11-30T01:00:00Z',
      timezone:'Asia/Manila',currency:'PHP',amount:-200,display_amount:-200}]:[]}};
};
for(const name of ['incremental-dom.js','incremental-charts.js','finance-workspace.js']){
  w.eval(await fs.readFile(new URL('../../frontend/'+name,import.meta.url),'utf8'));
}
async function ready(){
  for(let i=0;i<100;i++){
    if(root.getAttribute('aria-busy')==='false')return;
    await new Promise(resolve=>setTimeout(resolve,6));
  }
  assert.fail('钱包页面没有完成加载');
}
const control=label=>root.querySelector('[aria-label="'+label+'"]');
const currency=()=>[...root.querySelectorAll('.fi-filters label')].find(label=>label.textContent.startsWith('原币')).querySelector('select');
try{
  w.FinanceWorkspace.enter('shopee-wallet');
  await ready();
  assert.equal(root.querySelector('h1').textContent,'Shopee 广告支出');
  assert.equal(control('平台').value,'SHOPEE');
  assert.equal(control('平台').disabled,true);
  assert.equal(control('开始日期').value,'2026-11-01');
  assert.equal(control('结束日期').value,'2026-11-30');
  assert.match(root.textContent,/18,054\.40 CNY/);
  const original=[...root.querySelectorAll('.fi-pills button')].find(button=>button.textContent==='原币');
  original.click();
  await ready();
  currency().value='PHP';
  currency().dispatchEvent(new w.Event('change',{bubbles:true}));
  await ready();
  assert.match(root.textContent,/180,544\.00 PHP/);
  root.querySelector('[aria-label="SOFTRY MALL 菲律宾店的付款明细"]').click();
  await ready();
  assert.equal(selected.at(-1).shopId,'ph-shop');
  assert.equal(selected.at(-1).currency,'PHP');
  assert.match(root.textContent,/291223781234567890/);
  assert.match(root.textContent,/Top Up/);
  assert.match(root.textContent,/共 546 笔/);
}finally{
  w.FinanceWorkspace.leave();
  w.close();
}
console.log('Shopee wallet route, shared filters, original amount and payment details passed');
