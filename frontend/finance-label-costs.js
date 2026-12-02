/* Shared monthly invoice workspace. Uploads stream to a bounded server queue. */
(() => {
  'use strict';
  const disposers=new Set();
  const el=(tag,text,parent,cls)=>{const n=document.createElement(tag);if(text!=null)n.textContent=text;if(cls)n.className=cls;parent?.append(n);return n;};
  const count=v=>Number(v||0).toLocaleString('zh-CN');
  const day=v=>String(v||'').slice(0,10)||'—';
  const clock=v=>{
    if(!v)return '—';
    const iso=String(v).replace(' ','T');
    const time=new Date(typeof v==='number'?v:/(?:Z|[+-]\d{2}:\d{2})$/i.test(iso)?iso:iso+'Z');
    return Number.isNaN(time.getTime())?'—':time.toLocaleString('zh-CN',{timeZone:'Asia/Shanghai',hour12:false});
  };
  const working=f=>['QUEUED','PARSING','PREPARED','REMOVE_QUEUED'].includes(f.status);
  const platformName=value=>({SHOPEE:'Shopee',TIKTOK_SHOP:'TikTok Shop'})[value]||value;
  const money=v=>v==null?'—':Number(v).toLocaleString('zh-CN',{minimumFractionDigits:2,maximumFractionDigits:2});
  const status={QUEUED:'排队中',PARSING:'校验中',PREPARED:'自动匹配中',READY:'已完成',FAILED:'处理失败',EXPIRED:'请重新上传',REMOVE_QUEUED:'移除中'};
  const initialScope=options=>({start:options.filters?.start||options.dates?.start||'',end:options.filters?.end||options.dates?.end||'',
    groupId:options.filters?.groupId||'',shopId:options.filters?.shopId||'',platform:options.filters?.platform||'',
    fileId:'',matchStatus:'',numbers:'',page:1});
  const requestSpec=(scope,detailsOnly=false)=>{
    const q=Object.fromEntries(Object.entries(scope).filter(([,value])=>value!==''));if(detailsOnly)q.detailsOnly='true';else q.activity='true';
    const params=new URLSearchParams(q);return {key:params.toString(),path:'/label-costs?'+params};
  };
  function prefetchInitial({request,filters,dates,signal}={}){
    const scope=initialScope({filters,dates});if(scope.groupId||scope.shopId||scope.platform)return null;
    const spec=requestSpec(scope),controller=new AbortController();let state='open',outcome=null;
    const cleanupRoot=()=>signal?.removeEventListener('abort',rootAbort);
    const cancel=reason=>{if(['cancelled','done'].includes(state))return;state='cancelled';outcome=null;controller.abort(reason||new Error('贴单账单预取已取消'));cleanupRoot();};
    const rootAbort=()=>cancel(signal.reason);if(signal){if(signal.aborted)cancel(signal.reason);else signal.addEventListener('abort',rootAbort,{once:true});}
    const ready=Promise.resolve().then(()=>request(spec.path,{signal:controller.signal})).then(
      data=>{if(state!=='cancelled')outcome={data};},error=>{if(state!=='cancelled')outcome={error};});
    return {key:spec.key,cancel,take(key,childSignal){
      if(state!=='open'||key!==spec.key){if(state==='open')cancel();return null;}state='taken';
      const childAbort=()=>cancel(childSignal.reason);if(childSignal){if(childSignal.aborted)cancel(childSignal.reason);else childSignal.addEventListener('abort',childAbort,{once:true});}
      return ready.then(()=>{const result=outcome;outcome=null;if(state!=='cancelled')state='done';cleanupRoot();childSignal?.removeEventListener('abort',childAbort);
        if(!result)throw controller.signal.reason||new Error('贴单账单预取已取消');if(result.error)throw result.error;return result.data;});
    }};
  }
  function mount(root,options){
    const {request,groups=[],shops=[],canManage=false}=options;
    let disposed=false,timer=null,sequence=0,data=null,controller=null,periodKey='';
    let statusTimer=null,statusRead=null,detailRead=null,gaps=null,detail=null,periodRevision='0';
    const active=()=>options.isActive?.()!==false;
    const scope=initialScope(options);
    const dispose=()=>{
      disposed=true;sequence++;clearTimeout(timer);clearTimeout(statusTimer);
      controller?.abort();statusRead?.abort();detailRead?.abort();options.initialLabelPrefetch?.cancel();disposers.delete(dispose);
    };disposers.add(dispose);
    root.replaceChildren();
    const toolbar=el('div',null,root,'fq-toolbar'),heading=el('div',null,toolbar);
    el('h3','月度贴单账单',heading);el('p','上传仓库账单，按平台订单号自动绑定。金额固定为人民币，原表 0 元按实际 0 元统计。',heading,'fi-muted');
    const controls=el('div',null,toolbar,'fi-actions'),feedback=el('p','',root,'fc-feedback');feedback.setAttribute('role','status');
    function button(parent,text,fn,cls=''){
      const n=el('button',text,parent,cls);n.type='button';
      n.onclick=async event=>{const active=event.currentTarget||n;if(active.disabled)return;active.disabled=true;try{await fn();}catch(e){(active.closest('dialog')?.querySelector('[role=alert]')||feedback).textContent=e.message||'操作失败，请重试';}finally{if(active.isConnected)active.disabled=false;}};return n;
    }
    function select(parent,name,items,value,change){
      const l=el('label',null,parent);el('span',name,l);const n=el('select',null,l);n.setAttribute('aria-label',name);
      items.forEach(([v,t])=>{el('option',t,n).value=v;});n.value=value;n.onchange=()=>change(n.value);return n;
    }
    function table(parent,headers,rows){
      const wrap=el('div',null,parent,'fi-table-wrap'),t=el('table',null,wrap,'fi-table'),h=el('tr',null,el('thead',null,t));
      headers.forEach(s=>el('th',s,h));const body=el('tbody',null,t);
      rows.forEach(({key,cells})=>{const tr=el('tr',null,body);tr.dataset.updateKey=key;cells.forEach(v=>{const td=el('td',null,tr);v instanceof Node?td.append(v):td.textContent=v??'—';});});
      if(!rows.length)el('p','暂无记录',parent,'fi-empty');return t;
    }
    function dialog(title){
      const n=el('dialog',null,document.body,'fi-dialog fc-dialog fl-dialog'),head=el('div',null,n,'fi-dialog-head');el('h3',title,head);
      button(head,'关闭',()=>n.close());const body=el('div',null,n,'fi-dialog-body'),alert=el('p','',body,'fc-alert');alert.setAttribute('role','alert');
      const foot=el('div',null,n,'fi-dialog-foot');button(foot,'取消',()=>n.close());n.onclose=()=>n.remove();n.showModal();return {n,body,foot,alert};
    }
    function upload(){
      const d=dialog('导入月度贴单账单'),label=el('label',null,d.body);el('span','选择 XLSX（可多选）',label);
      const file=el('input',null,label);file.type='file';file.multiple=true;file.accept='.xlsx';file.setAttribute('aria-label','月度贴单账单文件');
      el('p','支持订单费用明细和仓库月度账单。参考号作为平台订单号，读取金额或操作费，全部为人民币。每份最多 96 MB、50 万条记录。',d.body,'fi-muted');
      el('p','文件逐份上传，后台分批校验和匹配。重复来源自动去重，未匹配订单长期保留；后续加入店铺并同步订单后自动补绑定。完成结果及异常见文件列表。',d.body,'fi-muted');
      button(d.foot,'上传并自动匹配',async()=>{
        const chosen=[...file.files];if(!chosen.length)throw Error('请先选择账单文件');
        for(const f of chosen)if(f.size>96*1024*1024)throw Error(f.name+' 超过 96 MB，请拆分');
        let accepted=0,duplicate=0;file.disabled=true;
        try{
          for(let index=0;index<chosen.length;index++){
            d.alert.textContent=`正在上传 ${index+1} / ${chosen.length}：${chosen[index].name}`;
            const body=new FormData();body.append('file',chosen[index]);
            const result=await request('/label-costs/import',{method:'POST',body});
            result.duplicate?duplicate++:accepted++;
          }
          d.n.close();await refresh();feedback.textContent=`已加入后台队列 ${accepted} 份，跳过重复文件 ${duplicate} 份。处理进度见下方文件列表。`;
        }catch(e){await refresh();throw Error(`已接收 ${accepted} 份、重复 ${duplicate} 份。${e.message}；重传会自动去重。`);}
        finally{file.disabled=false;}
      },'fi-primary');
    }
    if(canManage){button(controls,'导入月度账单',upload,'fi-primary');button(controls,'重新匹配',async()=>{await request('/label-costs/rematch',{method:'POST'});await refresh();});}
    button(controls,'刷新',()=>refresh());
    const filters=el('div',null,root,'fi-filters');
    const activity=()=>options.onActivityScope?.('LABELS',{...scope});
    const change=(detailsOnly=false)=>{scope.page=1;options.onFiltersChange?.({...scope});activity();syncStatusFilters();refresh({detailsOnly}).catch(e=>{feedback.textContent=e.message;});};
    select(filters,'账单所属分组',[['','全部分组'],['UNGROUPED','未分组'],...groups.map(g=>[g.id,g.name])],scope.groupId,v=>{scope.groupId=v;scope.shopId='';shopOptions();change();});
    const shopSelection=select(filters,'账单匹配店铺',[],'',v=>{scope.shopId=v;change();});
    function shopOptions(){
      const available=shops.filter(s=>(!scope.groupId||(scope.groupId==='UNGROUPED'?!s.group_id:s.group_id===scope.groupId))&&(!scope.platform||s.platform===scope.platform));
      if(!available.some(s=>s.id===scope.shopId))scope.shopId='';
      shopSelection.replaceChildren();el('option','全部店铺',shopSelection).value='';
      for(const s of available)el('option',s.display_name||s.name,shopSelection).value=s.id;
      shopSelection.value=scope.shopId;
    }
    shopOptions();activity();
    for(const [key,name]of [['start','结算开始日期'],['end','结算结束日期']]){
      const label=el('label',null,filters);el('span',name,label);const n=el('input',null,label);n.type='date';n.value=scope[key];n.setAttribute('aria-label',name);
      n.onchange=()=>{
        const next={...scope,[key]:n.value};
        if(!n.value||next.start>next.end){
          feedback.textContent=n.value?'开始日期不能晚于结束日期':'请选择完整的结算日期';
          n.value=scope[key];return;
        }
        scope[key]=n.value;change();
      };
    }
    const selection=el('div',null,root,'fi-filters');
    const statusSelect=select(selection,'匹配状态',[['','全部状态'],['UNMATCHED','待匹配'],['REVIEW','绑定待核对'],['CONFLICT','费用待核对'],['MATCHED','已匹配']],scope.matchStatus,v=>{scope.matchStatus=v;change(true);});
    const search=el('input',null,selection);search.type='search';search.placeholder='按订单编号查询';search.setAttribute('aria-label','贴单订单编号');
    search.onchange=()=>{scope.numbers=search.value.trim();change(true);};
    const quickFilters=el('div',null,root,'fi-tabs fl-status-filters');quickFilters.setAttribute('role','group');quickFilters.setAttribute('aria-label','订单明细筛选');
    for(const [key,title]of [['','全部记录'],['UNMATCHED','待匹配'],['MATCHED','已匹配']]){
      const n=button(quickFilters,title,()=>{scope.matchStatus=key;change(true);});n.dataset.matchStatus=key;
    }
    function syncStatusFilters(){
      statusSelect.value=scope.matchStatus;
      for(const n of quickFilters.children)n.setAttribute('aria-pressed',String(n.dataset.matchStatus===scope.matchStatus));
    }
    syncStatusFilters();
    const loading=el('div',null,root,'fl-processing fl-read-progress');loading.hidden=true;loading.setAttribute('role','status');loading.setAttribute('aria-live','polite');
    el('progress',null,loading).setAttribute('aria-label','明细读取进度');el('span','正在读取所选明细…',loading);
    let content=el('div',null,root,'fl-content');
    const period=()=>[scope.start,scope.end,scope.groupId,scope.shopId,scope.platform];
    function endpoint(name,values={}){
      const [start,end,groupId,shopId,platform]=period();
      const args={start,end,groupId,shopId,platform,...values};
      return '/label-costs/'+name+'?'+new URLSearchParams(Object.entries(args).filter(([,value])=>value!==''));
    }
    function taskRows(){
      const work=data.activity||{};
      return data.files.filter(f=>working(f)||f.status==='FAILED'||work.fileId===f.id);
    }
    function taskStage(file){
      const work=data.activity||{};
      if(work.stage==='READING'&&work.fileId===file.id)return '正在读取 Excel';
      if(work.stage==='MATCHING'&&work.fileId===file.id)return '正在检查订单';
      if(file.status==='PREPARED'&&work.stage==='PUBLISHING')return '正在更新汇总';
      if(file.status==='PREPARED')return '等待匹配或发布';
      if(file.status==='PARSING')return '等待继续读取';
      return status[file.status]||file.status;
    }
    function stopDetail(){
      detailRead?.abort();detail=null;draw();
    }
    function openDetail(kind,file=''){
      detailRead?.abort();
      detail={kind,file,page:1,numbers:'',draft:'',result:null,error:'',loading:false};
      if(kind==='tasks'){draw();return;}
      return loadDetail(1);
    }
    async function loadDetail(page){
      if(!detail||detail.kind==='tasks')return;
      const selection=detail;
      detailRead?.abort();
      const current=new AbortController();detailRead=current;
      selection.loading=true;selection.error='';draw();
      try{
        const response=await request(endpoint('reconciliation',{kind:selection.kind,fileId:selection.file,page,numbers:selection.numbers}),{signal:current.signal});
        if(detail!==selection||current.signal.aborted||disposed||!root.isConnected||!active())return;
        selection.result=response;selection.page=page;
      }catch(error){
        if(detail===selection&&!current.signal.aborted)selection.error=error.message||'明细读取失败';
      }finally{
        if(detail===selection&&detailRead===current&&!disposed){selection.loading=false;draw();}
      }
    }
    function showTasks(panel){
      const files=taskRows(),stage=data.activity?.stage;
      if(data.state?.error_message)el('p',data.state.error_message,panel,'fc-alert');
      if(!files.length&&!stage&&!data.processing){el('p','当前没有贴单任务在处理',panel,'fi-muted');return;}
      if(stage==='PUBLISHING')el('p','订单检查已完成，正在更新汇总',panel,'fi-muted');
      else if(stage==='MATCHING'&&!data.activity?.fileId)el('p','正在准备本次订单检查',panel,'fi-muted');
      else if(data.processing&&!stage)el('p',data.state?.error_message?'等待后台重试':'等待后台更新贴单结果',panel,'fi-muted');
      if(!files.length)return;
      table(panel,['文件 / 账单周期','当前步骤','行数与进度','更新时间','操作'],files.map(f=>{
        const file=el('span',f.source_name);
        if(f.period_start&&f.period_end)el('small',day(f.period_start)+' 至 '+day(f.period_end),file,'fi-muted');
        const step=el('span',taskStage(f));if(f.error_message)el('small',f.error_message,step,'fc-alert');
        const lines=el('div'),total=Number(f.row_count||0);
        const checked=Number(f.matched_count||0)+Number(f.unmatched_count||0)+Number(f.review_count||0);
        if(f.status==='PARSING'||(stage==='READING'&&data.activity.fileId===f.id))el('span','已读取 '+count(total)+' 行',lines);
        else if(f.status==='PREPARED'&&total>0){
          el('span','已检查 '+count(checked)+' / '+count(total)+' 行',lines);
          const bar=el('progress',null,lines);bar.max=total;bar.value=checked;bar.setAttribute('aria-label',f.source_name+' 已检查行数');
          el('small','已匹配 '+count(f.matched_count)+' 行',lines,'fi-muted');
        }else if(checked>0)el('span','文件已检查 '+count(checked)+' 行',lines);
        else el('span','—',lines);
        const actions=el('div',null,null,'fi-actions');
        if(checked>0&&f.status!=='PARSING'&&f.status!=='QUEUED')
          button(actions,'查看已检查记录',()=>openDetail('task',f.id));
        return {key:f.id,cells:[file,step,lines,clock(f.updated_at),actions]};
      }));
    }
    function showDetails(panel){
      const view=detail;
      const titles={invoices:'贴单记录没匹配到订单',orders:'已结算订单缺贴单记录',task:'已检查的贴单记录',tasks:'贴单处理任务'};
      const top=el('div',null,panel,'fl-task-heading');el('h4',titles[view.kind],top);
      const actions=el('div',null,top,'fi-actions');
      if(view.kind==='task')button(actions,'返回任务',()=>openDetail('tasks'));
      button(actions,'关闭核对明细',stopDetail);
      if(view.kind==='tasks'){showTasks(panel);return;}
      if(view.kind==='invoices'){
        el('p','按账单交易日期查询全部店铺。',panel,'fi-muted');
        if(gaps?.emptyReferences!=null)
          el('p','找不到对应订单 '+count(gaps.invoiceRows-gaps.emptyReferences)+' 行 · 参考号为空 '+count(gaps.emptyReferences)+' 行',panel,'fi-muted');
      }
      if(view.kind==='orders'){
        el('p','按首次结算日期，核对所有已导入贴单表。',panel,'fi-muted');
        const platforms=Object.entries(gaps?.orderPlatforms||{});
        if(platforms.length)el('p',platforms.map(([platform,orders])=>platformName(platform)+' '+count(orders)+' 笔').join(' · '),panel,'fi-muted');
      }
      if(view.kind==='task'){
        const file=data.files.find(f=>f.id===view.file);
        if(file)el('p',file.source_name,panel,'fi-muted');
      }
      const search=el('form',null,panel,'fi-actions fl-gap-search');
      const input=el('input',null,search);input.type='search';input.name='orderNumbers';input.placeholder='输入完整订单号';input.defaultValue=view.draft;
      input.setAttribute('aria-label','贴单核对订单号');
      input.oninput=event=>{if(detail)detail.draft=event.currentTarget.value;};
      const submit=el('button','查询核对明细',search);submit.type='submit';
      search.onsubmit=event=>{
        event.preventDefault();
        if(detail){detail.numbers=event.currentTarget.elements.orderNumbers.value.trim();void loadDetail(1);}
      };
      if(view.loading)el('p','正在读取明细…',panel,'fi-muted').setAttribute('role','status');
      if(view.error){el('p',view.error,panel,'fc-alert');button(panel,'重试读取明细',()=>loadDetail(view.page));}
      const result=view.result;
      if(!result)return;
      if(view.kind==='orders'){
        table(panel,['平台','店铺','订单号','首次结算日期'],result.rows.map(r=>({key:r.id,
          cells:[platformName(r.platform),r.shop_name,r.order_id,day(r.first_settlement_date)]})));
      }else{
        table(panel,['文件 / 来源位置','订单参考号','仓库','账单日期','金额（¥）','核对结果'],result.rows.map(r=>({
          key:r.import_id+':'+r.source_row,cells:[
            [r.source_name,r.source_sheet,r.source_type==='ORDER_FEES'?'导入序号 '+r.source_row:'第 '+r.source_row+' 行'].filter(Boolean).join(' · '),
            r.order_id||'参考号为空',
            r.warehouse,day(r.transaction_date),money(r.amount_cny),r.match_note||({MATCHED:'已匹配',REVIEW:'待核对',UNMATCHED:'找不到对应订单'}[r.match_status])]
        })));
      }
      const pages=el('div',null,panel,'fi-actions fq-pagination');
      button(pages,'核对明细上一页',()=>loadDetail(view.page-1)).disabled=view.page<=1||view.loading;
      el('span','第 '+view.page+' 页'+(result.total!=null?' · 共 '+count(result.total)+' 行':''),pages);
      button(pages,'核对明细下一页',()=>loadDetail(view.page+1)).disabled=(result.hasMore==null?view.page*result.pageSize>=result.total:!result.hasMore)||view.loading;
    }
    function drawReconciliation(parent){
      const area=el('section',null,parent,'fl-reconciliation');area.dataset.updateKey='label-reconciliation';
      const cards=el('div',null,area,'fl-gap-cards');
      for(const [kind,title,value,unit,basis,action]of [
        ['invoices','贴单记录没匹配到订单',gaps?.invoiceRows,'行','账单交易日期 · 全部店铺','查看贴单明细'],
        ['orders','已结算订单缺贴单记录',gaps?.orderRows,'笔','首次结算日期 · 查全部账单','查看订单明细']
      ]){
        const card=el('div',null,cards,'fc-metric fl-gap-card');card.dataset.updateKey=kind;
        el('h4',title,card);el('strong',value==null?'—':count(value)+' '+unit,card);
        el('small',basis,card,'fi-muted');
        button(card,action,()=>openDetail(kind)).setAttribute('aria-pressed',String(detail?.kind===kind));
      }
      const summary=el('p',null,area,'fi-muted fl-gap-status');summary.setAttribute('role','status');
      const stamp=gaps?.confirmedAt?'上次核对 '+clock(gaps.confirmedAt)+'（北京时间）':'';
      summary.textContent=gaps?.status==='RETRYING'?['缺口核对暂忙，后台会重试',stamp].filter(Boolean).join(' · '):
        gaps?.status==='READY'?stamp:[gaps?.status==='WAITING'?'缺口核对等待开始':'正在核对缺口',stamp].filter(Boolean).join(' · ');
      const activity=el('div',null,area,'fl-processing fl-task-heading');
      const stage=data.activity?.stage,files=taskRows();
      const activeText={READING:'正在读取 Excel',MATCHING:'正在检查订单',PUBLISHING:'正在更新贴单汇总'}[stage];
      const pending=files.filter(working).length;
      const failed=files.filter(f=>f.status==='FAILED').length;
      const currentFile=files.find(f=>f.id===data.activity?.fileId);
      const activityText=activeText?(currentFile?currentFile.source_name+' · ':'')+activeText:
        pending||data.processing?'有贴单任务等待处理':failed?'有贴单任务处理失败':'当前没有贴单任务在处理';
      el('span',activityText,activity).setAttribute('role','status');
      button(activity,'查看任务',()=>openDetail('tasks')).setAttribute('aria-pressed',String(['tasks','task'].includes(detail?.kind)));
      if(detail){const panel=el('section',null,area,'fl-gap-detail');panel.dataset.updateKey='label-gap-'+detail.kind;showDetails(panel);}
    }
    function scheduleStatus(ms){
      clearTimeout(statusTimer);
      statusTimer=setTimeout(()=>{if(root.isConnected&&!disposed&&active())void readStatus();else if(!root.isConnected)dispose();},ms);
    }
    async function readStatus(){
      if(disposed||!active()||data?.activity==null)return;
      clearTimeout(statusTimer);
      statusRead?.abort();
      const current=new AbortController(),key=JSON.stringify(period());
      statusRead=current;
      const timeout=setTimeout(()=>current.abort(),10000);
      try{
        const incoming=await request(endpoint('status'),{signal:current.signal});
        if(disposed||!root.isConnected||!active()||statusRead!==current||key!==JSON.stringify(period()))return;
        const published=String(incoming.state?.applied_revision??'0')!==periodRevision;
        gaps=incoming.reconciliation;
        data={...data,...incoming};draw();
        if(published&&content.getAttribute('aria-busy')!=='true')await refresh({quiet:true,statusRefresh:true});
        if(statusRead===current)scheduleStatus(incoming.processing||incoming.files.some(working)||gaps?.status!=='READY'?3000:30000);
      }catch(error){
        if(!disposed&&statusRead===current&&key===JSON.stringify(period()))scheduleStatus(10000);
      }finally{clearTimeout(timeout);}
    }
    function draw(){
      const next=content.cloneNode(false);
      if(!data){el('p','正在读取账单…',next,'fi-loading');content.replaceChildren(...next.childNodes);return;}
      const metrics=el('div',null,next,'fc-metrics');
      for(const [title,value]of [['结算期贴单金额（人民币）','¥ '+money(data.period.amount_cny)],['期间已匹配结算订单',data.period.orders],['期间计费记录',data.period.shipments],['计费待核对记录',data.period.conflicts]]){
        const item=el('div',null,metrics,'fc-metric');el('span',title,item);el('strong',String(value),item);
      }
      el('p',data.basis,next,'fq-description');
      el('p','上方按订单结算日期统计：例如 9 月贴单、10 月结算，费用计入 10 月。下方保留账单原始交易日期及全部来源记录。',next,'fi-muted');
      if(data.activity!=null)drawReconciliation(next);
      else if(data.processing||data.files.some(working)){
        const busy=el('div',null,next,'fl-processing');busy.setAttribute('role','status');
        const progress=el('progress',null,busy);progress.setAttribute('aria-label','贴单账单处理进度');
        el('span','正在校验和匹配，完成后统一更新金额…',busy);
      }
      if(data.state?.error_message)el('p',data.state.error_message,next,'fc-alert');
      const files=el('section',null,next,'fq-section');el('h4','导入文件',files);
      table(files,['文件 / 账单周期','处理状态','来源行数','绑定结果','文件金额合计（¥）','操作'],data.files.map(f=>{
        const title=el('span',f.source_name);if(f.period_start)el('small',`${String(f.period_start).slice(0,10)} 至 ${String(f.period_end).slice(0,10)}`,title,'fi-muted');
        const problems=Number(f.unmatched_count||0)+Number(f.review_count||0)+Number(f.conflict_count||0);
        const completed=f.status==='READY'&&problems;
        const doneText=data.activity!=null&&Number(f.unmatched_count)>0?'已完成 · '+count(f.unmatched_count)+' 行未匹配':'已完成 · 有待处理项';
        const progress=el('span',completed?doneText:status[f.status]||f.status,null,'fc-tag '+(f.status==='READY'&&!problems?'good':'warn'));
        if(f.status==='PARSING')el('small',` 已读取 ${f.row_count} 行`,progress);
        if(f.error_message)el('small',f.error_message,progress,'fc-alert');
        const result=el('span',`已匹配 ${f.matched_count}`);
        for(const [key,label]of [['unmatched_count','待同步匹配'],['review_count','绑定待核对'],['conflict_count','计费待核对']])
          if(Number(f[key])>0)el('small',`${label} ${f[key]}`,result,'fc-alert');
        const actions=el('span',null,null,'fi-actions');
        button(actions,scope.fileId===f.id?'查看全部':'查看明细',()=>{scope.fileId=scope.fileId===f.id?'':f.id;scope.page=1;return refresh({detailsOnly:true});});
        if(canManage){
          if(f.status==='FAILED')button(actions,'重试',async()=>{await request('/label-costs/imports/'+encodeURIComponent(f.id)+'/retry',{method:'POST'});await refresh();});
          if(!['PARSING','PREPARED','REMOVE_QUEUED'].includes(f.status))button(actions,'移除',()=>{
            const d=dialog('移除账单');el('p',`移除 ${f.source_name} 的费用来源。其他账单、商品成本和手动成本保留；金额在后台核对完成后统一更新。`,d.body);
            button(d.foot,'确认移除',async()=>{await request('/label-costs/imports/'+encodeURIComponent(f.id),{method:'DELETE'});d.n.close();if(scope.fileId===f.id)scope.fileId='';await refresh();},'fi-primary');
          });
        }
        return {key:f.id,cells:[title,progress,f.row_count,result,['QUEUED','PARSING'].includes(f.status)?'待校验':'¥ '+money(f.amount_cny),actions]};
      }));
      const records=el('section',null,next,'fq-section');el('h4',scope.fileId?'所选账单明细':'订单绑定明细',records);
      table(records,['平台订单号 / 参考号','匹配店铺 / 客户','仓库 / 出库单号','账单交易日期','贴单金额（¥）','状态'],data.rows.map(r=>{
        const shop=el('span',r.shop_name||'待匹配');el('small',r.customer||r.shop_hint||'来源未填店铺',shop,'fi-muted');
        const warehouse=el('span',r.warehouse);if(r.document_no)el('small',r.document_no,warehouse,'fi-muted');
        const conflict=Number(r.conflict_count)>0;
        const flag=el('span',conflict?'费用待核对':r.match_status==='MATCHED'?'已匹配':r.match_status==='REVIEW'?'待核对':'待同步匹配',null,'fc-tag '+(r.match_status==='MATCHED'&&!conflict?'good':'warn'));
        flag.title=conflict?'该订单存在费用来源或订单归属冲突，未确认部分暂不计入':r.match_note;
        if(r.import_status!=='READY')el('small',' · '+(status[r.import_status]||r.import_status),flag);
        return {key:r.import_id+':'+r.source_row,cells:[r.order_id||'参考号为空',shop,warehouse,String(r.transaction_date).slice(0,10),'¥ '+money(r.amount_cny),flag]};
      }));
      const pages=el('div',null,records,'fi-actions fq-pagination');
      button(pages,'上一页',()=>{scope.page--;return refresh({detailsOnly:true});}).disabled=scope.page<=1;
      el('span',`第 ${scope.page} 页 · 共 ${data.total} 条来源`,pages);
      button(pages,'下一页',()=>{scope.page++;return refresh({detailsOnly:true});}).disabled=scope.page*50>=Number(data.total);
      if(globalThis.IncrementalDOM)IncrementalDOM.patch(content,next);else content.replaceChildren(...next.childNodes);
    }
    async function refresh({detailsOnly=false,quiet=false,statusRefresh=false}={}){
      if(disposed||!active())return;
      clearTimeout(timer);controller?.abort();const current=new AbortController();controller=current;
      const run=++sequence,key=JSON.stringify(period());
      const partial=Boolean(detailsOnly&&data&&periodKey===key);
      if(data&&periodKey!==key){
        clearTimeout(statusTimer);statusRead?.abort();statusRead=null;
        detailRead?.abort();detail=null;gaps=null;content.hidden=true;
      }
      content.setAttribute('aria-busy','true');loading.hidden=quiet;
      const timeout=setTimeout(()=>current.abort(new Error('明细读取超时，请点击刷新重试')),30000);
      try{
        const spec=requestSpec(scope,partial),leased=run===1&&!detailsOnly?options.initialLabelPrefetch?.take(spec.key,current.signal):null;
        const incoming=await (leased||request(spec.path,{signal:current.signal}));
        if(disposed||run!==sequence||!root.isConnected||!active())return;
        data=partial?{...data,...incoming}:incoming;
        if(!partial){periodKey=key;periodRevision=String(incoming.state?.applied_revision??'0');}
        feedback.textContent='';draw();content.hidden=false;
        if(data.activity!=null){
          if(!partial&&!statusRefresh)void readStatus();
        }else if(data.processing||data.files.some(working))
          timer=setTimeout(()=>{if(root.isConnected&&!disposed&&active())refresh({quiet:true}).catch(e=>{feedback.textContent=e.message;});else if(!root.isConnected)dispose();},3000);
      }catch(error){
        if(disposed||run!==sequence||!active())return;
        if(root.isConnected)
          timer=setTimeout(()=>{if(root.isConnected&&!disposed&&active())refresh({quiet:true}).catch(e=>{feedback.textContent=e.message;});else if(!root.isConnected)dispose();},10000);
        throw current.signal.aborted?current.signal.reason:error;
      }finally{clearTimeout(timeout);if(run===sequence){content.setAttribute('aria-busy','false');loading.hidden=true;}}
    }
    draw();refresh().catch(e=>{feedback.textContent=e.message;});
    return {dispose,upload};
  }
  globalThis.FinanceLabelCosts={mount,prefetchInitial,initialRequest:options=>requestSpec(initialScope(options)),reset(){[...disposers].forEach(fn=>fn());document.querySelectorAll('.fl-dialog').forEach(n=>n.remove());}};
})();
