(() => {
  'use strict';

  const api = window.parted;
  if (!api) {
    document.body.textContent = 'Parted 需要在 Electron 桌面环境中运行。';
    return;
  }

  const $ = (id) => document.getElementById(id);
  const intFormatter = new Intl.NumberFormat('zh-CN');

  const state = {
    mode: 'split',
    busy: false,
    backend: { ready: false, error: null },
    split: { file: null, outputDir: '', jobId: null, result: null },
    merge: { paths: [], data: null, jobId: null, result: null, resultPath: '' }
  };

  let toastTimer = 0;
  let dragDepth = 0;
  let lastBackendError = '';
  const pendingPaths = [];

  init().catch((error) => {
    console.error(error);
    showToast(`界面初始化失败：${error.message || error}`, 'error', 8000);
  });

  async function init() {
    bindNav();
    bindSplit();
    bindMerge();
    bindDrag();

    const info = await api.info();
    document.body.dataset.platform = info.platform || 'win32';
    $('app-version').textContent = `v${info.version}`;
    applyBackend(info.backend);
    api.onBackendStatus(applyBackend);
    api.onOpenFiles((files) => {
      if (Array.isArray(files) && files.length) {
        handlePaths(files);
      }
    });
    if (Array.isArray(info.initialFiles) && info.initialFiles.length) {
      handlePaths(info.initialFiles);
    }
    updateEstimate();
    recomputeButtons();
  }

  /* ---------- utilities ---------- */

  function el(tag, className, text) {
    const node = document.createElement(tag);
    if (className) node.className = className;
    if (text !== undefined && text !== null) node.textContent = String(text);
    return node;
  }

  function fmtBytes(bytes) {
    const value = Number(bytes) || 0;
    if (value < 1024) return `${value} B`;
    const units = ['KB', 'MB', 'GB', 'TB', 'PB'];
    let size = value;
    let index = -1;
    do {
      size /= 1024;
      index++;
    } while (size >= 1024 && index < units.length - 1);
    const digits = size >= 100 ? 0 : size >= 10 ? 1 : 2;
    return `${size.toFixed(digits)} ${units[index]}`;
  }

  function fmtInt(value) {
    return intFormatter.format(Number(value) || 0);
  }

  function shortHash(hash) {
    if (!hash) return '—';
    return `${hash.slice(0, 10)}…${hash.slice(-6)}`;
  }

  function sleep(ms) {
    return new Promise((resolve) => setTimeout(resolve, ms));
  }

  function showToast(message, tone = '', duration = 5000) {
    const toast = $('toast');
    toast.textContent = String(message || '');
    toast.className = 'toast' + (tone ? ` ${tone}` : '');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => toast.classList.add('hidden'), duration);
  }

  function explain(code, message) {
    const text = message || '操作失败';
    switch (code) {
      case 'BUSY':
        return '已有任务正在进行，请等待当前任务完成。';
      case 'SHA_MISMATCH':
        return 'SHA-256 校验失败：合并结果与文件头记录不一致，数据可能已损坏。未完成的输出文件已被删除。';
      default:
        return text;
    }
  }

  /* ---------- backend state ---------- */

  function applyBackend(status) {
    state.backend = status || { ready: false, error: null };
    const ready = Boolean(state.backend.ready);
    const dot = $('backend-dot');
    dot.className = 'dot' + (ready ? ' dot-green' : state.backend.error ? ' dot-red' : '');
    $('backend-label').textContent = ready
      ? '核心服务在线'
      : state.backend.error ? '核心服务离线' : '正在连接核心服务…';
    $('backend-detail').textContent = ready
      ? 'Java · SHA-256'
      : state.backend.error ? '无法连接 Java 核心' : '正在启动 Java 核心';
    if (state.backend.error && state.backend.error !== lastBackendError) {
      lastBackendError = state.backend.error;
      showToast(state.backend.error, 'error', 9000);
    }
    if (ready) {
      lastBackendError = '';
      if (pendingPaths.length > 0) {
        const queued = pendingPaths.splice(0);
        handlePaths(queued);
      }
    }
    recomputeButtons();
  }

  function recomputeButtons() {
    const ready = state.backend.ready;
    const idle = !state.busy;
    const sizeInfo = currentPartSize();

    $('pick-btn').disabled = !ready || !idle;
    $('start-split').disabled = !ready || !idle || !state.split.file || !sizeInfo.valid;
    $('merge-add').disabled = !ready || !idle;
    $('merge-clear').disabled = !ready || !idle;
    $('split-remove').disabled = !idle;
    $('choose-dir').disabled = !idle;
    $('size-value').disabled = !idle;
    $('size-unit').disabled = !idle;
    $('size-preset').disabled = !idle;
    document.querySelectorAll('.nav-item').forEach((button) => {
      button.disabled = !idle;
    });
    document.querySelectorAll('.group-merge').forEach((button) => {
      button.disabled = !ready || !idle || button.dataset.enabled !== '1';
    });
  }

  function setBusy(value) {
    state.busy = value;
    document.body.classList.toggle('is-busy', value);
    recomputeButtons();
  }

  /* ---------- mode ---------- */

  function setMode(mode) {
    if (state.busy || (mode !== 'split' && mode !== 'merge')) return;
    state.mode = mode;
    $('panel-split').classList.toggle('hidden', mode !== 'split');
    $('panel-merge').classList.toggle('hidden', mode !== 'merge');
    document.querySelectorAll('.nav-item').forEach((button) => {
      button.classList.toggle('is-active', button.dataset.mode === mode);
    });
    $('pick-btn').textContent = mode === 'split' ? '选择文件…' : '添加分片…';
    recomputeButtons();
  }

  function bindNav() {
    document.querySelectorAll('.nav-item').forEach((button) => {
      button.addEventListener('click', () => setMode(button.dataset.mode));
    });
    $('pick-btn').addEventListener('click', () => pickFiles(state.mode));
  }

  async function pickFiles(mode) {
    if (!state.backend.ready) {
      showToast('核心服务尚未就绪，请稍候', 'error');
      return;
    }
    const paths = await api.openFiles(mode);
    if (Array.isArray(paths) && paths.length) {
      await handlePaths(paths);
    }
  }

  async function handlePaths(paths) {
    if (!state.backend.ready) {
      for (const path of paths || []) {
        if (path && !pendingPaths.includes(path)) pendingPaths.push(path);
      }
      return;
    }
    if (state.busy) {
      showToast('任务进行中，完成后可添加新文件', 'error');
      return;
    }
    const unique = [...new Set((paths || []).filter(Boolean))];
    if (unique.length === 0) return;

    const response = await api.inspect(unique);
    if (!response.ok) {
      showToast(response.error.message, 'error');
      return;
    }
    const files = response.data.files || [];
    const parts = files.filter((file) => file.kind === 'part' || file.kind === 'invalid-part');
    const regular = files.filter((file) => file.kind === 'file');

    if (parts.length > 0) {
      setMode('merge');
      addMergePaths(parts.map((part) => part.path));
      await refreshMerge();
      if (regular.length > 0) {
        showToast(`已忽略 ${regular.length} 个非分片文件，仅处理 .part`, '', 5000);
      }
      return;
    }

    const file = regular[0];
    if (!file) {
      showToast('没有识别到可处理的文件', 'error');
      return;
    }
    setMode('split');
    setSplitSource(file);
    if (regular.length > 1) {
      showToast(`已选择第一个文件，其余 ${regular.length - 1} 个未处理`, '', 5000);
    }
  }

  /* ---------- split ---------- */

  function bindSplit() {
    const dropzone = $('split-dropzone');
    dropzone.addEventListener('click', () => pickFiles('split'));
    dropzone.addEventListener('keydown', (event) => {
      if (event.key === 'Enter' || event.key === ' ') {
        event.preventDefault();
        pickFiles('split');
      }
    });

    $('split-remove').addEventListener('click', resetSplit);

    $('choose-dir').addEventListener('click', async () => {
      if (state.busy) return;
      const dir = await api.chooseDir();
      if (dir) {
        state.split.outputDir = dir;
        $('output-dir').textContent = dir;
        $('output-dir').title = dir;
      }
    });

    $('size-preset').addEventListener('change', () => {
      if (state.busy) return;
      const preset = $('size-preset').value;
      if (preset === 'custom') {
        $('size-value').focus();
        $('size-value').select();
        updateEstimate();
        return;
      }
      const [amount, unit] = preset.split('|');
      $('size-value').value = amount;
      $('size-unit').value = unit;
      updateEstimate();
    });

    $('size-value').addEventListener('input', () => {
      $('size-preset').value = 'custom';
      updateEstimate();
    });

    $('size-unit').addEventListener('change', () => {
      $('size-preset').value = 'custom';
      updateEstimate();
    });

    $('start-split').addEventListener('click', startSplit);

    $('split-copy').addEventListener('click', () => copyHash(state.split.result && state.split.result.sha256));
    $('split-reveal').addEventListener('click', async () => {
      const dir = state.split.result && state.split.result.outputDir;
      if (!dir) return;
      const result = await api.openPath(dir);
      if (!result.ok) showToast(result.error.message, 'error');
    });
    $('split-reset').addEventListener('click', () => {
      if ($('split-result').dataset.kind === 'error') {
        $('split-result').classList.add('hidden');
        return;
      }
      resetSplit();
    });
  }

  function currentPartSize() {
    const raw = $('size-value').value;
    const value = Number(raw);
    const unit = $('size-unit').value;
    const multiplier = unit === 'GB' ? 1073741824 : unit === 'MB' ? 1048576 : 1024;
    if (!raw || !Number.isFinite(value) || value <= 0 || !Number.isInteger(value)) {
      return { valid: false, bytes: 0, message: '请输入大于 0 的整数' };
    }
    const bytes = value * multiplier;
    if (!Number.isSafeInteger(bytes)) {
      return { valid: false, bytes: 0, message: '数值过大' };
    }
    if (bytes < 1024) {
      return { valid: false, bytes: 0, message: '分片至少 1 KB' };
    }
    if (state.split.file) {
      const count = state.split.file.size === 0 ? 1 : Math.ceil(state.split.file.size / bytes);
      if (count > 1000000) {
        return { valid: false, bytes, message: '分片数量过多，请增大分片大小' };
      }
    }
    return { valid: true, bytes, message: '' };
  }

  function updateEstimate() {
    const info = currentPartSize();
    let estimate = '';
    if (info.valid && state.split.file) {
      const count = state.split.file.size === 0 ? 1 : Math.ceil(state.split.file.size / info.bytes);
      estimate = `预计 ${fmtInt(count)} 个分片`;
    } else if (info.valid) {
      estimate = '可调分片大小';
    }
    $('size-estimate').textContent = estimate;
    $('split-warning').textContent = info.message || '';
    recomputeButtons();
  }

  function setSplitSource(file) {
    state.split.file = file;
    state.split.outputDir = file.dir || '';
    state.split.jobId = null;
    state.split.result = null;
    $('split-dropzone').classList.add('hidden');
    $('split-source').classList.remove('hidden');
    $('split-job').classList.add('hidden');
    $('split-result').classList.add('hidden');
    $('split-name').textContent = file.name;
    $('split-path').textContent = file.path;
    $('split-path').title = file.path;
    $('split-size').textContent = fmtBytes(file.size);
    $('output-dir').textContent = state.split.outputDir || '（与源文件相同）';
    $('output-dir').title = state.split.outputDir || '';
    updateEstimate();
    recomputeButtons();
  }

  function resetSplit() {
    state.split.file = null;
    state.split.outputDir = '';
    state.split.jobId = null;
    state.split.result = null;
    $('split-source').classList.add('hidden');
    $('split-dropzone').classList.remove('hidden');
    $('split-job').classList.add('hidden');
    $('split-result').classList.add('hidden');
    $('split-warning').textContent = '';
    $('size-estimate').textContent = '';
    updateEstimate();
  }

  function canStartSplit() {
    return state.backend.ready && !state.busy && Boolean(state.split.file) && currentPartSize().valid;
  }

  async function startSplit() {
    if (!canStartSplit()) return;
    const file = state.split.file;
    const sizeInfo = currentPartSize();
    const outputDir = state.split.outputDir || file.dir || '';

    setBusy(true);
    $('split-result').classList.add('hidden');
    $('split-job').classList.add('hidden');

    let response = await api.split({
      sourcePath: file.path,
      partSize: sizeInfo.bytes,
      outputDir,
      overwrite: false
    });
    if (!response.ok && response.error.code === 'OUTPUT_EXISTS') {
      const overwrite = await api.confirmOverwrite({
        message: '输出目录中已存在同名分片',
        detail: `${response.error.message}\n\n继续将覆盖已有分片。`
      });
      if (overwrite) {
        response = await api.split({
          sourcePath: file.path,
          partSize: sizeInfo.bytes,
          outputDir,
          overwrite: true
        });
      }
    }
    if (!response.ok) {
      setBusy(false);
      finishError('split', response.error.message, response.error.code);
      return;
    }

    state.split.jobId = response.data.jobId;
    state.split.result = null;
    $('split-job').classList.remove('hidden');
    $('split-job').scrollIntoView({ block: 'nearest' });
    renderJob('split', {
      totalBytes: response.data.totalBytes,
      processedBytes: 0,
      partsWritten: 0,
      partCount: response.data.partCount
    });
    await trackJob('split', response.data.jobId);
  }

  /* ---------- merge ---------- */

  function bindMerge() {
    const dropzone = $('merge-dropzone');
    dropzone.addEventListener('click', () => pickFiles('merge'));
    dropzone.addEventListener('keydown', (event) => {
      if (event.key === 'Enter' || event.key === ' ') {
        event.preventDefault();
        pickFiles('merge');
      }
    });

    $('merge-add').addEventListener('click', () => pickFiles('merge'));
    $('merge-clear').addEventListener('click', () => {
      if (!state.busy) resetMerge();
    });
    $('merge-copy').addEventListener('click', () => copyHash(state.merge.result && state.merge.result.sha256));
    $('merge-reveal').addEventListener('click', async () => {
      const target = state.merge.resultPath;
      if (!target) return;
      const result = await api.reveal(target);
      if (!result.ok) showToast(result.error.message, 'error');
    });
    $('merge-reset').addEventListener('click', () => {
      if ($('merge-result').dataset.kind === 'error') {
        $('merge-result').classList.add('hidden');
        return;
      }
      resetMerge();
    });
  }

  function addMergePaths(paths) {
    const set = new Set(state.merge.paths);
    for (const path of paths) set.add(path);
    state.merge.paths = [...set];
  }

  function removeMergePath(path) {
    if (state.busy) return;
    state.merge.paths = state.merge.paths.filter((item) => item !== path);
    refreshMerge();
  }

  async function refreshMerge() {
    if (state.merge.paths.length === 0) {
      renderMergeEmpty();
      return;
    }
    const response = await api.inspect(state.merge.paths);
    if (!response.ok) {
      showToast(response.error.message, 'error');
      return;
    }
    state.merge.data = response.data;
    renderMerge();
  }

  function renderMergeEmpty() {
    state.merge.data = null;
    state.merge.jobId = null;
    state.merge.result = null;
    state.merge.resultPath = '';
    $('merge-dropzone').classList.remove('hidden');
    $('merge-toolbar').classList.add('hidden');
    $('merge-groups').replaceChildren();
    $('merge-invalid').classList.add('hidden');
    $('merge-invalid-list').replaceChildren();
    $('merge-job').classList.add('hidden');
    $('merge-result').classList.add('hidden');
    $('merge-summary').textContent = '';
    recomputeButtons();
  }

  function renderMerge() {
    const data = state.merge.data || { files: [], groups: [] };
    const files = data.files || [];
    const groups = data.groups || [];
    const invalid = files.filter((file) => file.kind === 'invalid-part' || file.kind === 'missing');
    const partCount = files.filter((file) => file.kind === 'part').length;

    $('merge-dropzone').classList.add('hidden');
    $('merge-toolbar').classList.remove('hidden');
    $('merge-summary').textContent = partCount > 0 || invalid.length > 0
      ? `${fmtInt(partCount)} 个有效分片 · ${fmtInt(groups.length)} 个原始文件${invalid.length ? ` · ${fmtInt(invalid.length)} 个无法识别` : ''}`
      : '未识别到有效分片';

    const container = $('merge-groups');
    container.replaceChildren();
    for (const group of groups) {
      container.append(renderGroup(group));
    }

    const invalidCard = $('merge-invalid');
    const invalidList = $('merge-invalid-list');
    invalidList.replaceChildren();
    if (invalid.length > 0) {
      invalidCard.classList.remove('hidden');
      for (const file of invalid) {
        invalidList.append(renderInvalidRow(file));
      }
    } else {
      invalidCard.classList.add('hidden');
    }
    recomputeButtons();
  }

  function metaItem(label, value) {
    const wrapper = el('div');
    wrapper.append(el('span', 'meta-label', label));
    const valueNode = el('span', 'meta-value', value);
    valueNode.title = value;
    wrapper.append(valueNode);
    return wrapper;
  }

  function alertLine(tone, text) {
    const line = el('div', 'alert-line');
    const dotClass = tone === 'red' ? 'dot dot-red' : tone === 'orange' ? 'dot dot-orange' : 'dot dot-blue';
    line.append(el('span', dotClass));
    line.append(el('span', '', text));
    return line;
  }

  function renderGroup(group) {
    const card = el('div', 'card group-card');
    const head = el('div', 'group-head');
    const title = el('div', 'group-title', group.originalName || '未命名文件');
    title.title = group.originalName || '';
    head.append(title);
    let badgeClass = 'badge-green';
    let badgeText = '完整';
    if (group.duplicates.length > 0) {
      badgeClass = 'badge-red';
      badgeText = '重复分片';
    } else if (!group.complete) {
      badgeClass = 'badge-orange';
      badgeText = `缺少 ${group.missing.length} 片`;
    }
    head.append(el('span', `badge ${badgeClass}`, badgeText));
    card.append(head);

    const meta = el('div', 'meta-grid');
    meta.append(metaItem('总大小', fmtBytes(group.totalSize)));
    meta.append(metaItem('分片', `${fmtInt(group.indices.length)} / ${fmtInt(group.count)}`));
    meta.append(metaItem('分片大小', fmtBytes(group.partSize)));
    meta.append(metaItem('SHA-256', shortHash(group.sha256)));
    card.append(meta);

    const hashLine = el('div', 'hash-line');
    hashLine.append(el('span', 'label', 'SHA-256'));
    hashLine.append(el('span', 'mono', group.sha256));
    const copy = el('button', 'icon-btn', '⧉');
    copy.type = 'button';
    copy.title = '复制 SHA-256';
    copy.setAttribute('aria-label', '复制 SHA-256');
    copy.addEventListener('click', () => copyHash(group.sha256));
    hashLine.append(copy);
    card.append(hashLine);

    if (group.missing.length > 0) {
      card.append(alertLine('orange',
        `缺少第 ${group.missing.join('、')} 片（共 ${fmtInt(group.count)} 片）。把缺少的分片拖入窗口即可。`));
    }
    if (group.duplicates.length > 0) {
      card.append(alertLine('red',
        `存在重复的分片序号：${group.duplicates.join('、')}。请移除多余的分片文件。`));
    }
    if (!group.sizeConsistent) {
      card.append(alertLine('red', '分片数据区总大小与文件头记录不一致，文件可能已损坏。'));
    }

    const list = el('div', 'parts-list');
    const width = Math.max(2, String(group.count).length);
    for (const part of group.parts) {
      const row = el('div', 'part-row');
      row.append(el('span', 'part-index mono', `#${String(part.index).padStart(width, '0')}`));
      const name = el('span', 'part-name', part.name);
      name.title = part.path;
      row.append(name);
      row.append(el('span', 'part-size mono', fmtBytes(part.payloadLength)));
      const remove = el('button', 'icon-btn part-remove', '×');
      remove.type = 'button';
      remove.title = '移除分片';
      remove.setAttribute('aria-label', `移除 ${part.name}`);
      remove.addEventListener('click', () => removeMergePath(part.path));
      row.append(remove);
      list.append(row);
    }
    card.append(list);

    const actions = el('div', 'group-actions');
    const mergeButton = el('button', 'btn btn-primary group-merge', '合并为文件…');
    mergeButton.type = 'button';
    mergeButton.dataset.enabled = group.complete ? '1' : '0';
    if (!group.complete) {
      mergeButton.title = '全部分片到齐且校验一致后才能合并';
    }
    mergeButton.addEventListener('click', () => startMerge(group));
    actions.append(mergeButton);
    card.append(actions);
    return card;
  }

  function renderInvalidRow(file) {
    const row = el('div', 'invalid-row');
    const main = el('div', 'invalid-main');
    main.append(el('div', 'invalid-name', file.name || file.path));
    main.append(el('div', 'invalid-error', file.error || '无法识别'));
    row.append(main);
    const remove = el('button', 'icon-btn part-remove', '×');
    remove.type = 'button';
    remove.title = '移除文件';
    remove.setAttribute('aria-label', `移除 ${file.name || file.path}`);
    remove.addEventListener('click', () => removeMergePath(file.path));
    row.append(remove);
    return row;
  }

  async function startMerge(group) {
    if (state.busy || !state.backend.ready) return;
    const savePath = await api.saveFile({
      defaultDir: group.dir,
      defaultName: group.originalName || 'merged.bin'
    });
    if (!savePath) return;

    setBusy(true);
    $('merge-result').classList.add('hidden');
    $('merge-job').classList.add('hidden');

    const partPaths = group.parts.map((part) => part.path);
    let response = await api.merge({ partPaths, outputPath: savePath, overwrite: false });
    if (!response.ok && response.error.code === 'OUTPUT_EXISTS') {
      const overwrite = await api.confirmOverwrite({
        message: '输出文件已存在',
        detail: `${response.error.message}\n\n继续将覆盖已有文件。`
      });
      if (overwrite) {
        response = await api.merge({ partPaths, outputPath: savePath, overwrite: true });
      }
    }
    if (!response.ok) {
      setBusy(false);
      finishError('merge', response.error.message, response.error.code);
      return;
    }

    state.merge.jobId = response.data.jobId;
    state.merge.result = null;
    $('merge-job').classList.remove('hidden');
    $('merge-job').scrollIntoView({ block: 'nearest' });
    renderJob('merge', {
      totalBytes: response.data.totalBytes,
      processedBytes: 0,
      partsWritten: 0,
      partCount: response.data.partCount
    });
    await trackJob('merge', response.data.jobId);
  }

  function resetMerge() {
    state.merge.paths = [];
    state.merge.data = null;
    state.merge.jobId = null;
    state.merge.result = null;
    state.merge.resultPath = '';
    renderMergeEmpty();
  }

  /* ---------- jobs ---------- */

  function renderJob(kind, job) {
    const isSplit = kind === 'split';
    const prefix = isSplit ? 'split' : 'merge';
    const total = Number(job.totalBytes) || 0;
    const processed = Number(job.processedBytes) || 0;
    const percent = total > 0 ? Math.min(100, (processed / total) * 100) : 0;

    $(`${prefix}-job-title`).textContent = isSplit ? '正在拆分…' : '正在合并并校验 SHA-256…';
    $(`${prefix}-job-pct`).textContent = `${percent.toFixed(1)}%`;
    $(`${prefix}-progress`).style.transform = `scaleX(${percent / 100})`;
    $(`${prefix}-processed`).textContent = fmtBytes(processed);
    $(`${prefix}-parts`).textContent = `${fmtInt(job.partsWritten || 0)} / ${fmtInt(job.partCount || 0)}`;
    $(`${prefix}-total`).textContent = fmtBytes(total);
  }

  async function trackJob(kind, jobId) {
    try {
      while (true) {
        const response = await api.job(jobId);
        if (!response.ok) {
          finishError(kind, response.error.message, response.error.code);
          return;
        }
        const job = response.data;
        renderJob(kind, job);
        if (job.status === 'success') {
          finishSuccess(kind, job);
          return;
        }
        if (job.status === 'error') {
          finishError(kind, job.error, job.errorCode);
          return;
        }
        await sleep(280);
      }
    } finally {
      setBusy(false);
    }
  }

  function finishSuccess(kind, job) {
    const result = job.result || {};
    if (kind === 'split') {      state.split.jobId = null;
      state.split.result = result;
      $('split-job').classList.add('hidden');
      $('split-result').classList.remove('hidden');
      $('split-result').dataset.kind = 'success';
      $('split-result-dot').className = 'dot dot-green';
      $('split-result-title').textContent = '分片完成';
      $('split-result-detail').textContent =
        `${fmtInt(job.partCount)} 个分片已写入\n${result.outputDir || job.outputDir || ''}`;
      $('split-hash-row').classList.remove('hidden');
      $('split-hash').textContent = result.sha256 || '';
      $('split-reveal').classList.remove('hidden');
      $('split-reset').textContent = '拆分其他文件';
      $('split-result').scrollIntoView({ block: 'nearest' });
    } else {
      state.merge.jobId = null;
      state.merge.result = result;
      state.merge.resultPath = result.outputPath || '';
      $('merge-job').classList.add('hidden');
      $('merge-result').classList.remove('hidden');
      $('merge-result').dataset.kind = 'success';
      $('merge-result-dot').className = 'dot dot-green';
      $('merge-result-title').textContent = '合并完成 · SHA-256 校验通过';
      $('merge-result-detail').textContent =
        `已写入\n${result.outputPath || ''}\n共 ${fmtBytes(result.size)}，${fmtInt(job.partCount)} 个分片。`;
      $('merge-hash-row').classList.remove('hidden');
      $('merge-hash').textContent = result.sha256 || '';
      $('merge-reveal').classList.remove('hidden');
      $('merge-reset').textContent = '合并其他文件';
      $('merge-result').scrollIntoView({ block: 'nearest' });
    }
  }

  function finishError(kind, message, code) {
    const detail = explain(code, message);
    if (kind === 'split') {
      $('split-job').classList.add('hidden');
      $('split-result').classList.remove('hidden');
      $('split-result').dataset.kind = 'error';
      $('split-result-dot').className = 'dot dot-red';
      $('split-result-title').textContent = '拆分失败';
      $('split-result-detail').textContent = detail;
      $('split-hash-row').classList.add('hidden');
      $('split-reveal').classList.add('hidden');
      $('split-reset').textContent = '返回';
      $('split-result').scrollIntoView({ block: 'nearest' });
    } else {
      $('merge-job').classList.add('hidden');
      $('merge-result').classList.remove('hidden');
      $('merge-result').dataset.kind = 'error';
      $('merge-result-dot').className = 'dot dot-red';
      $('merge-result-title').textContent = '合并失败';
      $('merge-result-detail').textContent = detail;
      $('merge-hash-row').classList.add('hidden');
      $('merge-reveal').classList.add('hidden');
      $('merge-reset').textContent = '返回';
      $('merge-result').scrollIntoView({ block: 'nearest' });
    }
  }

  /* ---------- clipboard ---------- */

  async function copyHash(hash) {
    if (!hash) return;
    const response = await api.copyText(hash);
    if (response.ok) {
      showToast('SHA-256 已复制', 'success', 2000);
    } else {
      showToast(response.error.message, 'error');
    }
  }

  /* ---------- drag and drop ---------- */

  function bindDrag() {
    window.addEventListener('dragenter', (event) => {
      if (!hasFiles(event)) return;
      event.preventDefault();
      dragDepth++;
      $('drag-overlay').classList.remove('hidden');
      document.querySelectorAll('.dropzone').forEach((zone) => zone.classList.add('is-drag'));
    });

    window.addEventListener('dragover', (event) => {
      if (hasFiles(event)) event.preventDefault();
    });

    window.addEventListener('dragleave', () => {
      dragDepth = Math.max(0, dragDepth - 1);
      if (dragDepth === 0) hideDrag();
    });

    window.addEventListener('drop', async (event) => {
      if (!hasFiles(event)) return;
      event.preventDefault();
      dragDepth = 0;
      hideDrag();
      const files = Array.from(event.dataTransfer.files || []);
      if (files.length === 0) return;
      const paths = files.map((file) => api.pathForFile(file)).filter(Boolean);
      if (paths.length === 0) {
        showToast('无法读取拖入文件的路径', 'error');
        return;
      }
      await handlePaths(paths);
    });

    window.addEventListener('blur', () => {
      dragDepth = 0;
      hideDrag();
    });
  }

  function hasFiles(event) {
    return Boolean(event.dataTransfer && Array.from(event.dataTransfer.types || []).includes('Files'));
  }

  function hideDrag() {
    $('drag-overlay').classList.add('hidden');
    document.querySelectorAll('.dropzone').forEach((zone) => zone.classList.remove('is-drag'));
  }
})();
