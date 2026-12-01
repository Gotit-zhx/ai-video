(function (root) {
  'use strict';
  let context, templates = [], organization = '', pending = null, platform = 'SHOPEE', busy = false;
  let shipping = null, shippingRequest = 0, shippingLoading = false;
  let warehouse = null, warehouseRequest = 0, warehouseLoading = false, warehouseShopsLoaded = false;
  let dataModule = '';
  let dialogModule = '', dialogCaptureTemplateId = '', dialogTemplates = [], dialogOrganization = '';
  let revision = 0, dialogRequest = 0, inlineScope = null;
  let chartKey = '', chartLoading = false;
  const currentModule = () => typeof commerceDataModule === 'function' ? commerceDataModule() : 'CAPTURE';
  function scoped(path, options = {}, scope = currentModule(), captureTemplateId = '') {
    if (captureTemplateId) path += `?captureTemplateId=${encodeURIComponent(captureTemplateId)}`;
    return context.api(path,{...options,headers:{...(options.headers||{}),'X-Commerce-Module':scope}});
  }
  const normalize = value => ['TIKTOK','TIKTOK_SHOP'].includes(String(value).toUpperCase()) ? 'TIKTOK_SHOP' : 'SHOPEE';
  const byId = id => document.getElementById(id);
  function get(target) {
    return organization === context?.getUser()?.organizationId && dataModule === currentModule()
      ? templates.find(item => item.platform === normalize(target)) : null;
  }
  const dialogTemplate = target => dialogTemplates.find(item => item.platform === target);
  const dialogApi = (path, options) => scoped(path, options, dialogModule, inlineScope && !inlineScope.exists() ? '' : dialogCaptureTemplateId);
  function dialogActive(request) {
    return request === dialogRequest && dialogModule === currentModule()
      && dialogOrganization === context.getUser()?.organizationId;
  }

  async function ensure(force = false) {
    const org = context?.getUser()?.organizationId;
    if (!org) throw Error('请先登录');
    const scope = currentModule();
    if (org !== organization || scope !== dataModule) {
      organization = org; dataModule = scope; templates = []; pending = null;
    }
    if (!force && templates.length) return templates;
    if (!pending || force) {
      const requestRevision=++revision;
      const request = scoped('/api/v1/product-listing-templates',{},scope).then(result => {
        if (requestRevision !== revision || context.getUser()?.organizationId !== org || organization !== org || dataModule !== scope || currentModule() !== scope)
          throw Error('当前功能或公司已变更，请重新打开');
        if (!Array.isArray(result.data) || result.data.length !== 2) throw Error('模板读取不完整，请重试');
        templates = result.data; return templates;
      }).finally(() => { if (pending === request) pending = null; });
      pending = request;
    }
    return pending;
  }
  function fields(template) {
    if (!template?.enabled) return {};
    return {weightGrams:String(template.weightGrams),packageLengthCm:String(template.packageLengthCm),
      packageWidthCm:String(template.packageWidthCm),packageHeightCm:String(template.packageHeightCm)};
  }
  function logisticInfo(channels, config) {
    const enabled = channels.filter(channel=>channel.enabled === true);
    const available = new Set(enabled.map(channel=>String(channel.logistics_channel_id)));
    const selected = config.mode === 'ALL_ENABLED' ? available : new Set((config.channelIds || []).map(String));
    if (!['ALL_ENABLED','SELECTED'].includes(config.mode) || !selected.size)
      throw Error('请在定制模板配置中选择至少一个已开通的物流渠道');
    if ([...selected].some(id=>!available.has(id)))
      throw Error('配置的物流渠道已停用或不属于当前店铺，请重新配置物流');
    return enabled.map(channel=>({logistic_id:Number(channel.logistics_channel_id),enabled:selected.has(String(channel.logistics_channel_id))}));
  }
  function setBusy(value) {
    busy = value;
    inlineScope?.lockPlatformTabs?.(value && dialogTemplates.length > 0);
    byId('product-listing-template-form').querySelectorAll('input,textarea,select,button').forEach(control => {
      if (!['close-product-listing-templates','cancel-product-listing-templates'].includes(control.id))
        control.disabled = value || control.dataset.logisticsEnabled === 'false'
          || (!control.dataset.listingPlatform && !context.canEdit());
    });
    byId('save-product-listing-template').disabled = value || chartLoading || !context.canEdit() || (platform === 'SHOPEE' ? shippingLoading : warehouseLoading);
    byId('save-product-listing-template').textContent = value ? '保存中…' : '保存模板';
  }
  const draftValues = new Map();
  function readDraft() {
    return {name:byId('listing-template-name').value,enabled:Boolean(dialogCaptureTemplateId) || byId('listing-template-enabled').checked,
      description:byId('listing-template-description').value,
      sizeChartImageKey:inlineScope ? chartKey : dialogTemplate(platform)?.sizeChartImageKey || '',
      weightGrams:String(Math.round(Number(byId('listing-template-weight').value)*1000000)/1000),
      packageLengthCm:byId('listing-template-length').value,packageWidthCm:byId('listing-template-width').value,
      packageHeightCm:byId('listing-template-height').value,version:dialogTemplate(platform)?.version};
  }
  function shippingDraft() {
    const shopId = byId('listing-logistics-shop').value;
    if (!shopId || platform !== 'SHOPEE') return null;
    if (!shipping || shipping.shopId !== shopId || shippingLoading) throw Error('请等待店铺物流读取成功，或清空店铺选择后仅保存详情模板');
    return {shopId,mode:byId('listing-logistics-mode').value,version:shipping.version,
      channelIds:[...byId('listing-logistics-channels').querySelectorAll('input:checked')].map(input=>input.value)};
  }
  function renderShipping() {
    byId('listing-logistics-section').hidden = platform !== 'SHOPEE';
    byId('listing-logistics-mode-label').hidden = !shipping;
    const container = byId('listing-logistics-channels'); container.replaceChildren();
    if (!shipping) return;
    byId('listing-logistics-mode').value = shipping.mode;
    for (const channel of shipping.channels) {
      const row = document.createElement('label'); row.className = 'listing-logistics-channel';
      const text = document.createElement('span'); text.textContent = channel.name;
      const note = document.createElement('small'); note.textContent = channel.enabled ? '店铺已开通' : '店铺未开启';
      text.append(note);
      const input = document.createElement('input'); input.type = 'checkbox'; input.value = channel.id;
      input.checked = channel.selected; input.dataset.logisticsEnabled = String(channel.enabled);
      input.disabled = busy || !channel.enabled || !context.canEdit();
      input.addEventListener('change',()=>{byId('listing-logistics-mode').value = 'SELECTED';});
      row.append(text,input); container.append(row);
    }
  }
  async function loadShippingShops() {
    const org = context.getUser()?.organizationId;
    shipping = null; shippingLoading = false; const request = ++shippingRequest;
    const select = byId('listing-logistics-shop');
    select.replaceChildren(new Option('选择店铺设置物流','')); renderShipping();
    byId('listing-logistics-status').textContent = '默认启用目标店铺已开通的物流渠道。';
    try {
      const result = await dialogApi('/api/v1/product-listing-templates/logistics/shops');
      if (request !== shippingRequest || context.getUser()?.organizationId !== org) return;
      for (const shop of result.data || []) select.append(new Option(`${shop.name || shop.externalShopId} · ${shop.region || 'Shopee'}`,shop.id));
      if (!result.data?.length) byId('listing-logistics-status').textContent = '暂无已连接的虾皮店铺；连接后可配置物流。';
    } catch(error) {
      if (request === shippingRequest && context.getUser()?.organizationId === org) byId('listing-logistics-status').textContent = `店铺读取失败：${error.message}`;
    }
  }
  async function loadShipping() {
    const shopId = byId('listing-logistics-shop').value, org = context.getUser()?.organizationId, request = ++shippingRequest;
    shipping = null; shippingLoading = Boolean(shopId); renderShipping(); setBusy(busy);
    byId('listing-logistics-status').textContent = shopId ? '正在读取该店铺的官方物流渠道…' : '默认启用目标店铺已开通的物流渠道。';
    if (!shopId) return;
    try {
      const result = await dialogApi('/api/v1/product-listing-templates/logistics/'+encodeURIComponent(shopId),{signal:AbortSignal.timeout(95000)});
      if (request !== shippingRequest || context.getUser()?.organizationId !== org) return;
      if (result.data?.shopId !== shopId || !Array.isArray(result.data?.channels)) throw Error('物流返回不完整，请重试');
      shipping = {...result.data, version: inlineScope && !inlineScope.exists() ? 0 : result.data.version}; renderShipping();
      byId('listing-logistics-status').textContent = shipping.version ? `已保存 · 物流版本 ${shipping.version}` : '尚未单独配置，默认启用全部已开通渠道。';
    } catch(error) {
      if (request === shippingRequest && context.getUser()?.organizationId === org) byId('listing-logistics-status').textContent = error.message;
    } finally {
      if (request === shippingRequest && context.getUser()?.organizationId === org) {shippingLoading = false;setBusy(busy);}
    }
  }
  function warehouseDraft() {
    const shopId=byId('listing-warehouse-shop').value;
    if(platform!=='TIKTOK_SHOP'||!shopId)return null;
    if(warehouseLoading||!warehouse||warehouse.shopId!==shopId)
      throw Error('请等待店铺发货仓库读取成功后保存');
    const warehouseId=byId('listing-warehouse-choice').value;
    if(warehouseId&&!warehouse.warehouses.some(w=>w.id===warehouseId))throw Error('请选择当前店铺可用的发货仓库');
    if(!warehouse.warehouses.length)throw Error('目标店铺没有可用的发货仓库');
    return {shopId,warehouseId,version:warehouse.version};
  }
  function renderWarehouse() {
    byId('listing-warehouse-section').hidden=platform!=='TIKTOK_SHOP';
    const select=byId('listing-warehouse-choice');
    byId('listing-warehouse-choice-label').hidden=!warehouse;
    if (!warehouse) { select.replaceChildren(); return; }
    const automatic=[...warehouse.warehouses].sort((a,b)=>{
      const rank=w=>w.isDefault?0:w.subType==='CB_OVERSEA_WAREHOUSE'?1:2;
      return rank(a)-rank(b)||(a.id<b.id?-1:a.id>b.id?1:0);
    })[0];
    select.replaceChildren(new Option('自动选择'+(automatic?' · '+(automatic.name||automatic.id):''),''));
    for(const item of warehouse.warehouses)
      select.append(new Option(`${item.name||'发货仓'} · ${item.id}${item.isDefault?' · 平台默认':''}${item.subType==='CB_OVERSEA_WAREHOUSE'?' · 海外仓':''}`,item.id));
    if(warehouse.warehouseId&&!warehouse.warehouses.some(w=>w.id===warehouse.warehouseId)){
      const invalid=new Option('原配置仓库已不可用，请重新选择',warehouse.warehouseId);invalid.disabled=true;select.append(invalid);
    }
    select.value=warehouse.warehouseId;
    showWarehouseAddress();
  }
  function showWarehouseAddress() {
    if(!warehouse)return;
    const selected=byId('listing-warehouse-choice').value;
    const auto=[...warehouse.warehouses].sort((a,b)=>{
      const rank=w=>w.isDefault?0:w.subType==='CB_OVERSEA_WAREHOUSE'?1:2;
      return rank(a)-rank(b)||(a.id<b.id?-1:a.id>b.id?1:0);
    })[0];
    const item=selected?warehouse.warehouses.find(w=>w.id===selected):auto;
    byId('listing-warehouse-status').textContent=item
      ? `上传将使用：${item.name||item.id}${item.address?' · '+item.address:''}`
      : warehouse.error||'未读取到可用发货仓库';
  }
  async function loadWarehouseShops() {
    const request=++warehouseRequest,org=context.getUser()?.organizationId;
    warehouse=null;warehouseLoading=false;
    const select=byId('listing-warehouse-shop');select.replaceChildren(new Option('选择店铺查看发货地址',''));
    renderWarehouse();byId('listing-warehouse-status').textContent='上传自动读取目标店铺发货仓库，优先平台默认；没有默认时优先海外仓。';
    try{
      const response=await dialogApi('/api/v1/product-listing-templates/warehouses/shops');
      if(request!==warehouseRequest||org!==context.getUser()?.organizationId||dialogModule!==currentModule())return;
      for(const shop of response.data||[])select.append(new Option(`${shop.name||shop.externalShopId} · ${shop.region||'TikTok Shop'}`,shop.id));
      if(!response.data?.length)byId('listing-warehouse-status').textContent='暂无已授权的 TikTok Shop 店铺。';
      if(response.data?.length===1){select.value=response.data[0].id;await loadWarehouse();}
    }catch(error){if(request===warehouseRequest)byId('listing-warehouse-status').textContent=error.message;}
  }
  async function loadWarehouse() {
    const shopId=byId('listing-warehouse-shop').value,request=++warehouseRequest,org=context.getUser()?.organizationId;
    warehouse=null;warehouseLoading=Boolean(shopId);renderWarehouse();setBusy(busy);
    byId('listing-warehouse-status').textContent=shopId?'正在读取该店铺的官方发货仓库…':'上传时自动读取目标店铺发货仓库。';
    if(!shopId)return;
    try{
      const response=await dialogApi('/api/v1/product-listing-templates/warehouses/'+encodeURIComponent(shopId),{signal:AbortSignal.timeout(180000)});
      if(request!==warehouseRequest||org!==context.getUser()?.organizationId||dialogModule!==currentModule())return;
      if(response.data?.shopId!==shopId||!Array.isArray(response.data.warehouses))throw Error('发货仓库读取不完整，请重试');
      warehouse={...response.data, version:inlineScope && !inlineScope.exists() ? 0 : response.data.version};renderWarehouse();
    }catch(error){if(request===warehouseRequest)byId('listing-warehouse-status').textContent=error.message;}
    finally{if(request===warehouseRequest){warehouseLoading=false;setBusy(busy);}}
  }
  function renderChart() {
    const section = byId('listing-template-chart');
    section.hidden = !inlineScope;
    if (!inlineScope) return;
    const preview = byId('listing-template-chart-preview');
    preview.hidden = !chartKey;
    if (chartKey) preview.src = '/api/v1/product-listing-templates/size-chart-image?key=' + encodeURIComponent(chartKey);
    else preview.removeAttribute('src');
    byId('listing-template-chart-remove').hidden = !chartKey;
  }

  async function uploadChart(file) {
    if (!inlineScope || !file || busy || chartLoading || !context.canEdit()) return;
    const request = dialogRequest, target = platform;
    const message = byId('listing-template-chart-status');
    if (!['image/png', 'image/jpeg'].includes(file.type) || !file.size || file.size > 8 * 1024 * 1024) {
      message.textContent = '请选择 8 MB 以内的 PNG 或 JPG 尺码图';
      return;
    }
    chartLoading = true;
    setBusy(true);
    message.textContent = '正在上传尺码图…';
    try {
      const body = new FormData();
      body.append('file', file);
      const response = await scoped('/api/v1/product-listing-templates/size-chart-image',
        {method: 'POST', body, signal: AbortSignal.timeout(60000)}, dialogModule);
      if (!dialogActive(request) || target !== platform) return;
      const key = response.data?.storageKey;
      if (!/^[a-f0-9]{64}\/[a-f0-9]{64}$/.test(key || '')) throw Error('尺码图上传失败，请重试');
      chartKey = key;
      renderChart();
      message.textContent = '已上传，保存模板后生效。';
    } catch (error) {
      if (dialogActive(request) && target === platform) message.textContent = error.message;
    } finally {
      if (dialogActive(request) && target === platform) {
        chartLoading = false;
        byId('listing-template-chart-file').value = '';
        setBusy(false);
      }
    }
  }

  function render() {
    const template = draftValues.get(platform) || dialogTemplate(platform);
    if (!template) return;
    chartKey = template.sizeChartImageKey || '';
    byId('listing-template-chart-status').textContent = '';
    renderChart();
    byId('listing-template-name').value = template.name;
    byId('listing-template-enabled').checked = Boolean(dialogCaptureTemplateId) || template.enabled;
    byId('listing-template-description').value = template.description;
    byId('listing-template-weight').value = Number(template.weightGrams)/1000;
    for (const [id,key] of [['length','packageLengthCm'],['width','packageWidthCm'],['height','packageHeightCm']])
      byId('listing-template-'+id).value = template[key];
    document.querySelectorAll('[data-listing-platform]').forEach(button => button.setAttribute('aria-selected',String(button.dataset.listingPlatform === platform)));
    byId('listing-template-error').textContent = '';
    byId('listing-template-status').textContent = template.version ? `已保存 · 版本 ${template.version}` : dialogCaptureTemplateId ? '未保存到此款式' : '通用默认模板';
    byId('listing-logistics-section').hidden = platform !== 'SHOPEE';
    byId('listing-warehouse-section').hidden = platform !== 'TIKTOK_SHOP';
    setBusy(false);
  }
  function resetDialog() {
    dialogRequest++; shippingRequest++; warehouseRequest++;
    dialogModule = ''; dialogCaptureTemplateId = ''; dialogOrganization = ''; dialogTemplates = [];
    shipping = null; shippingLoading = false; warehouse = null; warehouseLoading = false; warehouseShopsLoaded = false;
    draftValues.clear(); chartKey = ''; chartLoading = false; renderChart();
  }

  function unmountInline() {
    if (!inlineScope) return;
    byId('product-listing-template-dialog').append(byId('product-listing-template-form'));
    inlineScope.lockPlatformTabs?.(false);
    inlineScope = null;
    resetDialog();
  }

  function mountInline(host, scope) {
    if (!context || inlineScope?.id === scope.id) return;
    const dialog = byId('product-listing-template-dialog');
    if (dialog.open) dialog.close();
    host.append(byId('product-listing-template-form'));
    inlineScope = scope;
    void readSettings(scope.id, '定制模板配置');
  }

  function open(captureTemplateId = '', captureName = '') {
    const dialog = byId('product-listing-template-dialog');
    if (dialog.open) return;
    unmountInline();
    const name = {CAPTURE:'采集链接',FISSION:'一键裂变',TEMPLATES:'模板配置',ADS:'广告测款',ASSETS:'素材管理'}[currentModule()];
    dialog.showModal();
    return readSettings(captureTemplateId, captureTemplateId ? captureName + ' · 定制模板配置' : name + ' · 上传配置');
  }

  async function readSettings(captureTemplateId, title) {
    resetDialog();
    const request = dialogRequest;
    dialogModule = currentModule();
    dialogCaptureTemplateId = captureTemplateId;
    dialogOrganization = context.getUser()?.organizationId;
    byId('listing-template-title').textContent = title;
    platform = inlineScope?.getPlatform?.() || 'SHOPEE';
    const form = byId('product-listing-template-form');
    form.reset();
    byId('listing-template-enabled').closest('label').hidden = Boolean(captureTemplateId);
    byId('listing-template-description-priority').textContent = '套版上架使用在此保存的详情文案和包裹规格。';
    byId('listing-template-description-priority').hidden = !captureTemplateId;
    byId('listing-template-legacy-note').hidden = Boolean(captureTemplateId);
    byId('listing-template-error').textContent = '';
    byId('listing-template-status').textContent = '正在读取模板…';
    const unsaved = inlineScope && !inlineScope.exists();
    setBusy(true);
    try {
      const requestTemplates = captureTemplateId
        ? dialogApi('/api/v1/product-listing-templates').then(result => result.data) : ensure(true);
      const [loaded] = await Promise.all([requestTemplates, loadShippingShops()]);
      if (!dialogActive(request)) return;
      if (!Array.isArray(loaded) || loaded.length !== 2) throw Error('模板读取不完整，请重试');
      dialogTemplates = unsaved ? loaded.map(item => ({...item, version: 0})) : loaded;
      render();
      if (inlineScope) loadInlineWarehouseIfNeeded();
      else void loadWarehouseShops();
    } catch (error) {
      if (dialogActive(request)) {
        byId('listing-template-error').textContent = error.message;
        setBusy(false); byId('save-product-listing-template').disabled = true;
      }
    }
  }
  async function save(event) {
    event.preventDefault();
    const request = dialogRequest;
    if (busy || !context.canEdit() || !dialogActive(request) || !dialogTemplate(platform)) return;
    const target = platform, body = readDraft();
    let shippingBody;
    try {
      shippingBody = shippingDraft();
      if (shippingBody) body.logisticsConfig = shippingBody;
      const warehouseBody=warehouseDraft();if(warehouseBody)body.warehouseConfig=warehouseBody;
    } catch(error) {byId('listing-template-error').textContent = error.message;return;}
    setBusy(true); byId('listing-template-error').textContent = '';
    try {
      if (inlineScope) await inlineScope.ensureSaved();
      if (!dialogActive(request)) return;
      const result = await dialogApi('/api/v1/product-listing-templates/'+target,
        {method:'PUT',headers:{'Content-Type':'application/json'},body:JSON.stringify(body)});
      if (!dialogActive(request)) return;
      dialogTemplates = dialogTemplates.map(item => item.platform === target ? result.data : item);
      if (!dialogCaptureTemplateId) templates = dialogTemplates;
      if (shippingBody && shipping?.shopId === shippingBody.shopId) {
        shipping.version = shippingBody.version+1; shipping.mode = shippingBody.mode;
        shipping.channels = shipping.channels.map(channel=>({...channel,selected:channel.enabled && (shipping.mode === 'ALL_ENABLED' || shippingBody.channelIds.includes(channel.id))}));
        renderShipping();byId('listing-logistics-status').textContent = `保存成功 · 物流版本 ${shipping.version}`;
      }
      draftValues.delete(target); render();
      if(body.warehouseConfig&&warehouse?.shopId===body.warehouseConfig.shopId){
        warehouse.version=body.warehouseConfig.version+1;warehouse.warehouseId=body.warehouseConfig.warehouseId;renderWarehouse();
      }
      byId('listing-template-status').textContent = '保存成功';
      if (!dialogCaptureTemplateId) context.onSaved?.();
    } catch(error) {
      if (dialogActive(request)) byId('listing-template-error').textContent = error.message;
    } finally {
      if (dialogActive(request)) setBusy(false);
    }
  }
  function preview(capture) {
    const section = byId('product-listing-template-preview');
    if (!section) return;
    section.hidden = !capture;
    if (!capture) return;
    if (section.dataset.captureId !== capture.id) {
      section.dataset.captureId = capture.id;
      byId('product-template-preview-platform').value = normalize(capture.sourcePlatform);
    }
    const target = byId('product-template-preview-platform').value, template = get(target);
    byId('product-template-preview-specs').textContent = !template ? '正在读取平台模板…'
      : template.enabled ? `${template.name} · ${Number(template.weightGrams)/1000} kg · ${template.packageLengthCm} × ${template.packageWidthCm} × ${template.packageHeightCm} cm`
      : '沿用原商品详情与包裹设置';
    byId('product-template-preview-description').textContent = template?.enabled ? template.description : (capture.normalizedData?.originalDescription ?? capture.description ?? '');
  }
  function loadInlineWarehouseIfNeeded() {
    if (inlineScope && platform === 'TIKTOK_SHOP' && !warehouseShopsLoaded) {
      warehouseShopsLoaded = true;
      void loadWarehouseShops();
    }
  }
  function switchPlatform(target) {
    if (platform === target) return true;
    if (!dialogTemplates.length) {
      platform = target;
      return true;
    }
    if (busy) return false;
    if (shipping && platform === 'SHOPEE' && !shippingLoading) {
      const draft = shippingDraft(); shipping.mode = draft.mode;
      shipping.channels = shipping.channels.map(channel=>({...channel,selected:draft.channelIds.includes(channel.id)}));
    }
    draftValues.set(platform,readDraft()); platform = target; render(); renderShipping();
    renderWarehouse();
    loadInlineWarehouseIfNeeded();
    return true;
  }
  function selectInlinePlatform(target) {
    return !inlineScope || switchPlatform(target);
  }
  function init(config) {
    context = config;
    const dialog = byId('product-listing-template-dialog');
    dialog.addEventListener('close', () => { if (!dialog.open && !inlineScope) resetDialog(); });
    root.addEventListener?.('hashchange', () => {
      const route = root.location.hash.split('?')[0];
      if (dialog.open && (dialogModule !== currentModule()
          || (dialogCaptureTemplateId && route !== '#product-capture-templates'))) {
        resetDialog(); dialog.close();
      }
    });
    root.addEventListener?.('heyi:company-reset', () => {
      revision++; pending = null; templates = []; organization = ''; dataModule = '';
      unmountInline(); resetDialog();
      if (dialog.open) dialog.close();
    });
    for (const button of document.querySelectorAll('#open-product-listing-templates, [data-listing-template-opener]')) {
      button.addEventListener('click', () => void open());
    }
    for (const id of ['close-product-listing-templates','cancel-product-listing-templates'])
      byId(id).addEventListener('click', () => byId('product-listing-template-dialog').close());
    byId('product-listing-template-form').addEventListener('submit', save);
    byId('listing-template-chart-file').addEventListener('change', event => {
      void uploadChart(event.target.files?.[0]);
      event.target.value = '';
    });
    byId('listing-template-chart-remove').addEventListener('click', () => {
      if (!inlineScope || busy || chartLoading || !context.canEdit()) return;
      chartKey = '';
      renderChart();
      byId('listing-template-chart-status').textContent = '保存模板后移除尺码图。';
    });
    byId('listing-logistics-shop').addEventListener('change',loadShipping);
    byId('listing-warehouse-shop').addEventListener('change',loadWarehouse);
    byId('listing-warehouse-choice').addEventListener('change',()=>{
      if(warehouse)warehouse.warehouseId=byId('listing-warehouse-choice').value;
      showWarehouseAddress();
    });
    byId('listing-logistics-mode').addEventListener('change',()=>{
      if (!shipping) return;
      shipping.mode = byId('listing-logistics-mode').value;
      if (shipping.mode === 'ALL_ENABLED') shipping.channels = shipping.channels.map(channel=>({...channel,selected:channel.enabled}));
      else shipping.channels = shipping.channels.map(channel=>({...channel,selected:[...byId('listing-logistics-channels').querySelectorAll('input:checked')].some(input=>input.value === channel.id)}));
      renderShipping();
    });
    document.querySelectorAll('[data-listing-platform]').forEach(button => button.addEventListener('click', () => {
      const target = button.dataset.listingPlatform;
      if (switchPlatform(target)) inlineScope?.onPlatformChange?.(target);
    }));
    byId('product-template-preview-platform').addEventListener('change', () => preview(context.getCapture()));
  }
  const api = {init,ensure,get,fields,preview,logisticInfo,open,mountInline,unmountInline,selectInlinePlatform};
  if (typeof module !== 'undefined') module.exports = {fields,normalize,logisticInfo};
  else root.ProductListingTemplates = api;
})(typeof window === 'undefined' ? globalThis : window);
