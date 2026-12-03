(() => {
  'use strict';
  const root = document.querySelector('#print-capture-workspace');
  if (!root) return;
  const get = name => root.querySelector(`#pc-${name}`);
  const route = 'product-print-capture';
  const endpoint = '/api/v1/product-print-capture';
  const canvas = get('canvas');
  const printBox = get('print-box');
  const uploadDialog = get('upload-dialog');
  let drag = null;
  let preparation = null;
  const positionDefaults = {size: 26, x: 50, y: 43};
  const attempts = new Map();
  const selectedIds = new Set();
  const results = new Map();
  const failures = new Map();
  const rejectionSuffix = '；同一请求不会自动重试生图';
  const requests = new Set();
  let revision = 0;
  let imageRevision = 0;
  let capture = null;
  let activeResult = null;
  let printRevision = 0;
  let templatesLoading = false;
  let historyReady = false;
  let print = null;
  let base = null;
  let templates = [];
  let activeVariant = null;
  const selectedVariants = new Set();
  const placements = new Map();
  let busy = false;
  let handoffId = null;
  let recent = [];
  let loadingRecent = false;

  function status(name, message = '', error = false) {
    const element = get(name);
    element.textContent = message;
    element.hidden = !message;
    element.toggleAttribute('data-error', error);
  }

  const blocksExtraction = result => result.status !== 'PREPARED';
  const awaitingResult = result => ['SUBMITTING', 'UNKNOWN'].includes(result.status);
  const completedSource = id => [...results.values()].some(result => result.imageId === id && blocksExtraction(result));
  const selectable = id => !completedSource(id) && !failures.get(id)?.uncertain && failures.get(id)?.status !== 'REJECTED';

  function updateActions() {
    const count = [...selectedIds].filter(selectable).length;
    get('source-images').querySelectorAll('input').forEach(input => {
      const saved = [...results.values()].find(result => result.imageId === input.value && result.imageUrl);
      input.disabled = !saved && (busy || !historyReady || !selectable(input.value));
      input.checked = selectedIds.has(input.value) || Boolean(saved && saved.id === activeResult);
      input.closest('label').toggleAttribute('data-extracted', Boolean(saved));
    });
    get('source-images').querySelectorAll('button').forEach(button => { button.disabled = busy || Boolean(preparation); });
    get('recent').querySelectorAll('button').forEach(button => { button.disabled = busy; });
    get('upload').disabled = get('upload-files').disabled = busy || Boolean(preparation);
    get('upload-close').disabled = busy;
    get('produce').disabled = busy || Boolean(preparation) || templatesLoading
      || !selectedVariants.size || !base || !print || canvas.hidden || canvas.dataset.preview !== 'composition';
    get('style').disabled = !templates.length || templatesLoading || Boolean(preparation);
    get('variant-choices').disabled = templatesLoading || Boolean(preparation);
    get('preview-variant').disabled = templatesLoading || Boolean(preparation) || !selectedVariants.size;
    for (const name of [...Object.keys(positionDefaults), 'reset-position']) get(name).disabled = Boolean(preparation);
    get('refresh-results').disabled = busy || !capture;
    get('confirm-model').disabled = busy || !count || !historyReady;
    get('extract').disabled = busy || !count || !historyReady || !get('confirm-model').checked;
    get('extract').textContent = count ? `提取 ${count} 张` : '提取印花';
  }

  async function request(path, options = {}) {
    const controller = new AbortController();
    requests.add(controller);
    try {
      const result = await api(path, {...options, signal: controller.signal});
      if (!result?.success || !result.data) throw new Error(result?.message || '服务返回的数据不完整，请重试');
      return result.data;
    } finally {
      requests.delete(controller);
    }
  }

  function imageUrl(value, sameOrigin = false) {
    if (typeof value !== 'string' || !value) return '';
    try {
      const url = new URL(value, location.origin);
      if (url.origin === location.origin) return url.href;
      if (!sameOrigin && url.protocol === 'https:' && !url.username && !url.password) return url.href;
    } catch { /* A malformed URL cannot be displayed. */ }
    return '';
  }

  async function loadImage(value) {
    const src = imageUrl(value, true);
    if (!src) throw new Error('图片地址无效');
    const image = new Image();
    image.src = src;
    await image.decode();
    return image;
  }

  function setCaptureExpanded(expanded) {
    const toggle = get('recent-toggle');
    const current = get('current-capture');
    const panel = get('capture-panel');
    if (!expanded && panel.contains(document.activeElement)) toggle.focus({preventScroll: true});
    panel.hidden = !expanded;
    toggle.setAttribute('aria-expanded', String(expanded));
    current.setAttribute('aria-expanded', String(expanded));
    current.title = expanded ? '收起商品详情' : '展开商品详情';
  }

  function renderCurrentCapture() {
    const summary = recent.find(item => item.id === capture?.captureId);
    const platform = get('current-capture-platform');
    get('current-capture-title').textContent = capture ? capture.title || '已采集商品' : '';
    platform.textContent = summary ? sourceLabel(summary.sourcePlatform) : '';
    platform.hidden = !summary;
    get('current-capture').hidden = !capture;
  }

  function sourceLabel(platform) {
    return platform === 'UPLOAD' ? '上传' : platform === 'SHOPEE' ? 'Shopee' : 'TikTok Shop';
  }

  function renderRecent() {
    const query = get('search').value.trim().toLowerCase();
    const matches = item => (item.title || '').toLowerCase().includes(query);
    const rows = recent.filter(item => item.id !== capture?.captureId && matches(item));
    renderCurrentCapture();
    const list = get('recent');
    list.replaceChildren();
    for (const item of rows) {
      const row = document.createElement('button');
      row.type = 'button';
      row.className = 'quiet-button pc-recent-row';
      const title = document.createElement('span');
      title.textContent = item.title;
      const platform = document.createElement('small');
      platform.textContent = sourceLabel(item.sourcePlatform);
      row.append(title, platform);
      row.addEventListener('click', () => {
        handoffId = item.id;
        window.history.replaceState(null, '', `#${route}?capture=${encodeURIComponent(item.id)}`);
        void readSource(item.id);
      });
      list.append(row);
    }
    updateActions();
    status('recent-status', rows.length || (capture && matches(capture)) ? '' :
      query ? '没有匹配的商品' : '从商品页点击 v2.0 插件采集');
  }

  async function loadRecent() {
    if (loadingRecent) return;
    const run = revision;
    loadingRecent = true;
    get('refresh-recent').disabled = true;
    get('recent').setAttribute('aria-busy', 'true');
    status('recent-status', '正在读取…');
    try {
      const response = await request(endpoint);
      if (run !== revision) return;
      recent = Array.isArray(response) ? response : [];
      get('recent-count').textContent = String(recent.length);
      renderRecent();
    } catch (error) {
      if (run === revision) status('recent-status', error.message, true);
    } finally {
      if (run === revision) {
        loadingRecent = false;
        get('refresh-recent').disabled = false;
        get('recent').setAttribute('aria-busy', 'false');
      }
    }
  }

  function setArrange(open) {
    get('placement').hidden = !open;
    get('arrange').setAttribute('aria-expanded', String(open));
  }

  function resetComposition() {
    setArrange(false);
    get('arrange').disabled = true;
    get('monitor-layout').textContent = '待套版';
    get('download').disabled = true;
    get('produce').disabled = true;
    get('adjust-hint').hidden = printBox.hidden = true;
    drag = null;
    status('production-status');
  }

  function clearPreview(message) {
    canvas.hidden = true;
    canvas.width = 1;
    canvas.height = 1;
    delete canvas.dataset.preview;
    get('composition-heading').textContent = '套版预览';
    resetComposition();
    status('preview-state', message);
  }

  function showArtworkPreview() {
    if (!print) return;
    canvas.width = print.width;
    canvas.height = print.height;
    canvas.getContext('2d').drawImage(print.bitmap, print.left, print.top, print.width, print.height,
      0, 0, canvas.width, canvas.height);
    canvas.dataset.preview = 'artwork';
    canvas.setAttribute('aria-label', '已提取的透明印花');
    canvas.hidden = false;
    get('composition-heading').textContent = '印花预览';
    resetComposition();
    status('preview-state');
  }

  function clearSource() {
    imageRevision++;
    printRevision++;
    capture = activeResult = print = base = null;
    renderCurrentCapture();
    results.clear();
    failures.clear();
    selectedIds.clear();
    templates = [];
    activeVariant = null;
    selectedVariants.clear();
    placements.clear();
    get('variants').hidden = true;
    templatesLoading = historyReady = false;
    get('photo-count').textContent = '0';
    for (const name of ['source-images', 'style', 'results']) get(name).replaceChildren();
    for (const name of ['source-result', 'source-section', 'print-section', 'style-controls', 'template-link', 'result-section']) {
      get(name).hidden = true;
    }
    get('confirm-model').checked = false;
    get('monitor-print').textContent = '待选图';
    status('template-state');
    status('extract-status');
    status('results-status');
    clearPreview('提取印花后，选择款式预览。');
    updateActions();
  }

  function renderSource() {
    get('product-title').textContent = capture.title || '已采集商品';
    get('photo-count').textContent = String(capture.images.length);
    renderRecent();
    get('source-result').hidden = !capture.images.length;
    get('source-images').replaceChildren();
    capture.images.forEach((photo, index) => {
      const label = document.createElement('label');
      const input = document.createElement('input');
      input.type = 'checkbox';
      input.value = photo.id;
      input.setAttribute('aria-label', `商品图 ${index + 1}`);
      input.addEventListener('change', () => {
        const saved = [...results.values()].find(result => result.imageId === photo.id && result.imageUrl);
        if (saved) {
          void showResult(saved);
          return;
        }
        if (input.checked) selectedIds.add(photo.id);
        else selectedIds.delete(photo.id);
        get('confirm-model').checked = false;
        updateActions();
      });
      const surface = document.createElement('span');
      const image = document.createElement('img');
      image.src = photo.src;
      image.alt = '';
      image.referrerPolicy = 'no-referrer';
      surface.append(image);
      label.append(input, surface);
      const card = document.createElement('div');
      card.className = 'pc-source-image';
      const remove = document.createElement('button');
      remove.className = 'pc-delete-image';
      remove.type = 'button';
      remove.textContent = '删除';
      remove.setAttribute('aria-label', `删除商品图 ${index + 1}`);
      remove.addEventListener('click', () => void removeSourceImage(photo.id));
      card.append(label, remove);
      get('source-images').append(card);
    });
    get('print-section').hidden = false;
    updateActions();
  }

  async function removeSourceImage(imageId) {
    if (!capture || busy || preparation || !window.confirm('删除这张商品图？')) return;
    const source = capture;
    busy = true;
    updateActions();
    status('source-status', '正在删除…');
    try {
      const updated = await request(`${endpoint}/${encodeURIComponent(source.captureId)}/images/${encodeURIComponent(imageId)}`, {
        method: 'DELETE'
      });
      if (capture !== source) return;
      if (updated.captureId !== source.captureId || !Array.isArray(updated.images)) throw new Error('删除结果读取失败，请刷新记录。');
      source.images = sourceImages(updated);
      const remaining = new Set(source.images.map(photo => photo.id));
      for (const id of selectedIds) if (!remaining.has(id)) selectedIds.delete(id);
      get('confirm-model').checked = false;
      renderSource();
      status('source-status', source.images.length ? '已删除图片' : '此记录暂无商品图。');
    } catch (error) {
      if (capture === source) status('source-status', error.message || '删除失败，请重试。', true);
    } finally {
      if (capture === source) {
        busy = false;
        renderResults();
        updateActions();
        const focus = get('source-images').querySelector('button') || get('upload');
        focus.focus({preventScroll: true});
      }
    }
  }

  function sourceImages(data) {
    return (data.images || []).map(photo => ({...photo, src: imageUrl(photo.url)})).filter(photo => photo.id && photo.src);
  }

  function resultLabel(result) {
    const index = capture.images.findIndex(photo => photo.id === result.imageId);
    return index < 0 ? '已采集商品图' : `商品图 ${index + 1}`;
  }

  function renderResults() {
    const gallery = get('results');
    const focused = gallery.contains(document.activeElement) ? document.activeElement.dataset.result : null;
    gallery.replaceChildren();
    const pendingEntries = [...failures].filter(([imageId]) => !completedSource(imageId))
      .map(([imageId, failure]) => ({imageId, ...failure}));
    const entries = [...results.values()].filter(blocksExtraction).concat(pendingEntries);
    for (const result of entries) {
      const item = document.createElement('div');
      item.className = 'pc-result';
      const label = resultLabel(result);
      const url = imageUrl(result.imageUrl, true);
      if (url) {
        const control = document.createElement('button');
        control.type = 'button';
        control.className = 'quiet-button';
        control.dataset.result = result.id;
        control.setAttribute('aria-pressed', String(result.id === activeResult));
        const image = document.createElement('img');
        image.src = url;
        image.alt = '';
        control.append(image, document.createTextNode(label));
        control.onclick = () => void showResult(result);
        item.append(control);
        if (focused === result.id) queueMicrotask(() => control.isConnected && control.focus());
      } else {
        const title = document.createElement('strong');
        title.textContent = label;
        item.append(title);
      }
      if (['RESULT_RECEIVED','ARCHIVE_PENDING'].includes(result.status)) {
        const archive = document.createElement('button');
        archive.className = 'quiet-button';
        archive.type = 'button';
        archive.disabled = busy;
        archive.textContent = '重试归档';
        archive.onclick = () => void archiveResult(result);
        item.append(archive);
      }
      if (result.bananaRetry) {
        const retry = document.createElement('button');
        retry.className = 'quiet-button';
        retry.type = 'button';
        retry.disabled = busy;
        retry.textContent = '用 Banana 提取';
        retry.onclick = () => void retryWithBanana(result);
        item.append(retry);
      }
      const message = result.message || ({
        UNKNOWN: '结果待核查',
        SUBMITTING: '提取中',
        REJECTED: '提取已拒绝',
        ARCHIVE_PENDING: '待归档',
        RESULT_RECEIVED: '待归档',
        TRANSPARENCY_REJECTED: '未通过透明 PNG 检查',
        READY: url ? '' : '图片暂不可用'
      }[result.status]);
      if (message) {
        const note = document.createElement('small');
        note.textContent = message;
        item.append(note);
      }
      gallery.append(item);
    }
    if (!busy) {
      const available = entries.filter(result => result.imageUrl).length;
      get('monitor-print').textContent = available ? `可用 ${available} 张` : entries.length ? '查看结果' : '待提取';
    }
  }

  async function showResult(result) {
    if (!result?.imageUrl) return;
    const run = ++printRevision;
    activeResult = result.id;
    print = null;
    renderResults(); updateActions();
    clearPreview('正在读取印花…');
    try {
      const image = await loadImage(result.imageUrl);
      if (run !== printRevision) return;
      print = cropArtwork(image);
      if (base) showComposition();
      else showArtworkPreview();
      if (!templates.length) void loadTemplates();
    } catch (error) {
      if (run !== printRevision) return;
      print = null;
      status('preview-state', error.message || '印花读取失败，请重试。', true);
    }
  }

  async function refreshResults(recoverPending = false) {
    const source = capture;
    if (!source) return;
    get('result-section').hidden = false;
    status('results-status', '正在读取结果…');
    try {
      const url = `${endpoint}/${encodeURIComponent(source.captureId)}/results`;
      let data = await request(url);
      if (capture !== source) return;
      if (!Array.isArray(data)) throw new Error('提取结果读取不完整');
      const failedLookups = new Set();
      if (recoverPending) {
        const pending = data.filter(result => result.id && awaitingResult(result)).slice(0, 20);
        for (let offset = 0; offset < pending.length; offset += 4) {
          await Promise.all(pending.slice(offset, offset + 4).map(async result => {
            try {
              await request(`${endpoint}/results/${encodeURIComponent(result.id)}/archive`, {method: 'POST'});
            } catch {
              failedLookups.add(result.id);
            }
          }));
          if (capture !== source) return;
        }
        if (pending.length) {
          data = await request(url);
          if (capture !== source) return;
          if (!Array.isArray(data)) throw new Error('提取结果读取不完整');
        }
      }
      for (const result of data) {
        if (result.id && result.imageId) {
          const previous = results.get(result.id);
          results.set(result.id, {...result, imageUrl: result.imageUrl || (
            result.status === 'RESULT_RECEIVED' ? previous?.imageUrl : null)});
        }
        if (blocksExtraction(result)) selectedIds.delete(result.imageId);
      }
      historyReady = true;
      for (const [imageId, failure] of failures) {
        if (completedSource(imageId)) failures.delete(imageId);
        else if (failure.uncertain) failure.uncertain = false;
      }
      const recoveryUnavailable = data.some(result => failedLookups.has(result.id) && awaitingResult(result));
      status('results-status', recoveryUnavailable ? '部分原请求结果暂不可读取，稍后可刷新。' : '', recoveryUnavailable);
      renderResults();
      if (!activeResult) void showResult([...results.values()].find(result => result.imageUrl));
      get('result-section').hidden = !results.size && !failures.size;
    } catch (error) {
      if (capture !== source) return;
      historyReady = false;
      status('results-status', error.message || '提取历史读取失败，请刷新结果。', true);
    } finally {
      if (capture === source) updateActions();
    }
  }

  async function archiveResult(result) {
    if (busy) return;
    const source = capture;
    busy = true;
    updateActions(); renderResults();
    try {
      const data = await request(`${endpoint}/results/${encodeURIComponent(result.id)}/archive`, {method: 'POST'});
      if (capture !== source) return;
      results.set(result.id, {...data, imageId: result.imageId});
      status('results-status', data.status === 'READY' ? '已归档' : '印花待归档，稍后可重试。');
      if (data.imageUrl && (result.id === activeResult || !activeResult)) void showResult(data);
    } catch (error) {
      if (capture === source) {
        await refreshResults();
        if (capture === source) status('results-status', error.message, true);
      }
    } finally {
      if (capture === source) {
        busy = false;
        updateActions(); renderResults();
      }
    }
  }

  async function retryWithBanana(result) {
    if (busy || !capture || !result.bananaRetry || !window.confirm('确认调用 Nano Banana 2.1 提取这张图？本次按张计费。')) return;
    const source = capture;
    busy = true;
    renderResults(); updateActions();
    status('results-status', 'Banana 提取中…');
    try {
      const data = await request(`${endpoint}/results/${encodeURIComponent(result.id)}/banana`, {
        method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify({confirmed: true})
      });
      if (capture !== source) return;
      results.set(data.id, {...data, imageId: result.imageId});
      await refreshResults(true);
    } catch (error) {
      if (capture === source) {
        await refreshResults(true);
        if (capture === source) status('results-status', error.message, true);
      }
    } finally {
      if (capture === source) {
        busy = false;
        renderResults(); updateActions();
      }
    }
  }

  async function readSource(id) {
    if (busy) return;
    clearSource();
    const run = revision;
    busy = true;
    updateActions();
    get('source-section').hidden = false;
    status('source-status', '正在读取商品图…');
    try {
      const data = await request(`${endpoint}/${encodeURIComponent(id)}`);
      if (run !== revision) return;
      const images = sourceImages(data);
      capture = {...data, images};
      renderSource();
      status('source-status', images.length ? '' : '此记录暂无商品图。');
      await refreshResults();
    } catch (error) {
      if (run !== revision) return;
      const message = error.status === 404
        ? '找不到采集记录，请核对插件和网页的登录企业。'
        : error.message;
      status('source-status', message, true);
    } finally {
      if (run === revision) {
        busy = false;
        if (capture) renderResults();
        updateActions();
      }
    }
  }

  get('confirm-model').addEventListener('change', updateActions);
  get('refresh-results').addEventListener('click', async () => {
    if (busy || !capture) return;
    const source = capture;
    busy = true;
    renderResults(); updateActions();
    try { await refreshResults(true); }
    finally {
      if (source === capture) {
        busy = false;
        renderResults(); updateActions();
      }
    }
  });
  function extractionKey(imageId) {
    const entry = ['heyi:print-extraction', currentUser?.organizationId, currentUser?.userId,
      capture.captureId, imageId].join(':');
    if (attempts.has(entry)) return attempts.get(entry);
    let key;
    try { key = sessionStorage.getItem(entry); } catch { /* Storage may be disabled. */ }
    if (!key) {
      const stable = `v2-${capture.captureId}-${imageId}`;
      key = /^[A-Za-z0-9_-]{8,80}$/.test(stable) ? stable : crypto.randomUUID();
      try { sessionStorage.setItem(entry, key); } catch { /* The active page still remembers the key. */ }
    }
    attempts.set(entry, key);
    return key;
  }

  get('extract').addEventListener('click', async () => {
    if (busy || !capture || !historyReady || !get('confirm-model').checked) return;
    const batch = [...selectedIds].filter(selectable);
    if (!batch.length) return;
    const source = capture;
    busy = true;
    get('confirm-model').checked = false;
    get('result-section').hidden = false;
    get('monitor-print').textContent = '提取中';
    renderResults(); updateActions();
    try {
      for (const [index, imageId] of batch.entries()) {
        status('extract-status', `正在处理 ${index + 1} / ${batch.length} 张…`);
        try {
          const data = await request(`${endpoint}/${encodeURIComponent(source.captureId)}/extract`, {
            method: 'POST',
            headers: {'Content-Type': 'application/json', 'Idempotency-Key': extractionKey(imageId)},
            body: JSON.stringify({imageId, confirmed: true})
          });
          if (capture !== source) return;
          if (!data.id) throw new Error('提取结果读取不完整');
          results.set(data.id, {...data, imageId});
          failures.delete(imageId);
          if (!activeResult && data.imageUrl) void showResult(data);
        } catch (error) {
          if (capture !== source) return;
          const rejected = error.status === 409 && error.message.endsWith(rejectionSuffix);
          failures.set(imageId, {
            uncertain: !rejected,
            status: rejected ? 'REJECTED' : 'UNKNOWN',
            message: rejected ? error.message.slice(0, -rejectionSuffix.length) : error.message
          });
        }
        selectedIds.delete(imageId);
        renderResults(); updateActions();
      }
      await refreshResults(true);
      if (capture === source) status('extract-status');
    } finally {
      if (capture === source) {
        busy = false;
        renderResults(); updateActions();
      }
    }
  });

  async function readTemplatePages(source, readyOnly) {
    const items = [];
    let offset = 0;
    for (;;) {
      const page = await request(`/api/v1/product-capture-templates?readyOnly=${readyOnly}&offset=${offset}&limit=100`);
      if (source !== capture || !page.items?.length) break;
      items.push(...page.items);
      offset += page.items.length;
      if (offset >= page.total) break;
    }
    return items;
  }

  async function loadTemplates() {
    if (templatesLoading || preparation) return;
    templatesLoading = true;
    updateActions();
    const source = capture;
    const select = get('style');
    get('style-controls').hidden = false;
    select.disabled = true;
    status('template-state', '正在读取款式…');
    get('template-link').hidden = true;
    try {
      const [ready, editable] = await Promise.all([
        readTemplatePages(source, true),
        readTemplatePages(source, false)
      ]);
      if (source !== capture) return;
      const previewable = new Map();
      const current = new Map(editable.map(item => [item.id, item]));
      for (const item of [...ready, ...editable]) {
        const editableItem = current.get(item.id);
        const latest = editableItem && (editableItem.version ?? 0) >= (item.version ?? 0) ? editableItem : item;
        const preview = latest.draft ? item : latest;
        if (!previewable.has(item.id) && preview.variants?.some(variant => imageUrl(variant.image, true))) {
          previewable.set(item.id, {...preview, version: latest.version});
        }
      }
      const previous = select.value;
      const previousVariant = activeVariant;
      templates = [...previewable.values()];
      select.replaceChildren(new Option('选择款式', ''));
      for (const item of templates) {
        const variant = item.variants[0];
        const code = item.variants.length > 1 ? ` · ${item.variants.length} 个版型` : variant.styleCode ? ` · ${variant.styleCode}` : '';
        const label = item.name || variant.name || '未命名款式';
        select.add(new Option(`${label}${code}${item.draft ? ' · 草稿' : ''}`, item.id));
      }
      const selected = previewable.get(previous);
      if (selected) select.value = previous;
      get('template-link').hidden = Boolean(templates.length);
      status('template-state', templates.length ? '' : '上传款式底图后即可套版。');
      if (previous) {
        syncVariantControls(selected, false);
        if (!base || activeVariant?.image !== previousVariant?.image || variantKey(activeVariant) !== variantKey(previousVariant)) {
          await loadStyleBase(activeVariant);
        }
      }
    } catch {
      if (source === capture) status('template-state', '款式读取失败，重新打开此页后再试。', true);
    } finally {
      if (source === capture) {
        templatesLoading = false;
        updateActions();
      }
    }
  }

  function variantKey(variant) {
    return variant?.id || variant?.styleCode || variant?.image;
  }

  function variantName(variant) {
    return [variant.name, variant.styleCode].filter(Boolean).join(' · ') || '未命名版型';
  }

  function selectedTemplate() {
    return templates.find(item => item.id === get('style').value);
  }

  function syncVariantControls(template, reset) {
    const variants = template?.variants || [];
    const available = variants.filter(variant => imageUrl(variant.image, true));
    if (reset) {
      placements.clear();
      selectedVariants.clear();
      activeVariant = null;
      available.forEach(variant => selectedVariants.add(variantKey(variant)));
    } else {
      for (const key of selectedVariants) {
        if (!available.some(variant => variantKey(variant) === key)) selectedVariants.delete(key);
      }
      if (variants.length === 1 && available.length) selectedVariants.add(variantKey(available[0]));
    }
    const chosen = available.filter(variant => selectedVariants.has(variantKey(variant)));
    activeVariant = chosen.find(variant => variantKey(variant) === variantKey(activeVariant)) || chosen[0] || null;
    const wrap = get('variants');
    wrap.hidden = variants.length < 2;
    const checks = get('variant-choices').querySelector('div');
    checks.replaceChildren();
    const select = get('preview-variant');
    select.replaceChildren();
    if (!wrap.hidden) {
      variants.forEach(variant => {
        const label = document.createElement('label');
        const input = document.createElement('input');
        input.type = 'checkbox';
        input.value = variantKey(variant);
        input.checked = selectedVariants.has(input.value);
        input.disabled = !imageUrl(variant.image, true);
        const name = variantName(variant);
        label.append(input, document.createTextNode(input.disabled ? name + '（缺少底图）' : name));
        checks.append(label);
      });
      chosen.forEach(variant => select.add(new Option(variantName(variant), variantKey(variant))));
      if (activeVariant) select.value = variantKey(activeVariant);
    }
    updateActions();
  }

  // Trim transparent margins before scaling so two prints with different padding have the same visual size.
  function cropArtwork(image) {
    const scale = Math.min(1, 2048 / Math.max(image.naturalWidth, image.naturalHeight));
    const bitmap = document.createElement('canvas');
    bitmap.width = Math.max(1, Math.round(image.naturalWidth * scale));
    bitmap.height = Math.max(1, Math.round(image.naturalHeight * scale));
    const context = bitmap.getContext('2d', {willReadFrequently: true});
    context.drawImage(image, 0, 0, bitmap.width, bitmap.height);
    const {data} = context.getImageData(0, 0, bitmap.width, bitmap.height);
    let left = bitmap.width, right = 0, top = bitmap.height, bottom = 0;
    for (let y = 0; y < bitmap.height; y++) {
      for (let x = 0; x < bitmap.width; x++) {
        if (data[(y * bitmap.width + x) * 4 + 3] <= 8) continue;
        left = Math.min(left, x);
        right = Math.max(right, x);
        top = Math.min(top, y);
        bottom = Math.max(bottom, y);
      }
    }
    if (right < left || bottom < top) throw new Error('提取结果没有可见印花，请检查原商品图。');
    return {bitmap, left, top, width: right - left + 1, height: bottom - top + 1};
  }

  function currentPosition() {
    return {size: Number(get('size').value), x: Number(get('x').value), y: Number(get('y').value)};
  }

  function placement(target = canvas, artwork = print, position = currentPosition()) {
    const width = Math.min(target.width * position.size / 100, target.height * artwork.width / artwork.height);
    const height = width * artwork.height / artwork.width;
    return {
      width, height,
      x: (target.width - width) * position.x / 100,
      y: (target.height - height) * position.y / 100
    };
  }

  function paintComposition(target, background, artwork, position) {
    const context = target.getContext('2d');
    const rect = placement(target, artwork, position);
    context.clearRect(0, 0, target.width, target.height);
    context.drawImage(background, 0, 0, target.width, target.height);
    context.drawImage(artwork.bitmap, artwork.left, artwork.top, artwork.width, artwork.height,
      rect.x, rect.y, rect.width, rect.height);
    return rect;
  }

  function draw() {
    if (!base || !print) return;
    const {x, y, width, height} = paintComposition(canvas, base, print, currentPosition());
    Object.assign(printBox.style, {
      left: `${x / canvas.width * 100}%`, top: `${y / canvas.height * 100}%`,
      width: `${width / canvas.width * 100}%`, height: `${height / canvas.height * 100}%`
    });
  }

  function relativePoint(event) {
    const rect = canvas.getBoundingClientRect();
    return {x: (event.clientX - rect.left) * canvas.width / rect.width,
      y: (event.clientY - rect.top) * canvas.height / rect.height};
  }

  function placeAt(x, y, width, height) {
    const percent = (coordinate, space) => space <= 0 ? 50 : Math.max(0, Math.min(100, 100 * coordinate / space));
    get('x').value = percent(x, canvas.width - width);
    get('y').value = percent(y, canvas.height - height);
  }

  printBox.addEventListener('pointerdown', event => {
    if (event.button !== 0 || drag || preparation) return;
    const point = relativePoint(event);
    drag = {pointer: event.pointerId, point, start: placement(), resize: event.target === get('print-resize')};
    printBox.setPointerCapture(event.pointerId);
    event.preventDefault();
  });

  printBox.addEventListener('pointermove', event => {
    if (event.pointerId !== drag?.pointer || preparation) return;
    const point = relativePoint(event);
    const dx = point.x - drag.point.x;
    const dy = point.y - drag.point.y;
    const start = drag.start;
    if (drag.resize) {
      const aspect = print.width / print.height;
      const change = (dx + dy / aspect) / (1 + 1 / (aspect * aspect));
      const width = Math.min(start.width + change, canvas.width - start.x, (canvas.height - start.y) * aspect);
      get('size').value = Math.max(5, Math.min(85, Math.round(100 * width / canvas.width)));
      const next = placement();
      placeAt(start.x, start.y, next.width, next.height);
    } else {
      placeAt(start.x + dx, start.y + dy, start.width, start.height);
    }
    updatePosition();
  });
  printBox.addEventListener('lostpointercapture', () => { drag = null; });

  function updatePosition(reset = false) {
    for (const [name, value] of Object.entries(positionDefaults)) {
      if (reset) get(name).value = value;
      get(`${name}-value`).textContent = `${get(name).value}%`;
    }
    if (activeVariant && base) placements.set(variantKey(activeVariant), currentPosition());
    draw();
  }

  function sizeComposition(target, background) {
    const scale = Math.min(1, 2048 / Math.max(background.naturalWidth, background.naturalHeight));
    target.width = Math.max(1, Math.round(background.naturalWidth * scale));
    target.height = Math.max(1, Math.round(background.naturalHeight * scale));
  }

  function showComposition() {
    if (!base || !print) return;
    sizeComposition(canvas, base);
    updatePosition();
    canvas.dataset.preview = 'composition';
    canvas.setAttribute('aria-label', '印花套版预览');
    get('composition-heading').textContent = '套版预览';
    status('preview-state');
    canvas.hidden = false;
    printBox.hidden = get('adjust-hint').hidden = false;
    updateActions();
    status('production-status');
    get('arrange').disabled = false;
    get('monitor-layout').textContent = '可排版';
    get('download').disabled = false;
  }

  async function loadStyleBase(style) {
    const run = ++imageRevision;
    const wasArranging = !get('placement').hidden;
    base = null;
    showArtworkPreview();
    status('template-state', style ? '正在加载款式底图…' : selectedTemplate() ? '请选择上架版型。' : '');
    if (!style) return;
    try {
      const image = await loadImage(style.image);
      if (run !== imageRevision) return;
      base = image;
      status('template-state');
      const position = placements.get(variantKey(style)) || positionDefaults;
      for (const [name, value] of Object.entries(position)) get(name).value = value;
      showComposition();
      if (wasArranging && print) setArrange(true);
    } catch {
      if (run === imageRevision) status('template-state', '款式底图读取失败，请重新选择款式。', true);
    }
  }

  get('style').addEventListener('change', () => {
    syncVariantControls(selectedTemplate(), true);
    void loadStyleBase(activeVariant);
  });

  get('variant-choices').addEventListener('change', event => {
    if (preparation || !event.target.matches('input[type=checkbox]')) return;
    const previousKey = variantKey(activeVariant);
    const {value, checked} = event.target;
    if (checked) selectedVariants.add(value);
    else selectedVariants.delete(value);
    syncVariantControls(selectedTemplate(), false);
    const focus = [...get('variant-choices').querySelectorAll('input')].find(input => input.value === value);
    focus?.focus({preventScroll: true});
    if (variantKey(activeVariant) !== previousKey || !base) void loadStyleBase(activeVariant);
  });

  get('preview-variant').addEventListener('change', event => {
    if (preparation) return;
    const key = event.target.value;
    activeVariant = selectedTemplate()?.variants.find(variant => selectedVariants.has(key) && variantKey(variant) === key);
    void loadStyleBase(activeVariant);
  });

  for (const name of ['recent-toggle', 'current-capture']) {
    get(name).addEventListener('click', () => setCaptureExpanded(get('capture-panel').hidden));
  }
  get('search').addEventListener('input', renderRecent);
  get('refresh-recent').addEventListener('click', loadRecent);
  get('upload').addEventListener('click', () => {
    if (busy || preparation || uploadDialog.open) return;
    status('upload-status');
    uploadDialog.showModal();
  });
  get('upload-close').addEventListener('click', () => uploadDialog.close());
  uploadDialog.addEventListener('cancel', event => { if (busy) event.preventDefault(); });
  get('upload-files').addEventListener('change', event => {
    const files = Array.from(event.target.files);
    event.target.value = '';
    void uploadFiles(files);
  });
  uploadDialog.addEventListener('dragover', event => {
    if (event.dataTransfer.types.includes('Files')) event.preventDefault();
  });
  uploadDialog.addEventListener('drop', event => {
    event.preventDefault();
    void uploadFiles(Array.from(event.dataTransfer.files));
  });
  uploadDialog.addEventListener('paste', event => {
    const files = Array.from(event.clipboardData.files).filter(file => file.type.startsWith('image/'));
    if (!files.length) return;
    event.preventDefault();
    void uploadFiles(files);
  });

  async function uploadFiles(files) {
    if (!uploadDialog.open || !files.length || busy || preparation) return;
    if (files.length > 10 || files.some(file => !['image/png', 'image/jpeg', 'image/webp'].includes(file.type)
        || file.size > 8 * 1024 * 1024)) {
      status('upload-status', '一次最多上传 10 张，每张最大 8 MB，支持 PNG、JPG 和 WebP。', true);
      return;
    }
    const run = revision;
    const body = new FormData();
    for (const file of files) body.append('files', file);
    busy = true;
    renderResults(); updateActions();
    status('upload-status', '正在上传图片…');
    try {
      const uploaded = await request(endpoint + '/uploads', {method: 'POST', body});
      if (run !== revision) return;
      status('upload-status');
      if (location.hash.split('?')[0] !== '#' + route) return;
      const id = uploaded.captureId;
      if (!/^[a-f0-9-]{36}$/i.test(id)) throw new Error('没有收到上传记录，请重试。');
      uploadDialog.close();
      handoffId = id;
      history.replaceState(history.state, '', `#${route}?capture=${encodeURIComponent(id)}`);
      setCaptureExpanded(true);
      busy = false;
      await readSource(id);
      if (capture?.captureId === id) {
        for (const photo of capture.images) if (selectable(photo.id)) selectedIds.add(photo.id);
        updateActions();
        status('upload-status');
        void loadRecent();
      }
    } catch (error) {
      if (run === revision) status('upload-status', error.message || '图片上传失败，请重试。', true);
    } finally {
      if (run === revision) {
        busy = false;
        renderResults(); updateActions();
      }
    }
  }
  get('monitor-toggle').addEventListener('click', () => {
    const monitor = get('monitor');
    monitor.hidden = !monitor.hidden;
    get('monitor-toggle').setAttribute('aria-expanded', String(!monitor.hidden));
  });
  get('layout').addEventListener('click', () => {
    const stacked = get('editor').dataset.layout !== 'stacked';
    get('editor').dataset.layout = stacked ? 'stacked' : 'split';
    get('layout').setAttribute('aria-pressed', String(stacked));
    get('layout').textContent = stacked ? '布局 · 上下' : '布局 · 左右';
    get('layout').title = stacked ? '切换左右布局' : '切换上下布局';
  });
  get('arrange').addEventListener('click', () => {
    const open = get('placement').hidden;
    setArrange(open);
    if (open) get('size').focus();
  });

  for (const name of Object.keys(positionDefaults)) get(name).addEventListener('input', () => updatePosition());
  get('reset-position').addEventListener('click', () => updatePosition(true));
  get('produce').addEventListener('click', async () => {
    if (preparation || busy || templatesLoading || !capture || !activeResult || !print || !base || canvas.hidden || canvas.dataset.preview !== 'composition'
        || !hasAnyPermission('product:publish')) return;
    const template = selectedTemplate();
    if (!template) return;
    const variants = template.variants.filter(variant => selectedVariants.has(variantKey(variant)));
    if (!variants.length) return;
    const pending = {captureId: capture.captureId, resultId: activeResult, templateId: template.id,
      templateVersion: template.version, org: currentUser?.organizationId, print, base, activeVariant};
    const current = () => preparation === pending && currentUser?.organizationId === pending.org
      && capture?.captureId === pending.captureId && activeResult === pending.resultId
      && get('style').value === pending.templateId && location.hash.split('?')[0] === '#product-print-capture'
      && print === pending.print && base === pending.base && !canvas.hidden && canvas.dataset.preview === 'composition';
    preparation = pending;
    updateActions();
    status('production-status', '正在准备套版图…');
    try {
      const {resultId, templateId, templateVersion} = pending;
      const settings = {resultId, templateId, templateVersion, templateOnly: true};
      if (template.variants.length > 1) settings.variantIds = variants.map(variant => variant.id);
      const body = new FormData();
      body.append('settings', new Blob([JSON.stringify(settings)], {type: 'application/json'}));
      const output = document.createElement('canvas');
      let totalBytes = 0;
      for (const [index, variant] of variants.entries()) {
        let target = canvas;
        if (variant !== pending.activeVariant) {
          let background;
          try { background = await loadImage(variant.image); }
          catch { throw new Error(`${variantName(variant)}的底图读取失败，请重试。`); }
          if (!current()) return;
          sizeComposition(output, background);
          paintComposition(output, background, pending.print, placements.get(variantKey(variant)) || positionDefaults);
          target = output;
        }
        const png = await new Promise(resolve => target.toBlob(resolve, 'image/png'));
        if (!current()) return;
        if (!png || png.size > 8 * 1024 * 1024) throw new Error(`${variantName(variant)}的套版图导出失败或大于 8 MiB，请调整后重试。`);
        totalBytes += png.size;
        if (totalBytes > 99 * 1024 * 1024) throw new Error('套版图总计超过 99 MiB，请缩小底图或减少版型。');
        body.append('image', png, settings.variantIds ? `composition-${index + 1}.png` : 'composition.png');
      }
      output.width = output.height = 1;
      const draft = await request(endpoint + '/' + encodeURIComponent(pending.captureId) + '/production', {
        method: 'POST', body, headers: {'X-Commerce-Module': 'CAPTURE'}
      });
      if (!current()) return;
      await openProductBulkUpload('', {...draft, printProduction: true, printTemplateOnly: true,
        printVariantCount: variants.length}, current);
      if (current()) status('production-status');
    } catch (error) {
      if (current()) {
        status('production-status', error.message || '商品准备失败，请重试。', true);
        if (/模板|款式|版型/.test(error.message || '')) get('template-link').hidden = false;
      }
    } finally {
      if (preparation === pending) {
        preparation = null;
        updateActions();
      }
    }
  });

  get('download').addEventListener('click', () => {
    if (canvas.hidden || canvas.dataset.preview !== 'composition') return;
    const code = activeVariant?.styleCode;
    const fileName = code && /^[a-z0-9_-]+$/i.test(code) ? `套版-${code}.png` : '套版预览.png';
    const run = revision;
    canvas.toBlob(blob => {
      if (run !== revision) return;
      if (!blob) {
        status('preview-state', '图片导出失败，请重试。', true);
        return;
      }
      const url = URL.createObjectURL(blob);
      const link = document.createElement('a');
      link.href = url;
      link.download = fileName;
      link.click();
      setTimeout(() => URL.revokeObjectURL(url), 1000);
    }, 'image/png');
  });

  function enter() {
    const allowed = hasAnyPermission('product:edit');
    get('editor').hidden = !allowed;
    get('monitor-toggle').hidden = get('layout').hidden = !allowed;
    get('monitor').hidden = !allowed || get('monitor-toggle').getAttribute('aria-expanded') === 'false';
    get('no-access').hidden = allowed;
    const canPublish = hasAnyPermission('product:publish');
    get('produce').hidden = !canPublish;
    get('task-list').hidden = !allowed || !canPublish;
    if (!allowed) return;
    void loadRecent();
    const id = new URLSearchParams(location.hash.split('?')[1] || '').get('capture');
    if (id && /^[a-f0-9-]{36}$/i.test(id) && id !== handoffId && !busy) {
      handoffId = id;
      void readSource(id);
    } else if (print && !busy) {
      void loadTemplates();
    }
  }

  window.addEventListener('heyi:commerce-section-entered', event => {
    if (event.detail.route === route) enter();
  });
  window.addEventListener('heyi:company-reset', () => {
    revision++;
    preparation = null;
    for (const request of requests) request.abort();
    attempts.clear();
    handoffId = null;
    recent = [];
    loadingRecent = false;
    get('refresh-recent').disabled = false;
    get('recent').removeAttribute('aria-busy');
    get('recent').replaceChildren();
    get('recent-count').textContent = '—';
    get('search').value = '';
    status('recent-status');
    busy = false;
    if (uploadDialog.open) uploadDialog.close();
    status('upload-status');
    status('source-status');
    clearSource();
  });
  if (!root.hidden) enter();
})();
