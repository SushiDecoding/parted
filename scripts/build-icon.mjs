import { mkdirSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';
import { projectRoot } from './build-java.mjs';

const SIZE = 1024;
const BASE = [28, 28, 30];
const PANEL = [42, 42, 45];
const HIGHLIGHT = [82, 82, 86];
const BLUE = [10, 132, 255];

const ROUNDED_RECTS = [
  { cx: 512, cy: 512, hw: 496, hh: 496, r: 214, color: BASE },
  { cx: 512, cy: 512, hw: 400, hh: 400, r: 168, color: PANEL },
  { cx: 512, cy: 512, hw: 398, hh: 398, r: 166, color: HIGHLIGHT, topOnly: true },
  { cx: 518, cy: 388, hw: 232, hh: 30, r: 30, color: BLUE },
  { cx: 512, cy: 500, hw: 186, hh: 30, r: 30, color: BLUE },
  { cx: 512, cy: 612, hw: 140, hh: 30, r: 30, color: BLUE }
];

function sdRoundRect(x, y, rect) {
  const qx = Math.abs(x - rect.cx) - (rect.hw - rect.r);
  const qy = Math.abs(y - rect.cy) - (rect.hh - rect.r);
  const ax = Math.max(qx, 0);
  const ay = Math.max(qy, 0);
  return Math.hypot(ax, ay) + Math.min(Math.max(qx, qy), 0) - rect.r;
}

function sampleColor(x, y) {
  if (sdRoundRect(x, y, ROUNDED_RECTS[0]) > 0) {
    return null;
  }
  let color = BASE;
  if (sdRoundRect(x, y, ROUNDED_RECTS[1]) <= 0) {
    color = PANEL;
  }
  if (sdRoundRect(x, y, ROUNDED_RECTS[2]) <= 0 && y < 120) {
    color = HIGHLIGHT;
  }
  for (let i = 3; i < ROUNDED_RECTS.length; i++) {
    if (sdRoundRect(x, y, ROUNDED_RECTS[i]) <= 0) {
      color = ROUNDED_RECTS[i].color;
    }
  }
  return color;
}

function render(size, samples = 4) {
  const pixel = Buffer.alloc(size * size * 4);
  const total = samples * samples;
  for (let py = 0; py < size; py++) {
    for (let px = 0; px < size; px++) {
      let r = 0;
      let g = 0;
      let b = 0;
      let hits = 0;
      for (let sy = 0; sy < samples; sy++) {
        for (let sx = 0; sx < samples; sx++) {
          const x = ((px + (sx + 0.5) / samples) / size) * SIZE;
          const y = ((py + (sy + 0.5) / samples) / size) * SIZE;
          const color = sampleColor(x, y);
          if (color) {
            r += color[0];
            g += color[1];
            b += color[2];
            hits++;
          }
        }
      }
      const offset = (py * size + px) * 4;
      if (hits > 0) {
        pixel[offset] = Math.round(r / hits);
        pixel[offset + 1] = Math.round(g / hits);
        pixel[offset + 2] = Math.round(b / hits);
        pixel[offset + 3] = Math.round((hits / total) * 255);
      }
    }
  }
  return pixel;
}

function crc32(buffer) {
  let table = crc32.table;
  if (!table) {
    table = new Int32Array(256);
    for (let n = 0; n < 256; n++) {
      let c = n;
      for (let k = 0; k < 8; k++) {
        c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
      }
      table[n] = c;
    }
    crc32.table = table;
  }
  let crc = -1;
  for (let i = 0; i < buffer.length; i++) {
    crc = table[(crc ^ buffer[i]) & 0xff] ^ (crc >>> 8);
  }
  return (crc ^ -1) >>> 0;
}

function chunk(type, data) {
  const typeBuffer = Buffer.from(type, 'ascii');
  const length = Buffer.alloc(4);
  length.writeUInt32BE(data.length, 0);
  const crc = Buffer.alloc(4);
  crc.writeUInt32BE(crc32(Buffer.concat([typeBuffer, data])), 0);
  return Buffer.concat([length, typeBuffer, data, crc]);
}

function encodePng(size, pixels) {
  const signature = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(size, 0);
  ihdr.writeUInt32BE(size, 4);
  ihdr[8] = 8;
  ihdr[9] = 6;
  ihdr[10] = 0;
  ihdr[11] = 0;
  ihdr[12] = 0;
  const stride = size * 4;
  const raw = Buffer.alloc((stride + 1) * size);
  for (let y = 0; y < size; y++) {
    raw[y * (stride + 1)] = 0;
    pixels.copy(raw, y * (stride + 1) + 1, y * stride, (y + 1) * stride);
  }
  const idat = zlib.deflateSync(raw, { level: 9 });
  return Buffer.concat([
    signature,
    chunk('IHDR', ihdr),
    chunk('IDAT', idat),
    chunk('IEND', Buffer.alloc(0))
  ]);
}

function encodeIco(png256) {
  const header = Buffer.alloc(6);
  header.writeUInt16LE(0, 0);
  header.writeUInt16LE(1, 2);
  header.writeUInt16LE(1, 4);
  const entry = Buffer.alloc(16);
  entry.writeUInt8(0, 0);
  entry.writeUInt8(0, 1);
  entry.writeUInt8(0, 2);
  entry.writeUInt8(0, 3);
  entry.writeUInt16LE(1, 4);
  entry.writeUInt16LE(32, 6);
  entry.writeUInt32LE(png256.length, 8);
  entry.writeUInt32LE(22, 12);
  return Buffer.concat([header, entry, png256]);
}

const buildDir = path.join(projectRoot(), 'build');
mkdirSync(buildDir, { recursive: true });

const png1024 = encodePng(1024, render(1024, 4));
writeFileSync(path.join(buildDir, 'icon.png'), png1024);
const png256 = encodePng(256, render(256, 4));
writeFileSync(path.join(buildDir, 'icon-256.png'), png256);
writeFileSync(path.join(buildDir, 'icon.ico'), encodeIco(png256));
console.log(`图标已生成：${path.join(buildDir, 'icon.png')} / icon.ico`);
