const { spawn } = require('node:child_process');
const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');

class Backend {
  constructor({ isPackaged, resourcesPath, appRoot, onStatus }) {
    this.isPackaged = isPackaged;
    this.resourcesPath = resourcesPath;
    this.appRoot = appRoot;
    this.onStatus = typeof onStatus === 'function' ? onStatus : () => {};
    this.token = '';
    this.port = 0;
    this.proc = null;
    this.stderr = '';
    this.stopping = false;
    this.ready = false;
  }

  resolvePaths() {
    let java;
    let jar;
    if (this.isPackaged) {
      const bundled = path.join(this.resourcesPath, 'runtime', 'bin',
        process.platform === 'win32' ? 'java.exe' : 'java');
      java = fs.existsSync(bundled) ? bundled : 'java';
      jar = path.join(this.resourcesPath, 'parted-core.jar');
    } else {
      java = process.env.PARTED_JAVA || 'java';
      jar = path.join(this.appRoot, 'core', 'build', 'parted-core.jar');
    }
    if (!fs.existsSync(jar)) {
      throw new Error(`找不到 Java 核心程序：${jar}\n请先运行 npm run build:java`);
    }
    return { java, jar };
  }

  async start() {
    const { java, jar } = this.resolvePaths();
    this.token = crypto.randomBytes(24).toString('hex');
    this.stopping = false;
    this.proc = spawn(java, ['-jar', jar, '--port', '0', '--token', this.token], {
      windowsHide: true,
      stdio: ['ignore', 'pipe', 'pipe']
    });
    this.proc.stderr.on('data', (chunk) => {
      this.stderr = (this.stderr + chunk.toString()).slice(-6000);
      console.error('[java]', chunk.toString().trim());
    });
    this.proc.on('error', (error) => {
      console.error('[java spawn]', error);
    });
    this.proc.on('exit', (code, signal) => {
      if (this.stopping) {
        return;
      }
      if (this.ready) {
        this.ready = false;
        const tail = this.stderr.split('\n').filter(Boolean).slice(-4).join('\n');
        this.onStatus({ ready: false, error: `核心服务已退出（${code ?? signal}）${tail ? '\n' + tail : ''}` });
      }
    });

    this.port = await new Promise((resolve, reject) => {
      let buffer = '';
      let settled = false;
      const finish = (fn, value) => {
        if (settled) return;
        settled = true;
        clearTimeout(timer);
        this.proc.stdout.off('data', onData);
        fn(value);
      };
      const timer = setTimeout(() => {
        const tail = this.stderr.trim();
        finish(reject, new Error(`核心服务启动超时${tail ? '：\n' + tail : ''}`));
      }, 20000);
      const onData = (chunk) => {
        buffer += chunk.toString();
        let index;
        while ((index = buffer.indexOf('\n')) >= 0) {
          const line = buffer.slice(0, index).trim();
          buffer = buffer.slice(index + 1);
          if (line.startsWith('PORT=')) {
            const port = Number(line.slice(5));
            if (!Number.isInteger(port) || port <= 0) {
              finish(reject, new Error(`核心服务返回了无效端口：${line}`));
              return;
            }
            finish(resolve, port);
            return;
          }
          if (line && !line.startsWith('TOKEN=')) {
            console.log('[java]', line);
          }
        }
      };
      this.proc.stdout.on('data', onData);
      this.proc.on('error', (error) => {
        finish(reject, new Error(`无法启动 Java 核心服务：${error.message}`));
      });
      this.proc.on('exit', (code) => {
        const tail = this.stderr.trim();
        finish(reject, new Error(`核心服务启动失败（${code}）${tail ? '：\n' + tail : ''}`));
      });
    });

    await this.waitHealthy();
    this.ready = true;
  }

  async waitHealthy() {
    const deadline = Date.now() + 15000;
    let lastError = null;
    while (Date.now() < deadline) {
      try {
        await this.request('GET', '/api/health');
        return;
      } catch (error) {
        lastError = error;
        await new Promise((resolve) => setTimeout(resolve, 150));
      }
    }
    throw lastError || new Error('核心服务健康检查失败');
  }

  async request(method, pathname, { query, body } = {}) {
    if (!this.port) {
      throw new Error('核心服务尚未就绪');
    }
    const url = new URL(`http://127.0.0.1:${this.port}${pathname}`);
    if (query) {
      for (const [key, value] of Object.entries(query)) {
        if (value !== undefined && value !== null && value !== '') {
          url.searchParams.set(key, String(value));
        }
      }
    }
    let response;
    try {
      response = await fetch(url, {
        method,
        headers: { 'X-Parted-Token': this.token },
        body
      });
    } catch (error) {
      throw new Error(`无法连接核心服务：${error.message}`);
    }
    const text = await response.text();
    let data = {};
    if (text) {
      try {
        data = JSON.parse(text);
      } catch {
        data = {};
      }
    }
    if (!response.ok) {
      const error = new Error(data.error || `请求失败（HTTP ${response.status}）`);
      error.code = data.code || 'HTTP_ERROR';
      error.status = response.status;
      throw error;
    }
    return data;
  }

  stop() {
    this.stopping = true;
    this.ready = false;
    if (this.proc && !this.proc.killed) {
      try {
        this.proc.kill();
      } catch {
        // process already gone
      }
    }
  }
}

module.exports = { Backend };
