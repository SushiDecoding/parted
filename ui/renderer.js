(() => {
  'use strict';

  const api = window.parted;
  if (!api) {
    document.body.textContent = 'Parted 需要在 Electron 桌面环境中运行。';
    return;
  }

  const $ = (id) => document.getElementById(id);
  const intFormatter = new Intl.NumberFormat('zh-CN');
  const FILE_ICON = '<svg viewBox="0 0 16 16" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.3" stroke-linecap="round" stroke-linejoin="round"><path d="M9 1.5H4.5A1.5 1.5 0 0 0 3 3v10a1.5 1.5 0 0 0 1.5 1.5h7A1.5 1.5 0 0 0 13 13V5.5L9 1.5Z"></path><path d="M9 1.5V5.5H13"></path></svg>';
  const SPLIT_STATUS = {
    idle: ['badge-grey', '待拆分'],
    queued: ['badge-grey', '等待'],
    running: ['badge-blue', '拆分中'],
    done: ['badge-green', '完成'],
    failed: ['badge-red', '失败'],
    cancelled: ['badge-grey', '已取消']
  };

  const state = {
    mode: 'split',
    busy: false,
    backend: { ready: false, error: null },
    split: { files: [], outputDir: '', overwriteAll: false, revealDir: '', currentJobId: '', cancelRequested: false },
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
      case 'PART_CORRUPT':
        return text;
      case 'INSUFFICIENT_SPACE':
        return text;
      case 'CANCELLED':
        return '任务已取消。';
      case 'INVALID_STATE':
        return '任务状态已变化，请重试。';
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
    const fileCount = state.split.files.length;

    $('pick-btn').disabled = !ready || !idle;
    $('pick-btn').textContent = state.mode === 'split'
      ? (fileCount > 0 ? '添加文件…' : '选择文件…')
      : '添加分片…';
    $('start-split').disabled = !ready || !idle || fileCount === 0
      || !sizeInfo.valid || hasSplitConflict();
    $('merge-add').disabled = !ready || !idle;
    $('merge-clear').disabled = !ready || !idle;
    $('split-clear').disabled = !idle;
    $('output-dir-reset').disabled = !idle;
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

    const expanded = await api.expandPaths(unique);
    if (!expanded.ok) {
      showToast(expanded.error.message, 'error');
      return;
    }
    const expandedFiles = expanded.data.files || [];
    const hadDirectory = (expanded.data.directoryRoots || 0) > 0;
    if (expandedFiles.length === 0) {
      showToast(hadDirectory ? '文件夹中没有可处理的文件' : '没有识别到可处理的文件', 'error');
      return;
    }

    const response = await api.inspect(expandedFiles);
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

    if (hadDirectory && state.mode === 'merge') {
      showToast('文件夹中没有找到 .part 分片', 'error');
      return;
    }
    if (regular.length === 0) {
      showToast('没有识别到可拆分的文件', 'error');
      return;
    }
    setMode('split');
    addSplitFiles(regular);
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

    $('split-clear').addEventListener('click', () => {
      if (!state.busy) resetSplit();
    });

    $('choose-dir').addEventListener('click', async () => {
      if (state.busy) return;
      const dir = await api.chooseDir();
      if (dir) {
        state.split.outputDir = dir;
        updateOutputDirDisplay();
      }
    });

    $('output-dir-reset').addEventListener('click', () => {
      if (state.busy) return;
      state.split.outputDir = '';
      updateOutputDirDisplay();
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
    $('split-pause').addEventListener('click', () => toggleJobPause('split'));
    $('split-cancel').addEventListener('click', () => cancelJob('split'));

    $('split-reveal').addEventListener('click', () => {
      if (state.split.revealDir) openOutputDir(state.split.revealDir);
    });
    $('split-reset').addEventListener('click', () => {
      if ($('split-result').dataset.kind === 'error') {
        $('split-result').classList.add('hidden');
        return;
      }
      resetSplit();
    });
  }

  function partCountFor(size, bytes) {
    return size === 0 ? 1 : Math.ceil(size / bytes);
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
    for (const file of state.split.files) {
      if (partCountFor(Number(file.size) || 0, bytes) > 1000000) {
        return { valid: false, bytes, message: `「${file.name}」分片数量过多，请增大分片大小` };
      }
    }
    return { valid: true, bytes, message: '' };
  }

  function hasSplitConflict() {
    if (state.split.files.length < 2 || !state.split.outputDir) return false;
    const names = new Set();
    for (const file of state.split.files) {
      if (names.has(file.name)) return true;
      names.add(file.name);
    }
    return false;
  }

  function updateEstimate() {
    const info = currentPartSize();
    const files = state.split.files;
    let estimate = '';
    let warning = info.message || '';
    if (info.valid && files.length > 0) {
      const total = files.reduce((sum, file) => sum + partCountFor(Number(file.size) || 0, info.bytes), 0);
      estimate = files.length > 1 ? `预计共 ${fmtInt(total)} 个分片` : `预计 ${fmtInt(total)} 个分片`;
    }
    if (!warning && hasSplitConflict()) {
      warning = '多个同名文件将写入同一输出目录，请更改输出目录或移除冲突文件';
    }
    $('size-estimate').textContent = estimate;
    $('split-warning').textContent = warning;
    $('start-split').textContent = files.length > 1 ? `开始拆分（${fmtInt(files.length)} 个文件）` : '开始拆分';
    recomputeButtons();
  }

  function updateOutputDirDisplay() {
    const override = state.split.outputDir;
    let text = '';
    if (override) {
      text = override;
    } else {
      const dirs = [...new Set(state.split.files.map((file) => file.dir).filter(Boolean))];
      if (dirs.length === 1) text = dirs[0];
      else if (dirs.length > 1) text = '各自源文件目录';
      else text = '与源文件相同';
    }
    $('output-dir').textContent = text;
    $('output-dir').title = text;
    $('output-dir-reset').classList.toggle('hidden', !override);
  }

  function fileIcon() {
    const node = el('span', 'file-icon');
    node.innerHTML = FILE_ICON;
    return node;
  }

  function splitStatusBadge(status) {
    const [badgeClass, text] = SPLIT_STATUS[status] || SPLIT_STATUS.idle;
    return el('span', `badge ${badgeClass} file-status`, text);
  }

  function renderSplitFiles() {
    const files = state.split.files;
    const list = $('split-file-list');
    list.replaceChildren();
    for (const file of files) {
      const row = el('div', 'file-row');
      row.append(fileIcon());
      const main = el('div', 'file-main');
      main.append(el('div', 'file-name', file.name));
      const pathNode = el('div', 'mono file-path', file.path);
      pathNode.title = file.path;
      main.append(pathNode);
      row.append(main);
      row.append(el('div', 'mono file-size', fmtBytes(file.size)));
      row.append(splitStatusBadge(file.status));
      const remove = el('button', 'icon-btn icon-btn-lg file-remove', '×');
      remove.type = 'button';
      remove.title = '移除文件';
      remove.setAttribute('aria-label', `移除 ${file.name}`);
      remove.disabled = state.busy;
      remove.addEventListener('click', () => removeSplitFile(file.path));
      row.append(remove);
      list.append(row);
    }
    const totalSize = files.reduce((sum, file) => sum + (Number(file.size) || 0), 0);
    $('split-file-summary').textContent = files.length > 0 ? `${fmtInt(files.length)} 个文件` : '';
    $('split-file-total').textContent = files.length > 0 ? `共 ${fmtBytes(totalSize)}` : '';
    $('split-clear').classList.toggle('hidden', files.length === 0);
    $('split-dropzone').classList.toggle('hidden', files.length > 0);
    $('split-source').classList.toggle('hidden', files.length === 0);
  }

  function resetSplitStatuses() {
    for (const file of state.split.files) {
      file.status = 'idle';
      file.error = '';
      file.result = null;
    }
    state.split.overwriteAll = false;
    state.split.revealDir = '';
  }

  function hideSplitResult() {
    $('split-result').classList.add('hidden');
    $('split-result-list').replaceChildren();
    state.split.revealDir = '';
  }

  function addSplitFiles(files) {
    const existing = new Set(state.split.files.map((file) => file.path));
    let added = 0;
    for (const file of files) {
      if (!file || !file.path || existing.has(file.path)) continue;
      state.split.files.push({
        path: file.path,
        name: file.name || file.path,
        dir: file.dir || '',
        size: Number(file.size) || 0,
        status: 'idle',
        error: '',
        result: null
      });
      existing.add(file.path);
      added++;
    }
    if (added === 0) {
      showToast('这些文件已在拆分列表中', '', 2500);
      return;
    }
    resetSplitStatuses();
    hideSplitResult();
    $('split-job').classList.add('hidden');
    renderSplitFiles();
    updateEstimate();
    updateOutputDirDisplay();
    recomputeButtons();
  }

  function removeSplitFile(path) {
    if (state.busy) return;
    state.split.files = state.split.files.filter((file) => file.path !== path);
    if (state.split.files.length === 0) {
      state.split.outputDir = '';
    }
    resetSplitStatuses();
    hideSplitResult();
    renderSplitFiles();
    updateEstimate();
    updateOutputDirDisplay();
    recomputeButtons();
  }

  function resetSplit() {
    state.split.files = [];
    state.split.outputDir = '';
    state.split.overwriteAll = false;
    state.split.revealDir = '';
    $('split-job').classList.add('hidden');
    hideSplitResult();
    renderSplitFiles();
    updateEstimate();
    updateOutputDirDisplay();
    recomputeButtons();
  }

  function canStartSplit() {
    return state.backend.ready && !state.busy && state.split.files.length > 0
      && currentPartSize().valid && !hasSplitConflict();
  }

  async function startSplit() {
    if (!canStartSplit()) return;
    const files = state.split.files;
    const sizeInfo = currentPartSize();
    const totalBytes = files.reduce((sum, file) => sum + file.size, 0);
    const totalParts = files.reduce((sum, file) => sum + partCountFor(file.size, sizeInfo.bytes), 0);
    let processedBase = 0;
    let partsBase = 0;

    for (const file of files) {
      file.status = 'queued';
      file.error = '';
      file.result = null;
    }
    state.split.overwriteAll = false;
    state.split.revealDir = '';
    state.split.currentJobId = '';
    state.split.cancelRequested = false;
    hideSplitResult();
    renderSplitFiles();
    $('split-job').classList.remove('hidden');
    $('split-job').scrollIntoView({ block: 'nearest' });
    setBusy(true);
    renderSplitBatchProgress(files, -1, null, 0, 0, totalBytes, totalParts);

    try {
      for (let i = 0; i < files.length; i++) {
        if (state.split.cancelRequested) {
          for (let j = i; j < files.length; j++) {
            files[j].status = 'cancelled';
            files[j].error = '已取消';
          }
          break;
        }
        const file = files[i];
        file.status = 'running';
        renderSplitFiles();
        renderSplitBatchProgress(files, i, null, processedBase, partsBase, totalBytes, totalParts);
        const outputDir = state.split.outputDir || file.dir || '';
        let fatal = false;

        try {
          let response = null;
          for (let attempt = 0; attempt < 5; attempt++) {
            response = await api.split({
              sourcePath: file.path,
              partSize: sizeInfo.bytes,
              outputDir,
              overwrite: state.split.overwriteAll
            });
            if (response.ok || response.error.code !== 'BUSY') break;
            await sleep(120);
          }
          if (!response.ok && response.error.code === 'OUTPUT_EXISTS' && !state.split.overwriteAll) {
            const overwrite = await api.confirmOverwrite({
              message: `「${file.name}」的目标分片已存在`,
              detail: `${response.error.message}\n\n覆盖将替换该文件及后续冲突文件的已有分片；取消则跳过此文件。`
            });
            if (overwrite) {
              state.split.overwriteAll = true;
              response = await api.split({
                sourcePath: file.path,
                partSize: sizeInfo.bytes,
                outputDir,
                overwrite: true
              });
            }
          }
          if (!response.ok) {
            file.status = 'failed';
            file.error = response.error.code === 'OUTPUT_EXISTS'
              ? '目标分片已存在，已跳过'
              : explain(response.error.code, response.error.message);
            fatal = response.error.code === 'BUSY';
          } else {
            state.split.currentJobId = response.data.jobId;
            updateJobControls('split', { status: 'running' });
            if (state.split.cancelRequested) {
              await api.jobAction(response.data.jobId, 'cancel');
            }
            const job = await pollJob(response.data.jobId, (current) => {
              renderSplitBatchProgress(files, i, current, processedBase, partsBase, totalBytes, totalParts);
            });
            state.split.currentJobId = '';
            if (job.status === 'success') {
              file.status = 'done';
              file.result = job.result || {};
              partsBase += Number(file.result.partCount) || Number(job.partsWritten) || 0;
            } else if (job.status === 'cancelled') {
              file.status = 'cancelled';
              file.error = '已取消';
              state.split.cancelRequested = true;
              for (let j = i + 1; j < files.length; j++) {
                files[j].status = 'cancelled';
                files[j].error = '已取消';
              }
            } else {
              file.status = 'failed';
              file.error = explain(job.errorCode, job.error);
            }
          }
        } catch (error) {
          file.status = 'failed';
          file.error = error.message || String(error);
          fatal = true;
        }

        processedBase += file.size;
        renderSplitFiles();
        renderSplitBatchProgress(files, i, null, processedBase, partsBase, totalBytes, totalParts);

        if (fatal) {
          for (let j = i + 1; j < files.length; j++) {
            files[j].status = state.split.cancelRequested ? 'cancelled' : 'failed';
            files[j].error = state.split.cancelRequested ? '已取消' : '批量拆分已中止';
          }
          break;
        }
      }
    } finally {
      state.split.currentJobId = '';
      setBusy(false);
      updateJobControls('split', null);
    }

    $('split-job').classList.add('hidden');
    renderSplitFiles();
    renderSplitBatchResult(files, totalBytes);
  }

  function renderSplitBatchProgress(files, index, job, processedBase, partsBase, totalBytes, totalParts) {
    const currentProcessed = job ? Number(job.processedBytes) || 0 : 0;
    const currentParts = job ? Number(job.partsWritten) || 0 : 0;
    const processed = Math.min(totalBytes, processedBase + currentProcessed);
    renderJob('split', {
      totalBytes,
      processedBytes: processed,
      partsWritten: partsBase + currentParts,
      partCount: totalParts
    });
    updateJobControls('split', job);
    if (job && job.status === 'paused') {
      $('split-job-title').textContent = index >= 0 && files[index]
        ? `已暂停 · ${files[index].name}`
        : '已暂停';
    } else if (job && job.status === 'cancelled') {
      $('split-job-title').textContent = '已取消';
    } else if (index >= 0 && files[index]) {
      $('split-job-title').textContent =
        `正在拆分 ${fmtInt(index + 1)}/${fmtInt(files.length)} · ${files[index].name}`;
    } else {
      $('split-job-title').textContent = '准备拆分…';
    }
  }

  function renderSplitBatchResult(files, totalBytes) {
    const successes = files.filter((file) => file.status === 'done');
    const failures = files.filter((file) => file.status === 'failed');
    const cancelled = files.filter((file) => file.status === 'cancelled');
    const allSuccess = failures.length === 0 && cancelled.length === 0;
    const card = $('split-result');

    card.classList.remove('hidden');
    card.dataset.kind = successes.length === 0 ? 'error' : 'success';
    $('split-result-dot').className = 'dot '
      + (allSuccess ? 'dot-green'
        : successes.length > 0 ? 'dot-orange'
          : cancelled.length > 0 && failures.length === 0 ? '' : 'dot-red');

    if (allSuccess) {
      $('split-result-title').textContent = files.length > 1
        ? `拆分完成 · ${fmtInt(files.length)} 个文件`
        : '分片完成';
    } else if (successes.length === 0 && cancelled.length > 0) {
      $('split-result-title').textContent = failures.length > 0
        ? `拆分失败 · ${fmtInt(failures.length)} 失败 / ${fmtInt(cancelled.length)} 已取消`
        : '拆分已取消';
    } else if (cancelled.length > 0) {
      $('split-result-title').textContent =
        `拆分已取消 · ${fmtInt(successes.length)} 成功 / ${fmtInt(cancelled.length)} 已取消`
        + (failures.length > 0 ? ` / ${fmtInt(failures.length)} 失败` : '');
    } else if (successes.length > 0) {
      $('split-result-title').textContent =
        `拆分完成 · ${fmtInt(successes.length)} 成功 / ${fmtInt(failures.length)} 失败`;
    } else {
      $('split-result-title').textContent = '拆分失败';
    }

    const actualParts = successes.reduce(
      (sum, file) => sum + (Number(file.result && file.result.partCount) || 0), 0);
    const lines = [`${fmtInt(files.length)} 个文件 · ${fmtBytes(totalBytes)}`];
    if (allSuccess) {
      lines.push(`共 ${fmtInt(actualParts)} 个分片已写入`);
    } else {
      const details = [];
      if (successes.length > 0) {
        details.push(`${fmtInt(actualParts)} 个分片已写入`);
      }
      if (failures.length > 0) {
        details.push(`${fmtInt(failures.length)} 个文件失败`);
      }
      if (cancelled.length > 0) {
        details.push(`${fmtInt(cancelled.length)} 个文件已取消`);
      }
      lines.push(details.length > 0 ? details.join('；') : '没有文件拆分成功');
    }
    $('split-result-detail').textContent = lines.join('\n');

    const list = $('split-result-list');
    list.replaceChildren();
    for (const file of files) {
      list.append(renderSplitResultRow(file));
    }

    const dirs = [...new Set(successes
      .map((file) => (file.result && file.result.outputDir) || file.dir)
      .filter(Boolean))];
    state.split.revealDir = dirs.length === 1 ? dirs[0] : '';
    $('split-reveal').classList.toggle('hidden', !state.split.revealDir);
    $('split-reset').textContent = successes.length > 0 ? '拆分其他文件' : '返回';
    card.scrollIntoView({ block: 'nearest' });
  }

  function renderSplitResultRow(file) {
    const row = el('div', 'result-file-row');
    const dotClass = file.status === 'done' ? 'dot-green'
      : file.status === 'cancelled' ? '' : 'dot-red';
    row.append(el('span', 'dot' + (dotClass ? ` ${dotClass}` : '')));
    const main = el('div', 'result-file-main');
    main.append(el('div', 'result-file-name', file.name));

    if (file.status === 'done') {
      const result = file.result || {};
      main.append(el('div', 'result-file-meta',
        `${fmtInt(result.partCount || 0)} 个分片 · ${fmtBytes(file.size)} · ${result.outputDir || file.dir || ''}`));
      const hashLine = el('div', 'result-file-hash');
      hashLine.append(el('span', 'label', 'SHA-256'));
      hashLine.append(el('span', 'mono hash', result.sha256 || ''));
      const copy = el('button', 'icon-btn', '⧉');
      copy.type = 'button';
      copy.title = '复制 SHA-256';
      copy.setAttribute('aria-label', '复制 SHA-256');
      copy.addEventListener('click', () => copyHash(result.sha256));
      hashLine.append(copy);
      main.append(hashLine);
      row.append(main);
      const open = el('button', 'btn btn-quiet btn-sm', '目录');
      open.type = 'button';
      open.title = '在文件夹中显示';
      open.addEventListener('click', () => openOutputDir(result.outputDir || file.dir));
      row.append(open);
    } else if (file.status === 'cancelled') {
      main.append(el('div', 'result-file-meta', '已取消'));
      row.append(main);
    } else {
      main.append(el('div', 'result-file-meta is-error', file.error || '拆分失败'));
      row.append(main);
    }
    return row;
  }

  async function openOutputDir(dir) {
    if (!dir) return;
    const result = await api.openPath(dir);
    if (!result.ok) showToast(result.error.message, 'error');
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
    $('merge-pick-dir').addEventListener('click', pickMergeDirectory);
    $('merge-pick-dir-empty').addEventListener('click', pickMergeDirectory);
    $('merge-pause').addEventListener('click', () => toggleJobPause('merge'));
    $('merge-cancel').addEventListener('click', () => cancelJob('merge'));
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
    $('merge-empty-actions').classList.remove('hidden');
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
    $('merge-empty-actions').classList.add('hidden');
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
    if (group.missing.length > 0) {
      const pick = el('button', 'btn btn-secondary group-pick', '选择缺少分片…');
      pick.type = 'button';
      pick.addEventListener('click', async () => {
        if (state.busy) return;
        const paths = await api.openFiles('merge', { defaultDir: group.dir });
        if (paths.length > 0) {
          addMergePaths(paths);
          await refreshMerge();
        }
      });
      actions.append(pick);
    }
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
    state.merge.jobId = '';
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
      state.merge.jobId = '';
      updateJobControls('merge', null);
      finishMergeError(response.error.message, response.error.code);
      return;
    }

    state.merge.jobId = response.data.jobId;
    state.merge.result = null;
    $('merge-job').classList.remove('hidden');
    $('merge-job').scrollIntoView({ block: 'nearest' });
    renderJob('merge', {
      status: 'running',
      totalBytes: response.data.totalBytes,
      processedBytes: 0,
      partsWritten: 0,
      partCount: response.data.partCount
    });
    await trackMergeJob(response.data.jobId);
  }

  function resetMerge() {
    state.merge.paths = [];
    state.merge.data = null;
    state.merge.jobId = null;
    state.merge.result = null;
    state.merge.resultPath = '';
    renderMergeEmpty();
  }

  async function pickMergeDirectory() {
    if (state.busy || !state.backend.ready) return;
    const dir = await api.chooseDir({ title: '选择包含 .part 分片的目录' });
    if (!dir) return;
    const expanded = await api.expandPaths([dir]);
    if (!expanded.ok) {
      showToast(expanded.error.message, 'error');
      return;
    }
    const parts = (expanded.data.files || []).filter((file) => file.toLowerCase().endsWith('.part'));
    if (parts.length === 0) {
      showToast('该目录中没有 .part 分片', 'error');
      return;
    }
    setMode('merge');
    addMergePaths(parts);
    await refreshMerge();
  }

  function activeJobId(kind) {
    return kind === 'split' ? state.split.currentJobId : state.merge.jobId;
  }

  async function toggleJobPause(kind) {
    const id = activeJobId(kind);
    if (!id) return;
    const button = $(`${kind}-pause`);
    const action = button.textContent === '继续' ? 'resume' : 'pause';
    const response = await api.jobAction(id, action);
    if (!response.ok) {
      showToast(response.error.message, 'error');
      return;
    }
    updateJobControls(kind, response.data);
  }

  async function cancelJob(kind) {
    if (kind === 'split') {
      state.split.cancelRequested = true;
      $('split-cancel').disabled = true;
      const id = state.split.currentJobId;
      if (id) {
        const response = await api.jobAction(id, 'cancel');
        if (!response.ok && response.error.code !== 'INVALID_STATE') {
          showToast(response.error.message, 'error');
        }
      }
      return;
    }
    const id = state.merge.jobId;
    if (!id) return;
    const response = await api.jobAction(id, 'cancel');
    if (!response.ok && response.error.code !== 'INVALID_STATE') {
      showToast(response.error.message, 'error');
    } else if (response.ok) {
      updateJobControls('merge', response.data);
    }
  }

  function updateJobControls(kind, job) {
    const pause = $(`${kind}-pause`);
    const cancel = $(`${kind}-cancel`);
    const dot = $(`${kind}-job-dot`);
    if (!pause || !cancel) return;
    const active = Boolean(job && (job.status === 'running' || job.status === 'paused'));
    pause.disabled = !active;
    pause.textContent = job && job.status === 'paused' ? '继续' : '暂停';
    cancel.disabled = kind === 'split'
      ? (!(active || state.busy) || state.split.cancelRequested)
      : !active;
    if (dot) {
      dot.className = 'dot ' + (job && job.status === 'paused' ? 'dot-orange'
        : job && job.status === 'cancelled' ? 'dot-red' : 'dot-blue');
    }
  }

  /* ---------- jobs ---------- */

  function renderJob(kind, job) {
    const isSplit = kind === 'split';
    const prefix = isSplit ? 'split' : 'merge';
    const total = Number(job.totalBytes) || 0;
    const processed = Number(job.processedBytes) || 0;
    const percent = total > 0 ? Math.min(100, (processed / total) * 100) : 0;
    const paused = job.status === 'paused';
    const cancelled = job.status === 'cancelled';
    let title;
    if (isSplit) {
      title = paused ? '已暂停' : '正在拆分…';
    } else {
      title = paused ? '已暂停' : cancelled ? '已取消' : '正在合并并校验 SHA-256…';
    }

    $(`${prefix}-job-title`).textContent = title;
    $(`${prefix}-job-pct`).textContent = `${percent.toFixed(1)}%`;
    $(`${prefix}-progress`).style.transform = `scaleX(${percent / 100})`;
    $(`${prefix}-processed`).textContent = fmtBytes(processed);
    $(`${prefix}-parts`).textContent = `${fmtInt(job.partsWritten || 0)} / ${fmtInt(job.partCount || 0)}`;
    $(`${prefix}-total`).textContent = fmtBytes(total);
    updateJobControls(kind, job);
  }

  async function pollJob(jobId, onUpdate) {
    while (true) {
      const response = await api.job(jobId);
      if (!response.ok) {
        throw new Error(explain(response.error.code, response.error.message));
      }
      const job = response.data;
      if (typeof onUpdate === 'function') {
        onUpdate(job);
      }
      if (job.status === 'success' || job.status === 'error' || job.status === 'cancelled') {
        return job;
      }
      await sleep(280);
    }
  }

  async function trackMergeJob(jobId) {
    try {
      const job = await pollJob(jobId, (current) => renderJob('merge', current));
      if (job.status === 'success') {
        finishMergeSuccess(job);
      } else if (job.status === 'cancelled') {
        finishMergeCancelled();
      } else {
        finishMergeError(job.error, job.errorCode);
      }
    } catch (error) {
      finishMergeError(error.message);
    } finally {
      state.merge.jobId = '';
      setBusy(false);
      updateJobControls('merge', null);
    }
  }

  function finishMergeSuccess(job) {
    const result = job.result || {};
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

  function finishMergeCancelled() {
    state.merge.jobId = null;
    $('merge-job').classList.add('hidden');
    $('merge-result').classList.remove('hidden');
    $('merge-result').dataset.kind = 'error';
    $('merge-result-dot').className = 'dot';
    $('merge-result-title').textContent = '合并已取消';
    $('merge-result-detail').textContent = '未完成的输出文件已删除。';
    $('merge-hash-row').classList.add('hidden');
    $('merge-reveal').classList.add('hidden');
    $('merge-reset').textContent = '返回';
    $('merge-result').scrollIntoView({ block: 'nearest' });
  }

  function finishMergeError(message, code) {
    const detail = explain(code, message);
    state.merge.jobId = null;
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
