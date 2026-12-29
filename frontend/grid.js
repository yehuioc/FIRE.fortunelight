/* ============================================
   人生方格 Canvas 引擎 + 仪式音
   [POS] frontend/grid.js — 渲染 / 持续追焦 / 钟磬·冥音合成
   [INPUT] DOM canvas#grid · state { total_cells, lit_count, overflow } · audio (optional)
   [OUTPUT] window.LifeGrid · window.Starfield · window.RitualAudio
   [设计依据] 设计方案.md · 每次登记都能看见时间变化
   ============================================ */

(() => {
  'use strict';

  // ---------- 色板（与 CSS tokens 对齐） ----------
  const C = {
    bg:        '#0a0a12',
    past:      '#191b26',  // 已度过 · 纯过去（无记账覆盖）
    tracked:   '#80563b',  // 已度过且已纳入记账 · 暖灰金
    unlit:     '#3c4a60',
    unlitDim:  '#1f1f2c',
    asset:     '#9cc3ff',  // 起始资产带来的自由 · 月光银蓝
    assetSoft: '#c0d8ff',  // 资产 highlight
    gold:      '#ffd166',  // 净储蓄带来的自由 · 金色
    goldWarm:  '#ff8b3d',
    goldBloom: '#fff4d6',
    ember:     '#ff5e3a',
    ash:       '#5a4030',
  };

  // ---------- 工具 ----------
  const easeOutQuart = t => 1 - Math.pow(1 - t, 4);
  const lerp = (a, b, t) => a + (b - a) * t;
  const prefersReducedMotion = () => window.matchMedia('(prefers-reduced-motion: reduce)').matches;
  const hexToRgb = h => { const n = parseInt(h.slice(1), 16); return [(n>>16)&255,(n>>8)&255,n&255]; };
  // 颜色按数组返回 · 便于多次混合
  const mixArr = (a, b, t) => [
    Math.round(lerp(a[0], b[0], t)),
    Math.round(lerp(a[1], b[1], t)),
    Math.round(lerp(a[2], b[2], t)),
  ];
  const toRgb = a => `rgb(${a[0]},${a[1]},${a[2]})`;

  const IGNITE_MS = 480;
  const EXTINGUISH_MS = 650;
  const FOLLOW_RATE = 15;
  const CAMERA_SETTLE_MS = 270;
  const SPARK_COUNT = 28;

  // 每格之间的触发间隔（鼓点感）
  const intervalFor = (delta) => {
    if (delta <= 3) return 155;
    if (delta <= 8) return 110;
    return 65;
  };

  // 单格音量（自适应 · 大 delta 时降低避免叠加爆音）
  const audioVolumePer = (delta) => {
    if (delta <= 3)   return 0.34;
    if (delta <= 10)  return 0.24;
    if (delta <= 30)  return 0.15;
    if (delta <= 100) return 0.085;
    if (delta <= 400) return 0.045;
    return 0.025;
  };

  // 缩放档位 · delta 越大用稍低 scale 留出周边视野
  const pickScale = (delta) => {
    if (delta >= 500) return 3.6;
    if (delta >= 100) return 5;
    if (delta >= 30)  return 7;
    if (delta >= 10)  return 8.5;
    return 10;
  };

  // ---------- 单格微动画 · 三轴共用同一 envelope · 同步绽放与收敛 ----------
  // envelope: attack 0.10 短脉冲 → release 0.90 慢回落 · color / halo / scale 同步
  const envelope = (t, attack, releaseExp) => {
    if (t >= 1) return 0;
    if (t < attack) return easeOutQuart(t / attack);
    return Math.pow(1 - (t - attack) / (1 - attack), releaseExp);
  };

  // ignite: 颜色单调 unlit→gold（不回退）· halo / scale 走 envelope 脉冲
  // 关键修复：颜色路径不再绑定 envelope，避免 release 期格子退回暗色造成"重复点亮"错觉
  const igniteFrame = (t, C, RGB) => {
    if (t >= 1) return { color: C.gold, halo: 0.08, scale: 1.0 };
    const env = envelope(t, 0.10, 1.4);
    // 颜色：22% 时间内单调 ramp 到 gold，之后稳态保持
    // ⚠ clamp 必须在 easing 输入端 · easeOutQuart 对 x>1 返回负值，会导致 RGB 跑黑
    const colorT = easeOutQuart(Math.min(1, t / 0.22));
    let c = mixArr(RGB.unlit, RGB.gold, colorT);
    // 白金闪光只落在本次点亮的灯上，随后回到稳定金色。
    c = mixArr(c, RGB.goldBloom, env * env);
    return { color: toRgb(c), halo: env * 0.72, scale: 1 + env * 0.28 };
  };

  // 熄灭时逐格闪一次橘红，再褪成灰烬与暗格。
  const extinguishFrame = (t, C, RGB) => {
    if (t >= 1) return { color: C.unlit, halo: 0, scale: 1 };
    const env = envelope(t, 0.18, 1.4);
    let c;
    if (t < 0.18) {
      c = mixArr(RGB.gold, RGB.ember, easeOutQuart(t / 0.18));
    } else if (t < 0.65) {
      c = mixArr(RGB.ember, RGB.ash, (t - 0.18) / 0.47);
    } else {
      c = mixArr(RGB.ash, RGB.unlit, easeOutQuart((t - 0.65) / 0.35));
    }
    return { color: toRgb(c), halo: env * 0.30, scale: 1 + env * 0.10 };
  };

  // ============================================
  // RitualAudio · Web Audio 合成
  //   ignite: inharmonic 钟磬般高频和谐衰减
  //   extinguish: 低频冥音 · 长 decay
  // ============================================
  class RitualAudio {
    constructor() {
      this.ctx = null;
      this.master = null;
      this.muted = false;
    }
    ensure() {
      if (!this.ctx) {
        const Ctx = window.AudioContext || window.webkitAudioContext;
        if (!Ctx) return null;
        this.ctx = new Ctx();
        this.master = this.ctx.createGain();
        this.master.gain.value = 1.0;
        this.master.connect(this.ctx.destination);
      }
      if (this.ctx.state === 'suspended') this.ctx.resume();
      return this.ctx;
    }
    setMuted(m) { this.muted = !!m; }

    /** 钟磬：基频 + 非整数比 partials · exponential decay */
    ignite(volume = 0.18) {
      if (this.muted) return;
      const ctx = this.ensure();
      if (!ctx) return;
      const now = ctx.currentTime;
      const base = 880 * (1 + (Math.random() - 0.5) * 0.04);
      const partials = [
        { r: 1.00, g: 1.00, d: 1.6 },
        { r: 2.76, g: 0.50, d: 1.0 },
        { r: 5.40, g: 0.22, d: 0.6 },
        { r: 8.93, g: 0.10, d: 0.32 },
      ];
      for (const p of partials) {
        const osc = ctx.createOscillator();
        const gain = ctx.createGain();
        osc.type = 'sine';
        osc.frequency.value = base * p.r;
        gain.gain.setValueAtTime(0, now);
        gain.gain.linearRampToValueAtTime(volume * p.g, now + 0.006);
        gain.gain.exponentialRampToValueAtTime(0.00012, now + p.d);
        osc.connect(gain).connect(this.master);
        osc.start(now);
        osc.stop(now + p.d + 0.05);
      }
    }

    /** 彩蛋大和弦：C5 E5 G5 C6 同步起，每音叠加 inharmonic partials，4.5 秒长 sustain */
    celebrateChord(volume = 0.32) {
      if (this.muted) return;
      const ctx = this.ensure();
      if (!ctx) return;
      const now = ctx.currentTime;
      // 大三和弦：C5 + E5 + G5 + C6（C major）
      const notes = [523.25, 659.25, 783.99, 1046.5];
      const partials = [
        { r: 1.00, g: 0.40, d: 4.8 },
        { r: 2.00, g: 0.22, d: 3.2 },
        { r: 3.01, g: 0.12, d: 2.0 },
        { r: 5.40, g: 0.06, d: 1.2 },
      ];
      for (const base of notes) {
        for (const p of partials) {
          const osc = ctx.createOscillator();
          const gain = ctx.createGain();
          osc.type = 'sine';
          osc.frequency.value = base * p.r;
          gain.gain.setValueAtTime(0, now);
          gain.gain.linearRampToValueAtTime(volume * p.g, now + 0.10);
          gain.gain.exponentialRampToValueAtTime(0.00012, now + p.d);
          osc.connect(gain).connect(this.master);
          osc.start(now);
          osc.stop(now + p.d + 0.05);
        }
      }
      // 紧随而至的低频锚铃 · C3 给整体提供厚重的"地基"
      const bell = ctx.createOscillator();
      const bellGain = ctx.createGain();
      bell.type = 'triangle';
      bell.frequency.value = 130.81;
      bellGain.gain.setValueAtTime(0, now);
      bellGain.gain.linearRampToValueAtTime(volume * 0.55, now + 0.12);
      bellGain.gain.exponentialRampToValueAtTime(0.0001, now + 5.0);
      bell.connect(bellGain).connect(this.master);
      bell.start(now);
      bell.stop(now + 5.1);
    }

    /** 冥音：低频 + 八度低 + 不和谐 1.59 倍 · 厚重温和 */
    extinguish(volume = 0.20) {
      if (this.muted) return;
      const ctx = this.ensure();
      if (!ctx) return;
      const now = ctx.currentTime;
      const base = 220 * (1 + (Math.random() - 0.5) * 0.05);
      // 主基音用 triangle 增加质感，余 sine
      const partials = [
        { r: 1.00,  g: 1.00, d: 1.4, t: 'triangle' },
        { r: 0.50,  g: 0.55, d: 1.8, t: 'sine' },
        { r: 1.59,  g: 0.35, d: 0.9, t: 'sine' },
      ];
      for (const p of partials) {
        const osc = ctx.createOscillator();
        const gain = ctx.createGain();
        osc.type = p.t;
        osc.frequency.value = base * p.r;
        gain.gain.setValueAtTime(0, now);
        gain.gain.linearRampToValueAtTime(volume * p.g, now + 0.008);
        gain.gain.exponentialRampToValueAtTime(0.00012, now + p.d);
        osc.connect(gain).connect(this.master);
        osc.start(now);
        osc.stop(now + p.d + 0.05);
      }
    }
  }
  window.RitualAudio = RitualAudio;

  // ============================================
  // LifeGrid 主类
  // ============================================
  class LifeGrid {
    constructor(canvas, audio = null) {
      this.canvas = canvas;
      this.ctx = canvas.getContext('2d');
      if (!this.ctx) throw new Error('Canvas 2D unavailable');
      this.dpr = Math.min(window.devicePixelRatio || 1, 2);
      this.audio = audio;
      this.totalCells = 0;
      this.futureCells = 0;
      this.pastCells = 0;       // 已度过天数（show_past 关闭时为 0）
      this.registered = new Set();
      this.litCount = 0;        // 未来格中已点亮总数 = assetLit + incomeLit
      this.assetLit = 0;        // 起始资产带来的自由格数（在 income 之前）
      this.incomeLit = 0;       // 净储蓄带来的自由格数
      this.overflow = 0;
      this.cols = 1;
      this.rows = 0;
      this.cellSize = 4;
      this.gap = 0;
      this.padding = 18;
      this.grid = { w: 0, h: 0, x: 0, y: 0 };
      this.camera       = { scale: 1, tx: 0, ty: 0 };
      this.cameraTarget = { scale: 1, tx: 0, ty: 0 };
      this.lastTick = performance.now();
      this.animations = new Map();
      this.rafId = null;
      this.bound = false;
      this.paused = true;
      this.userZoom = 1.0;       // 用户滚轮缩放
      this.setTheme('midnight');
    }

    pause() {
      this.paused = true;
      if (this.rafId !== null) cancelAnimationFrame(this.rafId);
      this.rafId = null;
    }
    resume() {
      this.paused = false;
      this.lastTick = performance.now();
      this.invalidate();
    }

    mount() {
      if (this.bound) return;
      this.bound = true;
      this.resize();
      this.resume();
    }

    setData({ total_cells, lit_count, overflow, past_cells, future_cells, asset_lit, income_lit, registration_days = [] }) {
      const changed = this.totalCells !== total_cells || this.pastCells !== (past_cells || 0) || this.litCount !== (lit_count || 0);
      this.totalCells = total_cells || 0;
      this.pastCells = past_cells || 0;
      this.registered = new Set(registration_days.filter(d => d.age > 0 && d.age <= this.pastCells)
        .map(d => this.pastCells - d.age));
      this.futureCells = future_cells ?? this.totalCells;
      this.assetLit = Math.min(asset_lit || 0, this.futureCells);
      this.incomeLit = Math.min(income_lit || 0, Math.max(0, this.futureCells - this.assetLit));
      this.litCount = Math.min(lit_count || 0, this.futureCells);
      this.overflow = overflow || 0;
      if (changed) this.relayout();
      this.invalidate();
    }

    resize() {
      const rect = this.canvas.parentElement.getBoundingClientRect();
      if (!rect.width || !rect.height || (this.cssW === rect.width && this.cssH === rect.height)) return;
      this.canvas.width  = Math.floor(rect.width  * this.dpr);
      this.canvas.height = Math.floor(rect.height * this.dpr);
      this.canvas.style.width  = rect.width  + 'px';
      this.canvas.style.height = rect.height + 'px';
      this.cssW = rect.width;
      this.cssH = rect.height;
      this.relayout();
      if (this.focusCell !== null && this.focusCell !== undefined) {
        this.setCameraToCell(this.focusCell, this.cameraTarget.scale);
      }
      this.invalidate();
    }

    // Use one map in the card, expanded view, overview and registration animation.
    // Its proportions depend only on the number of days, never on screen size or zoom.
    relayout() {
      if (!this.totalCells || !this.cssW) return;
      const count = this.totalCells;
      this.cols = Math.min(count, Math.ceil(Math.sqrt(count * 16 / 9)));
      this.rows = Math.ceil(count / this.cols);
      const inset = this.viewport ? 12 : this.padding;
      this.fitPitch = Math.min(48, Math.max(1,this.cssW-2*inset)/this.cols,
                                   Math.max(1,this.cssH-2*inset)/this.rows);
      const view = this.viewport;
      if (!view || view.mode === 'all') {
        this.sizeGrid(this.fitPitch);
        this.grid.x = (this.cssW - this.grid.w)/2;
        this.grid.y = (this.cssH - this.grid.h)/2;
        this.reportView();
        return;
      }
      if (view.mode === 'manual') {
        const center = view.center;
        this.sizeGrid(Math.max(view.pitch, this.fitPitch));
        this.grid.x = this.cssW/2 - center.x * this.pitch;
        this.grid.y = this.cssH/2 - center.y * this.pitch;
        this.clampView();
        return;
      }
      this.sizeGrid(Math.max(view.expanded ? 22 : 17, this.fitPitch));
      const today = Math.min(this.pastCells, count - 1);
      const end = Math.min(count - 1, today + Math.max(0, this.litCount - 1));
      const a = this.cellCenter(today), b = this.cellCenter(end);
      const fits = Math.abs(a.cx-b.cx) + 2*this.pitch <= this.cssW &&
                   Math.abs(a.cy-b.cy) + 2*this.pitch <= this.cssH;
      const focus = view.mode === 'end' ? b : fits ? {cx:(a.cx+b.cx)/2,cy:(a.cy+b.cy)/2} : a;
      const align = (size, extent, center) => extent <= size-24 ? (size-extent)/2
        : Math.max(size-extent-12,Math.min(12,size/2-center));
      this.grid.x = align(this.cssW,this.grid.w,focus.cx);
      this.grid.y = align(this.cssH,this.grid.h,focus.cy);
      this.reportView();
    }

    sizeGrid(pitch) {
      this.pitch = pitch;
      this.gap = pitch * .16;
      this.cellSize = pitch - this.gap;
      this.grid = {w:this.cols*pitch-this.gap,h:this.rows*pitch-this.gap,x:0,y:0};
    }

    cellRect(idx) {
      const col = idx % this.cols;
      const row = (idx / this.cols) | 0;
      const x = this.grid.x + col * (this.cellSize + this.gap);
      const y = this.grid.y + row * (this.cellSize + this.gap);
      return { x, y, w: this.cellSize, h: this.cellSize };
    }

    /** 根据 litCount 和 assetLit 上限，自洽 incomeLit · 用于动画推进时保持 drawGrid 分段正确 */
    _syncLitSegments() {
      if (this.litCount <= this.assetLit) {
        // litCount 已收缩到 asset 段内 · asset 缩短
        this.assetLit = this.litCount;
        this.incomeLit = 0;
      } else {
        this.incomeLit = this.litCount - this.assetLit;
      }
    }
    cellCenter(idx) {
      const r = this.cellRect(idx);
      return { cx: r.x + r.w / 2, cy: r.y + r.h / 2 };
    }

    // ---------- camera 追焦 ----------
    setCameraToCell(idx, scale) {
      this.focusCell = idx;
      const { cx, cy } = this.cellCenter(idx);
      const centerX = this.cssW / 2;
      const centerY = this.cssH / 2;
      this.cameraTarget = { scale, tx: scale * (centerX - cx), ty: scale * (centerY - cy) };
    }
    resetCamera() {
      this.focusCell = null;
      this.cameraTarget = { scale: 1, tx: 0, ty: 0 };
    }
    cameraConverged() {
      return Math.abs(this.camera.scale - this.cameraTarget.scale * this.userZoom) < 0.003
          && Math.abs(this.camera.tx    - this.cameraTarget.tx    * this.userZoom) < 0.4
          && Math.abs(this.camera.ty    - this.cameraTarget.ty    * this.userZoom) < 0.4;
    }

    // ---------- 主循环 ----------
    invalidate() {
      if (this.paused || this.rafId !== null || document.hidden) return;
      this.rafId = requestAnimationFrame(now => {
        this.rafId = null;
        const dt = Math.min(0.05, (now - this.lastTick) / 1000);
        this.lastTick = now;
        const k = 1 - Math.exp(-FOLLOW_RATE * dt);
        const targetScale = this.cameraTarget.scale * this.userZoom;
        this.camera.scale = lerp(this.camera.scale, targetScale, k);
        this.camera.tx    = lerp(this.camera.tx,    this.cameraTarget.tx * this.userZoom,    k);
        this.camera.ty    = lerp(this.camera.ty,    this.cameraTarget.ty * this.userZoom,    k);

        try {
          this.draw(now);
        } catch (error) {
          if (!this.onDrawError) throw error;
          this.onDrawError(error);
          return;
        }
        if (!this.cameraConverged()) this.invalidate();
      });
    }

    // ---------- 绘制 ----------
    draw(now) {
      const { ctx, dpr, colors } = this;
      ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
      ctx.fillStyle = colors.bg;
      ctx.fillRect(0, 0, this.cssW, this.cssH);

      const { scale, tx, ty } = this.camera;
      const cx = this.cssW / 2;
      const cy = this.cssH / 2;
      ctx.setTransform(dpr * scale, 0, 0, dpr * scale, dpr * (cx - cx * scale + tx), dpr * (cy - cy * scale + ty));

      this.drawGrid(ctx);
      this.drawAnimating(ctx, now);
      this.drawToday(ctx); // today 高亮恒在最上层
      this.drawImpact(ctx, now);
      if (this.viewport && this.litCount > 1 && this.cellSize >= 4) {
        const r = this.cellRect(this.pastCells + this.litCount - 1);
        ctx.strokeStyle = this.colors.goldBloom;
        ctx.lineWidth = 1.5;
        ctx.strokeRect(r.x-1,r.y-1,r.w+2,r.h+2);
      }
    }

    drawGrid(ctx) {
      const C = this.colors;
      const total = this.totalCells;
      if (!total) return;
      const cell = this.cellSize;
      const step = cell + this.gap;
      const past = this.pastCells;
      const assetEnd = past + this.assetLit;
      const incomeEnd = assetEnd + this.incomeLit;
      const animating = this.animations;

      // Mark only actual write dates. Imported purchases can be months older.
      this._fillRange(ctx, C.past, 0, past, step, cell, this.registered);
      if (this.registered.size) {
        ctx.fillStyle = C.tracked;
        ctx.beginPath();
        for (const i of this.registered) {
          const r = this.cellRect(i);
          ctx.rect(r.x, r.y, cell, cell);
        }
        ctx.fill();
      }
      // ③ 起始资产自由（月光银蓝） · idx [past, assetEnd)
      if (this.assetLit > 0) {
        this._fillRange(ctx, C.asset, past, assetEnd, step, cell, animating);
      }
      // ④ 净储蓄自由（金色） · idx [assetEnd, incomeEnd)
      if (this.incomeLit > 0) {
        this._fillRange(ctx, C.gold, assetEnd, incomeEnd, step, cell, animating);
      }
      // ⑤ 未点亮未来 · idx [incomeEnd, total)
      this._fillRange(ctx, C.unlit, incomeEnd, total, step, cell, animating);

      // 已点亮区域全局柔光（远景）
      const lit = this.litCount;
      if (lit > 0 && this.camera.scale < 2.0 && incomeEnd > past) {
        const last = this.cellRect(Math.min(incomeEnd - 1, total - 1));
        const first = this.cellRect(past);
        const g = ctx.createLinearGradient(0, first.y, 0, last.y + last.h);
        g.addColorStop(0, 'rgba(255, 209, 102, 0.04)');
        g.addColorStop(1, 'rgba(255, 209, 102, 0.0)');
        ctx.fillStyle = g;
        ctx.fillRect(first.x - 8, first.y - 8, this.grid.w + 16, (last.y + last.h) - first.y + 16);
      }
    }

    _fillRange(ctx, color, from, to, step, cell, animating) {
      if (to <= from) return;
      ctx.fillStyle = color;
      ctx.beginPath();
      const { scale, tx, ty } = this.camera;
      const left = (0 - this.cssW / 2 - tx) / scale + this.cssW / 2;
      const top = (0 - this.cssH / 2 - ty) / scale + this.cssH / 2;
      const right = left + this.cssW / scale;
      const bottom = top + this.cssH / scale;
      const firstRow = Math.max(0, Math.floor((top - this.grid.y) / step) - 1);
      const lastRow = Math.min(this.rows, Math.ceil((bottom - this.grid.y) / step) + 1);
      from = Math.max(from, firstRow * this.cols);
      to = Math.min(to, lastRow * this.cols);
      for (let i = from; i < to; i++) {
        if (animating.has(i)) continue;
        const col = i % this.cols;
        const row = (i / this.cols) | 0;
        const x = this.grid.x + col * step;
        if (x + cell < left || x > right) continue;
        ctx.rect(this.grid.x + col * step, this.grid.y + row * step, cell, cell);
      }
      ctx.fill();
    }

    /** 今天的格子永久呼吸高亮 · 独立 overlay 层 · 始终在最上 */
    drawToday(ctx) {
      const idx = this.pastCells; // 第一个非过去格 = 今天
      if (!this.totalCells || idx >= this.totalCells) return;
      const r = this.cellRect(idx);
      const cx = r.x + r.w / 2;
      const cy = r.y + r.h / 2;
      const breath = 0.5;
      const intensity = 0.55 + 0.45 * breath;

      // 外圈光晕（additive）
      const haloR = r.w * (3.0 + breath * 2.0);
      const g = ctx.createRadialGradient(cx, cy, 0, cx, cy, haloR);
      g.addColorStop(0,    `rgba(255, 244, 214, ${0.55 * intensity})`);
      g.addColorStop(0.35, `rgba(255, 209, 102, ${0.28 * intensity})`);
      g.addColorStop(1,    'rgba(255, 139, 61, 0)');
      ctx.globalCompositeOperation = 'lighter';
      ctx.fillStyle = g;
      ctx.fillRect(cx - haloR, cy - haloR, haloR * 2, haloR * 2);
      ctx.globalCompositeOperation = 'source-over';

      // Keep the actual funding colour visible under the highlight.
      if (this.viewport && r.w >= 5) {
        ctx.fillStyle = this.assetLit ? this.colors.asset : this.incomeLit ? this.colors.gold : this.colors.unlit;
        ctx.fillRect(r.x,r.y,r.w,r.h);
      }
      const s = 1 + breath * 0.10;
      const w = r.w * s, h = r.h * s;
      ctx.strokeStyle = this.colors.goldBloom;
      ctx.lineWidth = Math.max(0.4, r.w * 0.15);
      ctx.strokeRect(cx - w / 2, cy - h / 2, w, h);
    }

    drawAnimating(ctx, now) {
      const haloStep = Math.max(1, Math.ceil(this.animations.size / 14));
      let counter = 0;
      for (const [idx, a] of this.animations) {
        const t = Math.max(0, Math.min(1, (now - a.t0) / a.dur));
        const frame = a.anim(t);
        const r = this.cellRect(idx);
        const cx = r.x + r.w / 2;
        const cy = r.y + r.h / 2;
        const s = frame.scale;

        const drawHalo = frame.halo > 0.02 && (counter % haloStep === 0);
        if (drawHalo) {
          const haloR = r.w * (2.0 + frame.halo * 3.2);
          const g = ctx.createRadialGradient(cx, cy, 0, cx, cy, haloR);
          g.addColorStop(0,    `rgba(255, 244, 214, ${0.42 * frame.halo})`);
          g.addColorStop(0.40, `rgba(255, 209, 102, ${0.20 * frame.halo})`);
          g.addColorStop(1,    'rgba(255, 139, 61, 0)');
          ctx.globalCompositeOperation = 'lighter';
          ctx.fillStyle = g;
          ctx.fillRect(cx - haloR, cy - haloR, haloR * 2, haloR * 2);
          ctx.globalCompositeOperation = 'source-over';
        }

        ctx.fillStyle = frame.color;
        const w = r.w * s, h = r.h * s;
        ctx.fillRect(cx - w / 2, cy - h / 2, w, h);
        counter++;
      }
    }

    drawImpact(ctx, now) {
      const impact = this.impact;
      if (!impact) return;
      const t = Math.max(0, (now - impact.start) / impact.duration);
      if (t >= 1) return;

      const { cx, cy } = impact.index === null
        ? { cx: this.cssW / 2, cy: this.cssH / 2 } : this.cellCenter(impact.index);
      const z = this.camera.scale;
      const amplitude = impact.ignite
        ? Math.min(1, t / .09) * (1 - t)
        : Math.min(1, t / .04) * Math.pow(1 - t, 2.4);
      // Added time sends light out from the cell. Spent time pulls the light
      // inward first, while embers continue to fall away.
      const radius = (impact.ignite
        ? 24 + 90 * easeOutQuart(t)
        : 14 + 90 * Math.pow(1 - t, 3)) / z;
      const color = impact.ignite ? '255,190,85' : '255,101,59';
      const glow = ctx.createRadialGradient(cx, cy, 0, cx, cy, radius);
      glow.addColorStop(0, `rgba(${color},${.75 * amplitude})`);
      glow.addColorStop(.4, `rgba(${color},${.25 * amplitude})`);
      glow.addColorStop(1, `rgba(${color},0)`);
      ctx.fillStyle = glow;
      ctx.fillRect(cx - radius, cy - radius, radius * 2, radius * 2);

      ctx.strokeStyle = `rgba(${color},${amplitude * .9})`;
      ctx.lineWidth = 1.8 / z;
      ctx.beginPath();
      ctx.arc(cx, cy, radius * .85, 0, Math.PI * 2);
      ctx.stroke();
      if (impact.index !== null && impact.closeup) {
        const size = Math.max(this.cellSize * .72, 9 / z) * (impact.ignite ? 1 : 1 - t * .45);
        ctx.strokeStyle = `rgba(${impact.ignite ? '255,239,188' : color},${amplitude})`;
        ctx.lineWidth = 2 / z;
        ctx.strokeRect(cx - size, cy - size, size * 2, size * 2);
      }
      for (let i = 0; i < SPARK_COUNT; i++) {
        const angle = i * 2.39996;
        const spread = (12 + (i * 29) % 107) * (impact.ignite ? easeOutQuart(t) : t * .8) / z;
        const x = cx + Math.cos(angle) * spread;
        const y = cy + Math.sin(angle) * spread + (impact.ignite ? -12 : 37) * t * t / z;
        const size = (1 + i % 3) * (1 - t * .6) / z;
        const colorByAge = impact.ignite ? '255,234,166' : t > .35 ? '195,171,161' : color;
        const opacity = Math.min(1, t / .08) * Math.pow(1 - t, 1.15);
        ctx.fillStyle = `rgba(${colorByAge},${opacity})`;
        ctx.fillRect(x, y, size, size * (i % 4 === 0 ? 2 : 1));
      }
    }

    pickScale(delta) { return pickScale(delta); }

    showView(mode = 'today', expanded = this.viewport?.expanded || false) {
      this.viewport = {mode, expanded};
      this.relayout();
      this.invalidate();
    }

    clampView() {
      // Let an edge cell reach the centre, but never pan the map out of sight.
      const clamp = (size,extent,pos) => Math.min(size/2-this.cellSize/2,
        Math.max(size/2-extent+this.cellSize/2,pos));
      this.grid.x = clamp(this.cssW,this.grid.w,this.grid.x);
      this.grid.y = clamp(this.cssH,this.grid.h,this.grid.y);
      this.reportView();
      this.invalidate();
    }

    indexAt(x,y) {
      const step = this.cellSize+this.gap;
      const col = Math.min(this.cols-1,Math.max(0,Math.floor((x-this.grid.x)/step)));
      const row = Math.max(0,Math.floor((y-this.grid.y)/step));
      return Math.min(this.totalCells-1,row*this.cols+col);
    }

    reportView() {
      if (!this.viewport || !this.totalCells) return;
      const middle = this.indexAt(this.cssW/2,this.cssH/2);
      this.viewport.pitch = this.pitch;
      this.viewport.center = {x:(this.cssW/2-this.grid.x)/this.pitch, y:(this.cssH/2-this.grid.y)/this.pitch};
      this.onView?.(this.viewport.mode,this.cellSize,middle-this.pastCells);
    }

    pan(dx,dy) {
      if (!this.totalCells || this.viewport.mode === 'all') return;
      this.viewport.mode = 'manual';
      this.grid.x += dx;
      this.grid.y += dy;
      this.clampView();
    }

    zoomAt(x, y, dir) {
      if (!this.totalCells || !this.pitch || !dir) return;
      const old = this.pitch;
      const pitch = Math.min(64,old * (dir>0 ? 1.28 : 1/1.28));
      if (dir<0 && pitch <= this.fitPitch + 1e-8) {
        this.showView('all');
        return;
      }
      if (old === pitch) return;
      // Scale about the exact pointer location, including its fraction of a cell.
      const left = x - (x-this.grid.x)*pitch/old;
      const top = y - (y-this.grid.y)*pitch/old;
      this.viewport.mode = 'manual';
      this.sizeGrid(pitch);
      this.grid.x = left;
      this.grid.y = top;
      this.clampView();
    }

    // ============================================
    // 仪式动画 · 持续追焦
    // ============================================
    /** from / to 是 future-relative 索引（freedom_days_bought 区间）· 内部偏移 pastCells 转真实 idx */
    setTheme(theme) {
      theme = theme === 'paper' ? 'paper' : 'midnight';
      if (theme === this.theme) return;
      this.theme = theme;
      this.colors = theme === 'paper'
        ? { ...C, bg:'#f2ede2',past:'#e1d7c6',tracked:'#b87956',unlit:'#84909b',gold:'#d69b19',goldBloom:'#624315',asset:'#286bb7',ash:'#b2a18a' }
        : C;
      this.rgb = Object.fromEntries(['unlit','gold','goldBloom','ember','ash'].map(key => [key,hexToRgb(this.colors[key])]));
      this.invalidate();
    }

    cancel() {
      if (this.animationFrame != null) cancelAnimationFrame(this.animationFrame);
      this.animationFrame = null;
      this.animations.clear();
      this.impact = null;
      this.camera = { scale:1, tx:0, ty:0 };
      this.resetCamera();
      this.userZoom = 1;
      const resolve = this.animationResolve;
      this.animationResolve = null;
      this.invalidate();
      if (resolve) resolve();
    }

    lightUp(from, to) { return this.animateRange(from, to, true); }
    extinguish(from, to) { return this.animateRange(from, to, false); }

    sound(ignite, volume) {
      if (!this.audio) return;
      try {
        if (ignite) this.audio.ignite(volume);
        else this.audio.extinguish(volume);
      } catch (_) { /* audio is optional */ }
    }

    animateCloseup(ignite) {
      this.cancel();
      if (prefersReducedMotion()) return Promise.resolve();
      const edge = ignite ? this.litCount : this.litCount - 1;
      const index = this.futureCells > 0
        ? this.pastCells + Math.max(0, Math.min(this.futureCells - 1, edge)) : null;
      if (index !== null) this.setCameraToCell(index, Math.max(5, Math.min(15, 44 / this.cellSize)));
      const start = performance.now();
      const duration = ignite ? 670 : 820;
      const approach = 130;
      let hit = false;
      return this.animate(now => {
        const elapsed = now - start;
        if (!hit && elapsed >= approach) {
          hit = true;
          this.impact = { index, ignite, start: now, duration, closeup: true };
          this.sound(ignite, .24);
        }
        if (elapsed >= approach + duration - 80) this.resetCamera();
        return elapsed >= approach + duration + CAMERA_SETTLE_MS;
      });
    }

    animateRange(from, to, ignite) {
      this.cancel();
      const delta = to - from;
      if (delta <= 0) return Promise.resolve();
      const target = ignite ? to : from;
      if (prefersReducedMotion()) {
        this.litCount = target; this._syncLitSegments(); this.invalidate();
        return Promise.resolve();
      }
      const scale = pickScale(delta);
      const interval = Math.min(intervalFor(delta) * (ignite ? 1 : 1.2), 960 / Math.max(1, delta - 1));
      const duration = ignite ? IGNITE_MS : EXTINGUISH_MS;
      const vol = audioVolumePer(delta);
      const audioStep = Math.max(1, Math.ceil(delta / 10));
      const approach = 170;
      const orderAt = offset => (ignite ? from + offset : to - 1 - offset) + this.pastCells;
      const frame = ignite ? igniteFrame : extinguishFrame;
      const anim = progress => frame(progress, this.colors, this.rgb);
      let dispatched = 0, lastSound = -Infinity;
      const started = performance.now();
      this.setCameraToCell(orderAt(0), scale);
      return this.animate(now => {
        const elapsed = now - started - approach;
        const due = Math.min(delta, Math.max(0, Math.floor(elapsed / interval) + 1));
        if (due > dispatched) {
          this.litCount = ignite ? from + due : to - due;
          this._syncLitSegments();
          this.onProgress?.(this.litCount);
          const index = orderAt(due - 1);
          this.setCameraToCell(index, scale);
          if (lastSound + audioStep < due && (!this.impact || now - this.impact.start >= 115)) {
            this.sound(ignite, vol);
            lastSound = due - 1;
            this.impact = { index, ignite, start: now, duration };
          }
          // The base grid already reflects every change in the wave. Only the
          // most recent cells need individual overlays when many change at once.
          for (let i = Math.max(dispatched, due - 44); i < due; i++) {
            this.animations.set(orderAt(i), {
              t0: started + approach + i * interval,
              dur: duration,
              anim,
            });
          }
          dispatched = due;
        }
        for (const [index, animation] of this.animations) {
          if (now - animation.t0 >= animation.dur) this.animations.delete(index);
        }
        while (this.animations.size > 44) this.animations.delete(this.animations.keys().next().value);
        const finishedAt = (delta - 1) * interval + duration;
        if (elapsed >= finishedAt) this.resetCamera();
        return elapsed >= finishedAt + CAMERA_SETTLE_MS;
      });
    }

    animate(step) {
      return new Promise((resolve, reject) => {
        this.animationResolve = resolve;
        const tick = now => {
          if (this.animationResolve !== resolve) return;
          try {
            if (step(now)) { this.cancel(); return; }
          } catch (error) {
            this.animationResolve = null;
            this.cancel();
            reject(error);
            return;
          }
          this.invalidate();
          this.animationFrame = requestAnimationFrame(tick);
        };
        this.invalidate();
        this.animationFrame = requestAnimationFrame(tick);
      });
    }

  }
  window.LifeGrid = LifeGrid;

  // ============================================
  // 星空背景
  // ============================================
  class Starfield {
    constructor(canvas) {
      this.canvas = canvas;
      this.ctx = canvas.getContext('2d');
      this.dpr = Math.min(window.devicePixelRatio || 1, 2);
      this.stars = [];
    }
    mount() {
      const resize = () => {
        const w = window.innerWidth, h = window.innerHeight;
        this.canvas.width = w * this.dpr;
        this.canvas.height = h * this.dpr;
        this.canvas.style.width = w + 'px';
        this.canvas.style.height = h + 'px';
        this.w = w; this.h = h;
        this.stars = this.makeStars(120);
      };
      window.addEventListener('resize', resize);
      resize();
      this.loop();
    }
    makeStars(n) {
      const out = [];
      for (let i = 0; i < n; i++) {
        out.push({ x: Math.random() * this.w, y: Math.random() * this.h, r: Math.random() * 1.1 + 0.2, phase: Math.random() * Math.PI * 2, speed: 0.0006 + Math.random() * 0.0012 });
      }
      return out;
    }
    loop() {
      const tick = (t) => {
        const { ctx, dpr } = this;
        ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
        ctx.clearRect(0, 0, this.w, this.h);
        for (const s of this.stars) {
          const a = 0.25 + 0.55 * (Math.sin(s.phase + t * s.speed) * 0.5 + 0.5);
          ctx.fillStyle = `rgba(255, 245, 220, ${a * 0.6})`;
          ctx.beginPath();
          ctx.arc(s.x, s.y, s.r, 0, Math.PI * 2);
          ctx.fill();
        }
        requestAnimationFrame(tick);
      };
      requestAnimationFrame(tick);
    }
  }
  window.Starfield = Starfield;

})();
