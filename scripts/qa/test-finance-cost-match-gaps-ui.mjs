import fs from 'node:fs/promises';
import assert from 'node:assert/strict';
const {JSDOM}=await import(process.env.JSDOM_MODULE||'jsdom');
const dom=new JSDOM('<main></main>',{url:'https://example.test/',runScripts:'outside-only'});
const w=dom.window,d=w.document;
const source=process.env.FINANCE_COSTS_SCRIPT||new URL('../../frontend/finance-costs.js',import.meta.url);
w.eval(await fs.readFile(source,'utf8'));
const gapReads=[],orderReads=[];
let counts=['MATCHED_NO_PRICE','NO_MATCH','MIXED','MISSING_WAREHOUSE','UNRECORDED_REASON',
  'OTHER','NO_RESULT','MISSING_ORDER','QUEUED'].map(gap=>({gap,orders:1}));
const scope={kind:'REFUND_SETTLED',recordId:'selected-record',shopId:'shop',groupId:'group',start:'2026-11-01',end:'2026-11-30'};
const preview={live:true,shopId:'shop',groupId:'group',costs:[],products:[],settings:{},mappings:{}};
const context={preview,shops:[{id:'shop',name:'店铺',group_id:'group'}],groups:[{id:'group',name:'分组'}],request:async path=>{
  const url=new URL(path,'https://example.test'),query=Object.fromEntries(url.searchParams);
  if(url.pathname==='/costs/orders'){
    orderReads.push(query);
    return {items:[],total:3,page:1,pageSize:50,costAmountSummary:{pending_count:3},productCosts:{total:{pending_count:3}}};
  }
  if(url.pathname==='/costs/orders/match-gaps'){
    gapReads.push(query);
    return {counts};
  }
  return preview;
}};
const settle=()=>new Promise(resolve=>setTimeout(resolve,15));
w.FinanceCosts.openOrders(scope);
w.FinanceCosts.mount(d.querySelector('main'),context);
await settle();
assert.equal(gapReads.length,0);
d.querySelector('[data-cost-status=PENDING]').click();
await settle();
const button=[...d.querySelectorAll('button')].find(node=>node.textContent==='查看待补齐原因');
assert(button);
button.click();
await settle();
assert.deepEqual(gapReads.at(-1),Object.fromEntries(Object.entries(orderReads.at(-1)).filter(([key])=>key!=='page')));
const shownReasons=()=>d.querySelector('.fc-order-match-gaps [role="status"]').textContent.split(' · ');
assert.deepEqual(shownReasons(),[
  '共 9 单','原始订单待同步 1 单','尚无计算结果 1 单','排队或重算中 1 单','其他资料待补 1 单',
  '待确认成本仓 1 单','没有匹配到型号 1 单','已匹配型号，缺可用单价 1 单',
  '同单既缺单价也有未匹配商品 1 单','记录未注明原因 1 单'
]);
assert.equal(button.textContent,'刷新待补齐原因');
counts=[{gap:'MISSING_WAREHOUSE',orders:2},{gap:'NO_RESULT',orders:1}];
button.click();
await settle();
assert.deepEqual(shownReasons(),[
  '共 3 单','尚无计算结果 1 单','待确认成本仓 2 单','没有匹配到型号 0 单','已匹配型号，缺可用单价 0 单'
]);
dom.window.close();
console.log('Cost match gaps: lazy request, selected record and full result scope, and reason display order passed.');
