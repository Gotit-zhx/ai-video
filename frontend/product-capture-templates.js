(() => {
  'use strict';
  const root = document.querySelector('#capture-template-workspace');
  if (!root) return;
  const $ = id => root.querySelector('#ct-' + id);
  const all = selector => root.querySelectorAll(selector);
  const icons = {chevronDown:'m6 9 6 6 6-6',plus:'M12 5v14M5 12h14',check:'m5 12 4 4L19 6',search:'m21 21-5-5M18 10a8 8 0 1 1-16 0 8 8 0 0 1 16 0',info:'M12 11v6M12 7h.01M22 12a10 10 0 1 1-20 0 10 10 0 0 1 20 0',layers:'m12 3 10 6-10 6L2 9l10-6M2 13l10 6 10-6M2 17l10 6 10-6',upload:'M12 16V3m-5 5 5-5 5 5M4 15v5h16v-5',pipette:'m14 5 5 5M3 21l3-1 12-12-4-4L2 16v4h4M14 4l2-2 6 6-2 2',close:'m6 6 12 12M6 18 18 6',lock:'M6 10V7a6 6 0 0 1 12 0v3M4 10h16v12H4zM12 15v3'};
  const icon = (name) => `<svg class="ct-icon" viewBox="0 0 24 24" aria-hidden="true"><path d="${icons[name] || icons.layers}"/></svg>`;
  all('[data-icon]').forEach((el) => el.outerHTML = icon(el.dataset.icon));
  const uid = () => crypto.randomUUID();
  const color = (name,hex) => ({id:uid(),name,hex,colorCode:'',sizes:[]});
  const markets = {PH:'菲律宾', MY:'马来西亚', TH:'泰国', VN:'越南', SG:'新加坡', ID:'印度尼西亚',
    TW:'中国台湾', US:'美国', GB:'英国', JP:'日本', BR:'巴西', MX:'墨西哥', DE:'德国', FR:'法国', IT:'意大利', ES:'西班牙'};
  const currencies = {PH:'PHP', MY:'MYR', TH:'THB', VN:'VND', SG:'SGD', ID:'IDR', TW:'TWD',
    US:'USD', GB:'GBP', JP:'JPY', BR:'BRL', MX:'MXN', DE:'EUR', FR:'EUR', IT:'EUR', ES:'EUR'};
  const listingTabs = [...all('[data-ct-listing-platform]')];
  const listingPanels = new Map(listingTabs.map(tab => [
    tab.dataset.ctListingPlatform, root.querySelector('#' + tab.getAttribute('aria-controls'))
  ]));
  const fixedAttributeFields = [
    ['material', '材质'], ['fit', '包容度'], ['pattern', '图案花纹'], ['sleeveType', '袖型'],
    ['style', '风格'], ['neckline', '领型'], ['sizeType', '尺码类型'], ['careInstructions', '洗涤说明'],
    ['season', '季节'], ['quantityPerPack', '每包数量'], ['garmentLength', '衣长'], ['occasion', '场合'],
    ['sleeveLength', '袖长'], ['design', '设计（款式）'], ['design2', '设计（装饰）']
  ];
  const selectedListingSites = new Map();
  const variant = (name='',image='',filename='',sample=false) => ({id:uid(),name,image,filename,sample,styleCode:'',colors:[color('','')],sizes:[],styleMasterSizes:[],listingProfiles:[]});
  const newTemplate = () => ({id:uid(),name:'',description:'',masterSizes:[],variants:[variant()]});
  let templates = [newTemplate()];
  let selected = templates[0].id, toastTimer, picking = null;
  const edits = new Map(), controllers = new Set();
  let generation=0, organization=null, entering=false;
  const endpoint='/api/v1/product-capture-templates';
  async function request(path,options={}){
    const ticket=generation, org=currentUser?.organizationId, controller=new AbortController();controllers.add(controller);
    try{
      const result=await api(path,{...options,signal:controller.signal});
      if(ticket!==generation||org!==currentUser?.organizationId)throw new DOMException('Company changed','AbortError');
      if(result?.success!==true)throw new Error(result?.message||'操作失败，请重试');
      return result.data;
    }finally{controllers.delete(controller);}
  }
  const transport={
    list:offset=>request(`${endpoint}?offset=${offset}&limit=50`),
    upload:file=>{const body=new FormData();body.append('file',file);return request(`${endpoint}/images`,{method:'POST',body});},
    save:(template,draft)=>request(`${endpoint}/${encodeURIComponent(template.id)}`,{method:'PUT',headers:{'Content-Type':'application/json'},body:JSON.stringify({
      version:template.version||0,draft,name:template.name,description:template.description,
      fixedAttributes:template.fixedAttributes || {}, masterSizes:template.masterSizes || [],
      removedVariantIds:(template.savedStyleIds || []).filter(id => !template.variants.some(style => style.id === id)),
      variants: template.variants.map(v => ({
        id: v.id, name: v.name, imageId: v.imageId, styleCode: v.styleCode,
        colors: v.colors.map(c => ({id: c.id, name: c.name, hex: c.hex, colorCode: c.colorCode, sizes: c.sizes})),
        sizes: v.sizes || [], styleMasterSizes: v.styleMasterSizes,
        listingProfiles: (v.listingProfiles || []).map(profile => ({...profile,
          attributes: (profile.attributes || []).filter(attribute => attribute.id && attribute.values?.some(value => value.id || value.name))
        }))
      }))
    })})
  };
  let canEdit=false, ready=false, busy=false, loaded=0, total=0;
  function lockControls(){
    all('.ct-editor input, .ct-editor select, .ct-editor button').forEach(node => {
      if (sizeSession?.saving && sizeDialog.contains(node)) {
        node.disabled = true;
      } else if (node.matches('.ct-size-open, #ct-size-close')) {
        node.disabled = node.matches('.ct-size-open') && (busy || !ready);
      } else if (!node.closest('.ct-settings-section') && !node.matches('[data-ct-listing-platform], [data-ct-listing-site-navigation]')) {
        node.disabled = busy || !canEdit || node.dataset.loading === 'true' || node.dataset.unavailable === 'true';
      }
    });
    $('select-style').disabled = busy || !ready || current().variants.length < 2;
    $('save').disabled = busy || !canEdit || Boolean(edits.get(selected)?.pending);
    all('.ct-template-item').forEach(node=>node.disabled=busy||!ready);
    $('load-more-templates').disabled=busy;
  }
  function setBusy(value){busy=value;lockControls();}
  const current = () => templates.find(t => t.id === selected);
  const selectedStyles = new Map();
  const sizeDialog = $('size-dialog');
  let sizeSession = null;
  const active = () => current().variants.find(style => style.id === selectedStyles.get(selected)) || current().variants[0];


  function mountSettings() {
    const template = current();
    const scope = {
      id: template.id, exists: () => Boolean(template.version), ensureSaved: () => saveTemplate(template),
      getPlatform: () => listingTabs.find(tab => tab.getAttribute('aria-selected') === 'true').dataset.ctListingPlatform,
      onPlatformChange: selectListingPlatform,
      lockPlatformTabs: locked => { for (const tab of listingTabs) tab.disabled = locked; }
    };
    window.ProductMainImageStyles?.setCaptureTemplate(scope.id, scope);
    window.ProductListingTemplates?.mountInline($('listing-host'), scope);
  }
  function el(tag,className,text){const node=document.createElement(tag);if(className)node.className=className.split(' ').map(name=>'ct-'+name).join(' ');if(text!==undefined)node.textContent=text;return node;}
  function toast(message) {
    if (!message || !currentUser?.organizationId) return;
    clearTimeout(toastTimer);
    const pageNotice = $('toast'), dialogNotice = $('size-feedback');
    const notice = sizeDialog.open ? dialogNotice : pageNotice;
    (sizeDialog.open ? pageNotice : dialogNotice).hidden = true;
    notice.textContent = message;
    notice.hidden = false;
    toastTimer = setTimeout(() => { notice.hidden = true; }, 4500);
  }
  function editState(template) {
    if (!edits.has(template.id)) edits.set(template.id, {revision: 0, saved: 0});
    return edits.get(template.id);
  }
  function saveStatus(template, message) {
    if (template.id === selected) $('save-state').textContent = message;
  }
  function settledStatus(template) {
    return !canEdit ? '仅查看' : !template.version ? '自动保存已开启'
      : template.draft ? '草稿已保存' : '已保存';
  }
  function saveSoon(template, state) {
    clearTimeout(state.timer);
    state.timer = setTimeout(() => void saveTemplate(template).catch(() => {}), 600);
  }
  function changed() {
    const template = current(), state = editState(template);
    state.revision++;
    saveStatus(template, '等待自动保存…');
    saveSoon(template, state);
  }

  function drawList(){
    $('template-count').textContent=templates.length;
    const list=$('template-list');list.replaceChildren();
    const query=$('search').value.trim().toLowerCase();
    templates.filter(t=>t.name.toLowerCase().includes(query)).forEach(t=>{
      const button=el('button','template-item');button.type='button';button.setAttribute('aria-pressed',String(t.id===selected));
      const image=t.variants.find(v=>v.image)?.image;
      if(image){const img=el('img');img.src=image;img.alt='';button.append(img);}else{const blank=el('span','template-thumb-empty');blank.innerHTML=icon('layers');button.append(blank);}
      const text=el('span');text.append(el('strong','',t.name||'填写模板'),el('small','',`${t.variants.length > 1 ? t.variants.length + ' 个版型' : t.variants[0]?.styleCode || '未填写编码'} · ${t.variants.reduce((n,v)=>n+v.colors.length,0)} 个颜色`));button.append(text);
      button.onclick = () => {
        if (busy || selected === t.id) return;
        const previous = current(), state = edits.get(previous.id);
        if (state?.revision !== state?.saved) void saveTemplate(previous).catch(() => {});
        selected = t.id;
        drawEditor(); drawList(); mountSettings();
        const edit = edits.get(t.id);
        saveStatus(t, edit?.revision !== edit?.saved ? '等待保存…' : settledStatus(t));
      };list.append(button);
    });
    if(!list.children.length)list.append(el('p','empty-list','未找到模板'));lockControls();
  }
  function drawEditor(){const t=current();$('editor-title').textContent=t.name||'填写模板';$('template-name').value=t.name;$('template-description').value=t.description;drawVariant();drawListingProfiles();}
  function styleLabel(style, index) {
    return [style.name.trim() || `版型 ${index + 1}`, style.styleCode?.trim().toUpperCase()].filter(Boolean).join(' · ');
  }
  function drawStyleNavigation() {
    const styles = current().variants, selectedStyle = active();
    const picker = $('select-style');
    picker.replaceChildren(...styles.map((style, index) => new Option(styleLabel(style,index), style.id)));
    picker.value = selectedStyle.id;
    $('remove-style').hidden = styles.length === 1;
    const name = selectedStyle.name.trim().toUpperCase(), code = (selectedStyle.styleCode || '').trim().toUpperCase();
    const otherStyles = styles.filter(style => style !== selectedStyle);
    const nameConflict = !!name && otherStyles.some(style => style.name.trim().toUpperCase() === name);
    const codeConflict = !!code && otherStyles.some(style => (style.styleCode || '').trim().toUpperCase() === code);
    $('variant-name').setAttribute('aria-invalid', String(nameConflict));
    $('style-code').setAttribute('aria-invalid', String(codeConflict));
    const error = $('style-error');
    error.textContent = nameConflict ? '同一模板的版型名称不能重复' : codeConflict ? '同一模板的版型编码不能重复' : '';
    error.hidden = !error.textContent;
  }
  function addStyle(copyCurrent) {
    if (!canEdit || busy) return;
    const template = current();
    if (template.variants.length >= 30) { toast('每个模板最多配置 30 个版型'); return; }
    const next = variant();
    if (copyCurrent) {
      const source = active();
      const copySizes = rows => rows.map(row => ({...row, id: uid()}));
      next.styleMasterSizes = copySizes(source.styleMasterSizes);
      next.colors = source.colors.map(color => ({...color, id: uid(), sizes: copySizes(color.sizes)}));
    }
    template.variants.push(next);
    selectedStyles.set(template.id, next.id);
    changed(); drawVariant(); $('variant-name').focus();
  }
  $('select-style').onchange = e => {
    if (busy) return;
    selectedStyles.set(selected, e.target.value);
    drawVariant();
  };
  $('add-style').onclick = () => addStyle(false);
  $('copy-style').onclick = () => addStyle(true);
  $('remove-style').onclick = () => {
    const template = current(), style = active(), index = template.variants.indexOf(style);
    if (!canEdit || busy || template.variants.length < 2) return;
    if (!window.confirm(`移除「${styleLabel(style,index)}」及其颜色和尺码？`)) return;
    const profiles = template.variants[0].listingProfiles;
    template.variants.splice(index, 1);
    template.variants[0].listingProfiles = profiles;
    selectedStyles.set(template.id, template.variants[Math.min(index, template.variants.length - 1)].id);
    changed(); drawEditor(); $('select-style').focus();
  };
  function drawVariant(){const v=active();drawStyleNavigation();picking=null;$('dropzone').classList.remove('picking');$('image-hint').textContent='';$('image-hint').hidden=true;$('variant-name').value=v.name;$('style-code').value=v.styleCode||'';
    $('product-image').hidden=!v.image;if(v.image)$('product-image').src=v.image;else $('product-image').removeAttribute('src');
    $('image-empty').hidden=!!v.image;$('replace-image').hidden=!v.image;$('sample-tag').hidden=!v.sample;$('image-filename').textContent=v.filename||'尚未上传图片';drawColors();
  }
  function normalize(value){const hex=value.trim().replace(/^#/,'');if(/^[a-f\d]{3}$/i.test(hex))return '#'+hex.split('').map(c=>c+c).join('').toUpperCase();return /^[a-f\d]{6}$/i.test(hex)?'#'+hex.toUpperCase():null;}
  function drawPalette(){const v=active();$('color-count').textContent=`(${v.colors.length})`;$('palette').replaceChildren();v.colors.filter(c=>normalize(c.hex)).forEach(c=>{const swatch=el('span','palette-chip');swatch.style.backgroundColor=c.hex;swatch.title=`${c.name} ${c.hex}`;$('palette').append(swatch);});drawList();lockControls();}
  const bulkSizes = $('size-bulk');
  bulkSizes.onclick = () => {
    if (canEdit && ready && !busy) openMasterSizes();
  };

  const openColorCharts = new Map();
  function drawColors(){
    openColorCharts.clear();
    const container=$('colors');
    closeSizeDialog();
    container.replaceChildren();const v=active();
    bulkSizes.hidden = !canEdit;
    v.colors.forEach((c,i)=>{const row=el('div','color-row');const swatch=el('input');swatch.type='color';swatch.value=c.hex||'#FFFFFF';swatch.setAttribute('aria-label',`选择第 ${i+1} 个颜色`);
      const name=el('input');name.value=c.name;name.placeholder='颜色名称';name.maxLength=24;name.setAttribute('aria-label',`第 ${i+1} 个颜色名称`);
      const code=el('input');code.value=c.colorCode||'';code.placeholder='如：BK';code.maxLength=16;code.spellcheck=false;code.setAttribute('aria-label',`第 ${i+1} 个颜色编码`);
      code.oninput=()=>{c.colorCode=code.value;changed();};code.onblur=()=>{c.colorCode=code.value.trim().toUpperCase();code.value=c.colorCode;};
      const hex=el('input','hex');hex.value=c.hex;hex.placeholder='#RRGGBB';hex.maxLength=7;hex.spellcheck=false;hex.setAttribute('aria-label',`第 ${i+1} 个颜色 HEX 色值`);
      const error=el('span','color-error','请输入 3 位或 6 位十六进制色值');error.hidden=true;error.id=`error-${c.id}`;hex.setAttribute('aria-describedby',error.id);
      const update=(value)=>{const valid=normalize(value);error.hidden=!!valid;hex.setAttribute('aria-invalid',String(!valid));c.hex=valid||value;if(valid)swatch.value=valid;changed();drawPalette();return valid;};
      swatch.oninput=()=>{hex.value=swatch.value.toUpperCase();update(hex.value);};name.oninput = () => {
        c.name = name.value;
        labelSizeButton();
        changed(); drawPalette();
      };hex.oninput=()=>update(hex.value);hex.onblur=()=>{const valid=normalize(hex.value);if(valid)hex.value=valid;};
      const pick=el('button');pick.type='button';pick.innerHTML=icon('pipette');pick.title='从屏幕取色';pick.setAttribute('aria-label',`为第 ${i+1} 个颜色取色`);pick.onclick=async()=>{
        if(window.EyeDropper){try{const result=await new EyeDropper().open();hex.value=result.sRGBHex.toUpperCase();update(hex.value);}catch(e){if(e.name!=='AbortError')toast('取色失败，请重试或输入 HEX。');}return;}
        if(!v.image){toast('请先上传图片。');return;}picking=c.id;$('dropzone').classList.add('picking');$('image-hint').hidden=false;$('image-hint').textContent='点击图片取色，Esc 取消。';
      };
      const remove=el('button');remove.type='button';remove.innerHTML=icon('close');remove.title='删除颜色';remove.setAttribute('aria-label',`删除第 ${i+1} 个颜色`);remove.onclick=()=>{v.colors=v.colors.filter(item=>item.id!==c.id);changed();drawColors();};
      row.append(swatch,name,code,hex,pick,remove,error);
      const item = el('div', 'color-item');
      const sizesButton = el('button', 'text-button size-open');
      sizesButton.innerHTML = icon('chevronDown');
      sizesButton.type = 'button';
      sizesButton.dataset.colorId = c.id;
      function labelSizeButton() {
        sizesButton.title = colorName(c, i) + ' · ' + (canEdit ? '配置尺码' : '查看尺码');
        sizesButton.setAttribute('aria-label', sizesButton.title);
      }
      labelSizeButton();
      const panel = el('div', 'color-sizes size-section');
      panel.id = 'ct-color-sizes-' + c.id;
      panel.hidden = true;
      sizesButton.setAttribute('aria-controls', panel.id);
      sizesButton.setAttribute('aria-expanded', 'false');
      sizesButton.onclick = () => {
        panel.hidden = !panel.hidden;
        sizesButton.setAttribute('aria-expanded', String(!panel.hidden));
        if (panel.hidden) {
          openColorCharts.delete(c);
          panel.replaceChildren();
        } else {
          const render = () => showColorSizes(c, panel);
          openColorCharts.set(c, render);
          render();
        }
      };
      item.append(row, sizesButton, panel);
      container.append(item);
    });
    if(!v.colors.length)container.append(el('p','empty-list','暂无颜色'));drawPalette();
  }
  $('template-name').oninput=()=>{current().name=$('template-name').value;$('editor-title').textContent=current().name||'填写模板';changed();drawList();};
  $('template-description').oninput=()=>{current().description=$('template-description').value;changed();};
  $('style-code').oninput=()=>{active().styleCode=$('style-code').value;changed();drawStyleNavigation();drawList();};
  $('style-code').onblur=()=>{active().styleCode=$('style-code').value.trim().toUpperCase();$('style-code').value=active().styleCode;drawStyleNavigation();drawList();};
  $('variant-name').oninput=()=>{active().name=$('variant-name').value;changed();drawStyleNavigation();};$('search').oninput=drawList;
  const sizeFields = [
    ['name', '尺码名称', '如 M'],
    ['sizeCode', '尺码编码', '英数可沿用名称'],
    ['chestCm', '胸围 (cm)'],
    ['lengthCm', '衣长 (cm)'],
    ['shoulderCm', '肩宽 (cm)'],
    ['sleeveCm', '袖长 (cm)']
  ];

  function colorName(color, index) {
    return color.name.trim() || `颜色 ${index + 1}`;
  }

  function sizeIdentity(row) {
    const name = (row.name || '').trim();
    const code = (row.sizeCode || '').trim() || (/^[a-zA-Z0-9]{1,16}$/.test(name) ? name : '');
    return {name: name.toUpperCase(), code: code.toUpperCase()};
  }

  function validMeasurements(row) {
    return ['chestCm', 'lengthCm', 'shoulderCm', 'sleeveCm'].every(key => {
      if (row[key] == null || row[key] === '') return true;
      const cm = Number(row[key]);
      return Number.isFinite(cm) && cm > 0 && cm <= 999 && Number(cm.toFixed(2)) === cm;
    });
  }

  function sizeChart(rows) {
    const names = new Map(), codes = new Map();
    for (const row of rows) {
      const {name, code} = sizeIdentity(row);
      names.set(name, (names.get(name) || 0) + 1);
      codes.set(code, (codes.get(code) || 0) + 1);
    }
    const ready = [], drafts = [];
    for (const row of rows) {
      const {name, code} = sizeIdentity(row);
      if (name && /^[A-Z0-9]{1,16}$/.test(code) && names.get(name) === 1 && codes.get(code) === 1 && validMeasurements(row)) {
        ready.push(row);
      } else if (sizeFields.some(([key]) => String(row[key] ?? '').trim())) {
        drafts.push(row);
      }
    }
    return {ready, drafts};
  }

  function sameSizeChart(left, right) {
    return left.length === right.length && left.every((row, index) => {
      const other = right[index];
      return row.name.trim() === other.name.trim()
        && sizeIdentity(row).code === sizeIdentity(other).code
        && sizeFields.slice(2).every(([key]) => Number(row[key] || 0) === Number(other[key] || 0));
    });
  }

  function clearClosedSizeDialog() {
    if (sizeDialog.open) return;
    sizeSession = null;
    $('size-save').onclick = null;
    $('size-save').hidden = true;
    $('size-save').textContent = '保存';
    $('size-content').replaceChildren();
    $('size-content').hidden = false;
    $('size-review').hidden = true;
    $('size-overwrites').replaceChildren();
    $('size-additions').replaceChildren();
    $('size-back').onclick = null;
    $('size-confirm').onclick = null;
    $('size-title').textContent = '';
    $('size-feedback').hidden = true;
    $('size-feedback').textContent = '';
  }
  function closeSizeDialog() {
    if (sizeDialog.open) sizeDialog.close();
    clearClosedSizeDialog();
  }
  sizeDialog.onclose = clearClosedSizeDialog;
  $('size-close').onclick = () => { if (!sizeSession?.saving) closeSizeDialog(); };
  sizeDialog.oncancel = event => {
    event.preventDefault();
    if (sizeSession?.saving) return;
    if (!$('size-review').hidden) $('size-back').click();
    else closeSizeDialog();
  };

  function sizeSummary(sizes) {
    const named = sizeChart(sizes).ready;
    const codes = named.slice(0, 6).map(row => row.sizeCode?.trim() || row.name.trim());
    const parts = [`尺码（${named.length}）`];
    if (named.length) parts.push(codes.join('、') + (named.length > codes.length ? '…' : ''));
    if (sizes.length > named.length) parts.push(`${sizes.length - named.length} 行待填写`);
    return parts.join(' · ');
  }
  function showColorSizes(color, panel) {
    const summary = el('p', 'size-summary');
    const add = el('button', 'text-button', '添加尺码');
    const rows = el('div', 'size-rows');
    add.type = 'button';
    add.hidden = !canEdit;
    function updateSummary() { summary.textContent = sizeSummary(color.sizes); }
    function edited() { changed(); updateSummary(); }
    function render() {
      updateSummary();
      drawSizes(color.sizes, rows, add, render, edited);
    }
    add.onclick = () => appendSize(color.sizes, rows, render, edited);
    panel.replaceChildren(summary, add, rows);
    render();
  }

  function openMasterSizes() {
    if (busy || !ready || sizeDialog.open) return;
    const template = current();
    const style = active();
    const original = style.styleMasterSizes;
    const draftSizes = original.map(row => ({...row}));
    const session = {saving: false};
    sizeSession = session;
    const save = $('size-save');
    save.hidden = !canEdit;
    const content = $('size-content');
    $('size-title').textContent = '全局尺码';
    const sizeCount = el('p', 'size-summary');
    const toolbar = el('div', 'size-toolbar');
    const add = el('button', 'text-button', '添加尺码');
    add.type = 'button';
    add.hidden = !canEdit;
    const rows = el('div', 'size-rows');
    const picker = el('details', 'size-copy');
    const choices = el('div', 'size-choices');
    const note = el('p', 'listing-note');
    picker.append(el('summary', '', '应用到颜色'), choices, note);

    function checkbox(value, caption) {
      const label = el('label');
      const input = el('input');
      input.type = 'checkbox';
      input.value = value;
      label.append(input, caption);
      choices.append(label);
      return input;
    }

    const allColors = checkbox('all', '所有颜色');
    const targets = new Map();
    style.colors.forEach((other, position) => {
      targets.set(other, checkbox(other.id, colorName(other, position)));
    });
    // Reuse assigned IDs when the server saved the previous request but its response was lost.
    const copyIds = new Map();
    const selectedColors = () => [...targets.keys()].filter(item => targets.get(item).checked);
    const updateCopy = () => {
      const wasHidden = picker.hidden;
      picker.hidden = !canEdit || !targets.size || !sizeChart(draftSizes).ready.length;
      if (wasHidden && !picker.hidden) picker.open = true;
      if (picker.hidden) {
        picker.open = false;
        for (const input of targets.values()) input.checked = false;
      }
      const selected = selectedColors();
      allColors.checked = selected.length > 0 && selected.length === targets.size;
      allColors.indeterminate = selected.length > 0 && !allColors.checked;
      if (!session.saving) save.textContent = selected.length ? '应用' : '保存';
      note.textContent = '所选颜色未填完的尺码会保留。';
      note.hidden = !selected.some(item => sizeChart(item.sizes).drafts.length);
    };
    choices.onchange = event => {
      if (event.target === allColors) {
        for (const input of targets.values()) input.checked = allColors.checked;
      }
      updateCopy();
    };
    picker.ontoggle = updateCopy;
    const review = $('size-review');
    const confirm = $('size-confirm');
    function editSizes() {
      review.hidden = true;
      content.hidden = false;
      save.hidden = !canEdit;
      confirm.onclick = null;
      updateCopy();
    }
    $('size-back').onclick = () => {
      if (session.saving) return;
      editSizes();
      save.focus();
    };
    function buildChanges() {
      const changes = new Map(), overwrites = [], additions = [];
      const sourceChanged = JSON.stringify(draftSizes) !== JSON.stringify(original);
      const masterChange = sourceChanged ? {style, sizes: draftSizes} : null;
      const source = sizeChart(draftSizes).ready;
      for (const target of selectedColors()) {
        const {ready, drafts} = sizeChart(target.sizes);
        if (sameSizeChart(ready, source)) continue;
        if (!copyIds.has(target)) copyIds.set(target, new Map());
        const ids = copyIds.get(target);
        const copies = source.map(row => {
          if (!ids.has(row.id)) ids.set(row.id, uid());
          return {...row, id: ids.get(row.id)};
        });
        const next = [...copies, ...drafts];
        if (next.length > 30) {
          toast('复制后将超过 30 个尺码，请先处理未填完的尺码');
          return;
        }
        if (sizeChart(next).ready.length !== source.length) {
          toast('目标颜色的草稿中有同名或同编码尺码，请先处理');
          return;
        }
        changes.set(target, next);
        (ready.length ? overwrites : additions).push(targets.get(target).parentElement.textContent);
      }
      return {changes, masterChange, overwrites, additions};
    }
    async function persist(plan) {
      if (session.saving || sizeSession !== session) return;
      session.saving = true;
      (review.hidden ? save : confirm).textContent = '保存中…';
      lockControls();
      try {
        await saveTemplate(template, plan.changes, plan.masterChange);
        if (sizeSession === session) closeSizeDialog();
      } catch (error) {
        if (sizeSession === session && error.name !== 'AbortError') {
          editSizes();
          toast(error.message);
        }
      } finally {
        if (sizeSession === session) {
          session.saving = false;
          updateCopy();
          lockControls();
        }
      }
    }
    save.onclick = () => {
      if (!canEdit || busy || session.saving || sizeSession !== session || !review.hidden) return;
      const plan = buildChanges();
      if (!plan) return;
      if (!plan.overwrites.length && !plan.additions.length) return persist(plan);
      for (const [list, names] of [[$('size-overwrites'), plan.overwrites], [$('size-additions'), plan.additions]]) {
        list.parentElement.hidden = !names.length;
        list.replaceChildren(...names.map(name => el('li', '', name)));
      }
      confirm.textContent = plan.overwrites.length ? '确认覆盖' : '确认应用';
      confirm.onclick = () => persist(plan);
      content.hidden = true;
      save.hidden = true;
      review.hidden = false;
      $('size-back').focus();
    };
    add.onclick = () => appendSize(draftSizes, rows, render, update);
    const update = () => {
      sizeCount.textContent = sizeSummary(draftSizes);
      updateCopy();
    };
    const render = () => {
      update();
      drawSizes(draftSizes, rows, add, render, update);
    };
    picker.open = true;
    toolbar.append(add, picker);
    content.replaceChildren(sizeCount, toolbar, rows);
    render();
    bulkSizes.focus({preventScroll: true});
    sizeDialog.showModal();
  }

  function appendSize(sizes, rows, render, edited) {
    if (!canEdit || busy) return;
    if (sizes.length >= 30) { toast('每组尺码最多配置 30 个'); return; }
    sizes.push({id: uid(), name: '', sizeCode: ''});
    edited();
    render();
    rows.lastElementChild.querySelector('input').focus();
  }
  function drawSizes(sizes, container, add, render, edited) {
    container.replaceChildren();
    if (!sizes.length && !canEdit) {
      container.append(el('p', 'empty-list', '暂无尺码'));
      return;
    }
    // The first input row of an empty color is display-only until the user enters a value.
    const visibleRows = sizes.length ? sizes : [{name: '', sizeCode: ''}];
    visibleRows.forEach((size, index) => {
      const row = el('div', 'size-row');
      if (!sizes.length) row.dataset.placeholder = 'true';
      for (const [key, title, placeholder] of sizeFields) {
        const label = el('label', '', title);
        const input = el('input');
        input.value = size[key] ?? '';
        if (placeholder) {
          input.placeholder = placeholder;
          input.maxLength = key === 'name' ? 24 : 16;
          if (key === 'sizeCode') {
            input.spellcheck = false;
            input.onblur = () => {
              const code = input.value.trim().toUpperCase();
              if (code !== input.value) { input.value = size[key] = code; edited(); }
            };
          }
        } else {
          input.type = 'number';
          input.inputMode = 'decimal';
          input.min = '0.01';
          input.max = '999';
          input.step = '0.01';
        }
        input.oninput = () => {
          if (row.hasAttribute('data-placeholder')) {
            if (!input.value.trim()) return;
            size.id = uid();
            sizes.push(size);
            delete row.dataset.placeholder;
            row.append(remove);
          }
          size[key] = placeholder ? input.value : input.value === '' ? null : input.valueAsNumber;
          edited();
        };
        label.append(input);
        row.append(label);
      }
      const remove = el('button');
      remove.type = 'button';
      remove.innerHTML = icon('close');
      remove.title = '删除尺码';
      remove.hidden = !canEdit;
      remove.setAttribute('aria-label', `删除第 ${index + 1} 个尺码`);
      remove.onclick = () => {
        sizes.splice(index, 1);
        edited();
        render();
        (container.children[index]?.querySelector('input') || add).focus();
      };
      if (!row.hasAttribute('data-placeholder')) row.append(remove);
      container.append(row);
    });
    lockControls();
  }

  function profileField(title, input) {
    const label = el('label', 'listing-field', title);
    label.append(input);
    return label;
  }

  function drawFixedAttributes() {
    const template = current();
    const values = template.fixedAttributes || {};
    const profiles = template.variants[0].listingProfiles || [];
    const legacyMaterials = new Set(profiles.map(profile => (profile.material || '').trim()));
    const fields = fixedAttributeFields.map(([key, title]) => {
      const input = el('input');
      input.id = 'ct-attribute-' + key;
      input.maxLength = 128;
      input.value = values[key] || '';
      input.disabled = busy || !canEdit;
      const field = profileField(title, input);
      if (key === 'material' && !Object.hasOwn(values, key)) {
        if (legacyMaterials.size === 1) input.value = [...legacyMaterials][0];
        if (legacyMaterials.size > 1) {
          const note = el('span', 'listing-note', '原站点材质不同，填写后统一应用。');
          note.id = 'ct-material-note';
          input.setAttribute('aria-describedby', note.id);
          field.append(note);
        }
      }
      input.oninput = () => {
        (template.fixedAttributes ||= {})[key] = input.value.trim();
        if (key === 'material') {
          field.querySelector('.ct-listing-note')?.remove();
          input.removeAttribute('aria-describedby');
          // Keep the editor in sync when a later blank value explicitly clears the shared material.
          for (const profile of profiles) profile.material = '';
        }
        changed();
      };
      return field;
    });
    $('fixed-attributes').replaceChildren(...fields);
  }

  function inputFor(profile, key, options = {}) {
    const input = el('input');
    Object.assign(input, options);
    input.value = profile[key] ?? '';
    input.oninput = () => {
      profile[key] = input.type === 'number' ? (input.value === '' ? null : input.valueAsNumber) : input.value.trim();
      changed();
    };
    return input;
  }

  function profileSelect(values, selected) {
    const select = el('select');
    for (const [key, label] of Object.entries(values)) select.add(new Option(label, key));
    select.value = selected;
    return select;
  }

  function selectListingPlatform(platform) {
    for (const tab of listingTabs) {
      const target = tab.dataset.ctListingPlatform;
      const selected = target === platform;
      tab.setAttribute('aria-selected', String(selected));
      tab.tabIndex = selected ? 0 : -1;
      listingPanels.get(target).hidden = !selected;
    }
  }

  listingTabs.forEach((tab, index) => {
    tab.onclick = () => {
      const target = tab.dataset.ctListingPlatform;
      if (window.ProductListingTemplates?.selectInlinePlatform?.(target) !== false) selectListingPlatform(target);
    };
    tab.onkeydown = event => {
      const last = listingTabs.length - 1;
      const destinations = {ArrowLeft: (index + last) % listingTabs.length, ArrowRight: (index + 1) % listingTabs.length, Home: 0, End: last};
      const next = listingTabs[destinations[event.key]];
      if (!next) return;
      event.preventDefault();
      next.click();
      next.focus();
    };
  });

  function drawListingProfiles() {
    const profiles = current().variants[0].listingProfiles ||= [];
    for (const [platform, container] of listingPanels) {
      const configured = profiles.filter(profile => profile.platform === platform);
      const selected = selectedListingSites.get(platform);
      const profile = configured.includes(selected) ? selected : configured[0];
      const legacy = configured.length > 1;
      const sites = legacy ? Object.fromEntries(configured.map(item => [item.region, markets[item.region]])) : markets;
      const region = profileSelect(profile ? sites : {'':'选择站点', ...sites}, profile?.region || '');
      region.className = 'ct-listing-region';
      if (legacy) region.dataset.ctListingSiteNavigation = '';
      const regionField = profileField(legacy ? '已配置站点' : '站点', region);
      const grid = el('div', 'listing-grid');
      container.replaceChildren();
      if (!profile) {
        region.options[0].disabled = true;
        region.onchange = () => {
          if (!region.value) return;
          profiles.push({platform, region:region.value, attributes:[]});
          changed();
          drawListingProfiles();
          container.querySelector('.ct-listing-grid input').focus();
        };
        grid.append(regionField);
        container.append(grid);
        continue;
      }
      const panel = el('div', 'listing-profile');
      const heading = el('h4', 'listing-profile-title', markets[profile.region]);
      const priceLabel = profileField('售价 · ' + currencies[profile.region],
        inputFor(profile, 'price', {type:'number', min:'0.01', step:'0.01', inputMode:'decimal'}));
      const category = inputFor(profile, 'categoryId', {maxLength:19, inputMode:'numeric'});
      const categories = el('select');
      categories.hidden = true;
      categories.setAttribute('aria-label', '选择官方类目');
      const loadCategories = el('button', 'text-button', '读取官方类目');
      loadCategories.type = 'button';
      const notice = el('p', 'listing-note');
      notice.setAttribute('role', 'status');
      notice.hidden = true;
      function setNotice(text) { notice.textContent = text; notice.hidden = !text; }
      region.onchange = () => {
        if (legacy) {
          selectedListingSites.set(platform, configured.find(item => item.region === region.value));
          drawListingProfiles();
          container.querySelector('.ct-listing-region').focus();
          return;
        }
        profile.region = region.value;
        heading.textContent = markets[profile.region];
        priceLabel.firstChild.textContent = '售价 · ' + currencies[profile.region];
        categories.hidden = true;
        setNotice('请核对该站点的售价、类目和品牌。');
        changed();
      };
      categories.onchange = () => {
        if (categories.value) { category.value = profile.categoryId = categories.value; changed(); }
      };
      loadCategories.onclick = async () => {
        const savedTarget = profile.platform + ':' + profile.region;
        const currentTarget = () => panel.isConnected && savedTarget === profile.platform + ':' + profile.region;
        loadCategories.dataset.loading = 'true';
        lockControls();
        setNotice('正在读取官方类目…');
        try {
          await loadMarketplaceShops({silent:true});
          if (!currentTarget()) return;
          const shop = crossPlatformPublishShops().find(shop => normalizedMarketplacePlatform(shop.platform) === profile.platform
            && String(shop.region || '').toUpperCase() === profile.region);
          if (!shop) throw Error('当前站点没有已授权店铺。可填写官方类目编号。');
          const options = await request(`/api/v1/shops/${encodeURIComponent(shop.id)}/publish-options`);
          if (!currentTarget()) return;
          const rows = profile.platform === 'SHOPEE' ? options.categories?.category_list : options.categories?.categories;
          const leaves = destinationCategoryLeaves(rows || [], profile.platform);
          categories.replaceChildren(new Option('选择官方类目', ''));
          for (const leaf of leaves) categories.add(new Option(leaf.label, leaf.id));
          if (!leaves.length) throw Error('该店铺没有返回可选类目。');
          categories.value = leaves.some(leaf => leaf.id === profile.categoryId) ? profile.categoryId : '';
          categories.hidden = false;
          setNotice('');
        } catch(error) { if (currentTarget()) setNotice(error.message); }
        finally { delete loadCategories.dataset.loading; lockControls(); }
      };
      const title = profileField('商品标题', inputFor(profile, 'title', {maxLength:255, placeholder:'留空时由 AI 生成'}));
      const categoryRow = el('div', 'listing-category');
      categoryRow.append(profileField('官方类目编号', category), loadCategories, categories, notice);
      grid.append(regionField, title, priceLabel,
        profileField('每个 SKU 的库存', inputFor(profile, 'stock', {type:'number', min:'0', max:'99999', step:'1'})),
        categoryRow, profileField('品牌编号（留空为无品牌）', inputFor(profile, 'brandId', {maxLength:19, inputMode:'numeric'})),
        profileField('品牌名称', inputFor(profile, 'brandName', {maxLength:128})));
      panel.append(heading, grid);
      container.append(panel);
    }
    drawFixedAttributes();
    lockControls();
  }

  $('add-color').onclick=()=>{if(!canEdit||busy)return;if(active().colors.length>=30){toast('每个款式最多 30 个颜色');return;}active().colors.push(color('',''));changed();drawColors();[...$('colors').querySelectorAll('input[placeholder="颜色名称"]')].at(-1)?.focus();};
  $('choose-image').onclick=$('replace-image').onclick=()=>$('image-input').click();
  async function upload(files){
    if(!canEdit||busy)return;
    if(files.length!==1){toast('每个款式只能上传一张图片');return;}
    const file=files[0];
    if(!['image/png','image/jpeg','image/webp'].includes(file.type)||file.size>8*1024*1024){toast('仅支持 8 MiB 以内的 PNG、JPG、WebP');return;}
    const ticket=generation, original=active();
    setBusy(true);$('save-state').textContent='上传中…';
    try{
      const image=await transport.upload(file);
      original.image=image.imageUrl;original.imageId=image.id;original.filename=image.filename;original.sample=false;
      changed();toast('已上传');
    }catch(error){if(ticket===generation&&error.name!=='AbortError')toast(error.message);}
    finally{if(ticket!==generation)return;drawEditor();drawList();if(!edits.get(selected)?.timer&&!edits.get(selected)?.pending)saveStatus(current(),settledStatus(current()));setBusy(false);}
  }
  $('image-input').onchange=async(e)=>{await upload(e.target.files);e.target.value='';};
  ['dragenter','dragover'].forEach(type=>$('dropzone').addEventListener(type,e=>{e.preventDefault();$('dropzone').classList.add('dragging');}));
  $('dropzone').ondragleave=()=>$('dropzone').classList.remove('dragging');$('dropzone').ondrop=e=>{e.preventDefault();$('dropzone').classList.remove('dragging');upload(e.dataTransfer.files);};
  $('product-image').onclick=(e)=>{if(!picking)return;const img=e.currentTarget,rect=img.getBoundingClientRect(),scale=Math.min(rect.width/img.naturalWidth,rect.height/img.naturalHeight),w=img.naturalWidth*scale,h=img.naturalHeight*scale,x=(e.clientX-rect.left-(rect.width-w)/2)/scale,y=(e.clientY-rect.top-(rect.height-h)/2)/scale;
    if(x<0||y<0||x>=img.naturalWidth||y>=img.naturalHeight)return;
    try{const canvas=document.createElement('canvas');canvas.width=img.naturalWidth;canvas.height=img.naturalHeight;const ctx=canvas.getContext('2d');ctx.drawImage(img,0,0);const pixel=ctx.getImageData(Math.floor(x),Math.floor(y),1,1).data;const c=active().colors.find(c=>c.id===picking);if(c)c.hex='#'+Array.from(pixel).slice(0,3).map(n=>n.toString(16).padStart(2,'0')).join('').toUpperCase();changed();drawVariant();}catch{toast('无法读取此图片的颜色，请使用 HEX 输入。');}
  };
  document.addEventListener('keydown',e=>{if(e.key==='Escape'&&picking)drawVariant();});
  function complete(template) {
    const styles = template.variants;
    if (!template.name.trim() || !styles.length) return false;
    const keys = field => new Set(styles.map(v => (v[field] || '').trim().toUpperCase()));
    return keys('name').size === styles.length && keys('styleCode').size === styles.length && styles.every(completeStyle);
  }
  function completeStyle(v) {
    if (!v.name.trim() || !v.imageId || !v.colors.length
        || sizeChart(v.styleMasterSizes).ready.length !== v.styleMasterSizes.length
        || !/^[A-Z][0-9]{2}$/i.test((v.styleCode || '').trim())) return false;
    const codes = new Set();
    for (const c of v.colors) {
      const code = (c.colorCode || '').trim().toUpperCase();
      if (!c.name.trim() || !normalize(c.hex) || !/^[A-Z0-9]{1,16}$/.test(code) || codes.has(code)) return false;
      codes.add(code);
    }
    for (const color of v.colors) {
      if (sizeChart(color.sizes).ready.length !== color.sizes.length) return false;
    }
    return true;
  }
  async function saveTemplate(template, sizeChanges, masterChange) {
    if (!canEdit || !ready || !templates.includes(template)) throw new Error('当前款式不可保存');
    const state = editState(template);
    clearTimeout(state.timer);
    state.timer = null;
    if (state.pending) {
      await state.pending;
      return saveTemplate(template, sizeChanges, masterChange);
    }
    if (template.version && state.revision === state.saved && !sizeChanges?.size && !masterChange) return;
    const ticket = generation, revision = state.revision;
    saveStatus(template, '保存中…');
    // Write the modal draft with the latest page edits. Publish its sizes locally only on success.
    const snapshot = sizeChanges?.size || masterChange ? {
      ...template,
      variants: template.variants.map(style => ({
        ...style,
        styleMasterSizes: masterChange?.style === style ? masterChange.sizes : style.styleMasterSizes,
        colors: style.colors.map(color => sizeChanges.has(color) ? {...color, sizes: sizeChanges.get(color)} : color)
      }))
    } : template;
    const pending = transport.save(snapshot, !complete(snapshot));
    state.pending = pending;
    lockControls();
    try {
      const saved = await pending;
      if (sizeChanges) for (const [color, sizes] of sizeChanges) {
        color.sizes = sizes;
        openColorCharts.get(color)?.();
      }
      if (masterChange) masterChange.style.styleMasterSizes = masterChange.sizes;
      template.savedStyleIds = saved.variants.map(style => style.id);
      template.version = saved.version;
      template.draft = saved.draft;
      state.saved = revision;
      if (!templates.some(item => !item.version)) templates.unshift(newTemplate());
      if (selected === template.id && revision === state.revision) saveStatus(template, settledStatus(template));
      drawList();
    } catch (error) {
      if (ticket === generation) {
        const pageAlreadySaved = sizeChanges && template.version && state.revision === state.saved;
        saveStatus(template, pageAlreadySaved ? settledStatus(template) : '保存失败，请重试');
        if (!sizeChanges && error.name !== 'AbortError') toast(error.message);
      }
      throw error;
    } finally {
      state.pending = null;
      if (ticket === generation) lockControls();
    }
  }
  $('save').onclick = () => void saveTemplate(current()).catch(() => {});
  async function loadMore(){
    const page=await transport.list(loaded);total=page.total;loaded+=page.items.length;
    for (const item of page.items) {
      if (templates.some(template => template.id === item.id)) continue;
      item.masterSizes ??= [];
      item.savedStyleIds = item.variants.map(style => style.id);
      for (const style of item.variants) {
        style.styleMasterSizes ??= item.masterSizes.map(row => ({...row}));
        for (const color of style.colors) color.sizes ??= (style.sizes || []).map(size => ({...size}));
      }
      templates.push(item);
    }
    $('load-more-templates').hidden=loaded>=total;drawList();
  }
  $('load-more-templates').onclick=async()=>{const ticket=generation;setBusy(true);try{await loadMore();}catch(error){if(ticket===generation&&error.name!=='AbortError')toast(error.message);}finally{if(ticket===generation)setBusy(false);}};
  window.addEventListener('beforeunload', e => {
    if ([...edits.values()].some(state => state.saved !== state.revision)) {
      e.preventDefault(); e.returnValue = '';
    }
  });
  function reset(){
    generation++;controllers.forEach(controller=>controller.abort());controllers.clear();
    organization=null;entering=false;edits.forEach(state=>clearTimeout(state.timer));edits.clear();busy=false;ready=false;canEdit=false;loaded=0;total=0;
    clearTimeout(toastTimer);$('toast').hidden=true;$('image-input').value='';$('search').value='';
    window.ProductListingTemplates?.unmountInline();templates=[newTemplate()];selected=templates[0].id;
    selectedListingSites.clear();
    selectedStyles.clear();
    selectListingPlatform('SHOPEE');
    $('load-more-templates').hidden=true;drawEditor();drawList();lockControls();$('save-state').textContent='';
  }
  async function enter(){
    const org=currentUser?.organizationId;
    if(!org)return;
    if(organization&&organization!==org)reset();
    if (entering) return;
    if (ready && organization === org) {
      mountSettings();
      return;
    }
    organization=org;entering=true;const ticket=generation;
    setBusy(true);$('save-state').textContent='读取中…';
    try{
      canEdit=hasAnyPermission('product:edit');await loadMore();
      if(ticket!==generation)return;
      ready = true;
      selected = templates.find(template => template.version)?.id || selected;
      drawEditor(); drawList(); saveStatus(current(), settledStatus(current()));
      if (!root.hidden) mountSettings();
    }catch(error){if(ticket===generation&&error.name!=='AbortError'){$('save-state').textContent=error.message;toast(error.message);}}
    finally{if(ticket===generation){entering=false;setBusy(false);}}
  }
  window.addEventListener('heyi:commerce-section-entered', event => {
    if (event.detail.route === 'product-capture-templates') void enter();
    else {
      closeSizeDialog();
      window.ProductListingTemplates?.unmountInline();
    }
  });
  window.addEventListener('heyi:company-reset',reset);
  drawEditor();drawList();lockControls();
  if(!root.hidden&&currentUser?.organizationId)void enter();
})();
