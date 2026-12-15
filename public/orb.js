/**
 * SoundBeamOrb — Apple Watch pairing-inspired 3D swirling particle & liquid glass orb
 * with Temporal Chrominance Modulation (Invisible Optical Label) at 60+ FPS.
 */
(function (global) {
  let lastIdentityPalette = -1;
  const STATE_PALETTES = {
    disconnected: { a: [100, 116, 139], b: [71, 85, 105], speed: 0.25, breath: 0.03, spread: 0.92 },
    waiting: { a: [124, 92, 255], b: [56, 189, 248], speed: 0.48, breath: 0.06, spread: 1.0 },
    pairing: { a: [99, 102, 241], b: [56, 189, 248], speed: 1.25, breath: 0.075, spread: 0.96 },
    linked: { a: [99, 102, 241], b: [56, 189, 248], speed: 0.65, breath: 0.055, spread: 1.02 },
    streaming: { a: [34, 197, 94], b: [56, 189, 248], speed: 1.15, breath: 0.04, spread: 1.05 },
    muted: { a: [245, 158, 11], b: [251, 113, 133], speed: 0.32, breath: 0.025, spread: 0.88 },
  };

  const PULSE_COLORS = {
    handshake: [34, 197, 94],
    'ping-in': [56, 189, 248],
    'ping-out': [167, 139, 250],
    request: [52, 211, 153],
    'Deep Bass': [244, 63, 94],
    'Cinema IMAX': [124, 92, 255],
    'Crystal Voice': [56, 189, 248],
    'Night Mode': [245, 158, 11],
    'Action & SFX': [34, 211, 238],
    Balanced: [148, 163, 184],
  };

  // Isoluminant complementary chrominance shift: 0.299*50 - 0.587*34 + 0.114*42 ≈ 0
  const CHROMA_DELTA = [50, -34, 42];

  function lerp(a, b, t) {
    return a + (b - a) * t;
  }

  function clampByte(v, min = 0, max = 255) {
    return v < min ? min : v > max ? max : v;
  }

  function rgba(rgb, alpha) {
    return `rgba(${Math.round(rgb[0])}, ${Math.round(rgb[1])}, ${Math.round(rgb[2])}, ${Math.max(0, Math.min(1, alpha)).toFixed(3)})`;
  }

  class SoundBeamOrb {
    constructor(canvas, options = {}) {
      this.canvas = canvas;
      this.ctx = canvas.getContext('2d', { alpha: true });
      this.state = options.initialState || 'waiting';
      this.satellites = [];
      this.audioL = 0;
      this.audioR = 0;
      this.smoothAudio = 0;
      this.colorA = [...STATE_PALETTES[this.state].a];
      this.colorB = [...STATE_PALETTES[this.state].b];
      this.speed = STATE_PALETTES[this.state].speed;
      this.spread = STATE_PALETTES[this.state].spread;
      this.breathAmp = STATE_PALETTES[this.state].breath;
      this.phase = 0;
      this.orbitAngle = 0;
      this.waves = [];
      this.flashEnergy = 0;
      this.flashColor = [56, 189, 248];
      this.pointerX = 0;
      this.pointerY = 0;
      this.targetPointerX = 0;
      this.targetPointerY = 0;
      this.visualSeed = 0;
      this.identityPalette = null;
      this.dispersion = null;

      // Optical label (Temporal Chrominance Modulation) state
      this.opticalMatrix = null;
      this.opticalEnabled = Boolean(options.opticalEnabled);
      this.opticalStrength = options.opticalStrength ?? 0.92;
      this.compat30fps = Boolean(options.compat30fps);
      this._frameIndex = 0;
      this._cellSprites = null;

      this.particles = this._buildParticles(options.particleCount || 260);
      this._raf = null;
      this._lastTs = performance.now();
      this._bindInteractivePointer();
      this._start();
    }

    _bindInteractivePointer() {
      if (!this.canvas || typeof window === 'undefined') return;
      this._onPointerMove = (e) => {
        const rect = this.canvas.getBoundingClientRect();
        if (!rect.width || !rect.height) return;
        const nx = ((e.clientX - rect.left) / rect.width) * 2 - 1;
        const ny = ((e.clientY - rect.top) / rect.height) * 2 - 1;
        this.targetPointerX = Math.max(-1, Math.min(1, nx));
        this.targetPointerY = Math.max(-1, Math.min(1, ny));
      };
      this._onPointerLeave = () => {
        this.targetPointerX = 0;
        this.targetPointerY = 0;
      };
      this.canvas.addEventListener('pointermove', this._onPointerMove);
      this.canvas.addEventListener('pointerleave', this._onPointerLeave);
    }

    _buildParticles(count) {
      const pts = [];
      const goldenAngle = Math.PI * (3 - Math.sqrt(5));
      for (let i = 0; i < count; i++) {
        const y = 1 - (i / Math.max(1, count - 1)) * 2;
        const r = Math.sqrt(Math.max(0, 1 - y * y));
        const theta = goldenAngle * i;
        const layer = 0.62 + ((i * 13) % 10) * 0.036;
        pts.push({
          x: Math.cos(theta) * r * layer,
          y: y * layer,
          z: Math.sin(theta) * r * layer,
          seed: (i * 0.6180339887) % 1,
          size: 1.15 + ((i * 7) % 5) * 0.34,
        });
      }
      return pts;
    }

    setState(nextState) {
      if (STATE_PALETTES[nextState]) {
        this.state = nextState;
      }
    }

    setAudioLevel(left, right) {
      this.audioL = Math.max(0, Math.min(1, Number(left) || 0));
      this.audioR = Math.max(0, Math.min(1, Number(right) || 0));
    }

    setSatellites(list) {
      this.satellites = Array.isArray(list) ? list : [];
    }

    setOpticalMatrix(matrix, options = {}) {
      this.opticalMatrix = matrix || null;
      if (typeof options.enabled === 'boolean') this.opticalEnabled = options.enabled;
      if (typeof options.strength === 'number') this.opticalStrength = Math.max(0, Math.min(1, options.strength));
      if (typeof options.compat30fps === 'boolean') this.compat30fps = options.compat30fps;
    }

    setVisualIdentity(identity) {
      const normalizedIdentity = String(identity || 'soundbeam');
      if (this.identityId === normalizedIdentity) return;
      this.identityId = normalizedIdentity;
      let hash = 2166136261;
      for (const char of normalizedIdentity) {
        hash ^= char.charCodeAt(0);
        hash = Math.imul(hash, 16777619);
      }
      this.visualSeed = hash >>> 0;
      const palettes = [
        [[45, 142, 255], [115, 213, 255]], [[126, 83, 255], [197, 149, 255]],
        [[27, 192, 230], [125, 241, 255]], [[42, 202, 134], [151, 255, 206]],
        [[237, 161, 54], [255, 222, 137]], [[232, 91, 147], [255, 173, 212]],
        [[170, 194, 230], [242, 249, 255]],
      ];
      let paletteIndex = this.visualSeed % palettes.length;
      if (paletteIndex === lastIdentityPalette) paletteIndex = (paletteIndex + 1) % palettes.length;
      lastIdentityPalette = paletteIndex;
      const palette = palettes[paletteIndex];
      this.identityPalette = palette;
      this.colorA = [...palette[0]];
      this.colorB = [...palette[1]];
      this.orbitAngle = ((this.visualSeed >>> 8) % 628) / 100;
      this.phase = ((this.visualSeed >>> 16) % 628) / 100;
      this.waves = [];
      this.dispersion = null;
    }

    dissolve(onComplete) {
      if (this.dispersion) return;
      this.setOpticalMatrix(null, { enabled: false });
      this.pulse('handshake');
      const reducedMotion = typeof matchMedia === 'function' && matchMedia('(prefers-reduced-motion: reduce)').matches;
      this.dispersion = { startedAt: performance.now(), duration: reducedMotion ? 240 : 1650, reducedMotion, onComplete, completed: false };
    }

    dismiss(onComplete) {
      if (this.dispersion) return;
      this.setOpticalMatrix(null, { enabled: false });
      const reducedMotion = typeof matchMedia === 'function' && matchMedia('(prefers-reduced-motion: reduce)').matches;
      this.dispersion = { startedAt: performance.now(), duration: reducedMotion ? 120 : 620, reducedMotion, onComplete, completed: false };
    }

    setOpticalOptions({ enabled, strength, compat30fps } = {}) {
      if (typeof enabled === 'boolean') this.opticalEnabled = enabled;
      if (typeof strength === 'number') this.opticalStrength = Math.max(0, Math.min(1, strength));
      if (typeof compat30fps === 'boolean') this.compat30fps = compat30fps;
    }

    pulse(kind = 'handshake') {
      const color = PULSE_COLORS[kind] || PULSE_COLORS.handshake;
      this.flashColor = color;
      this.flashEnergy = 1;
      this.waves.push({
        progress: 0,
        color,
        direction: kind === 'ping-in' ? 'in' : 'out',
      });
      if (this.waves.length > 5) this.waves.shift();
    }

    _resizeIfNeeded() {
      const dpr = Math.min(window.devicePixelRatio || 1, 2);
      const rect = this.canvas.getBoundingClientRect();
      const targetW = Math.max(120, Math.round(rect.width * dpr));
      const targetH = Math.max(120, Math.round(rect.height * dpr));
      if (this.canvas.width !== targetW || this.canvas.height !== targetH) {
        this.canvas.width = targetW;
        this.canvas.height = targetH;
      }
      return { w: targetW, h: targetH, dpr };
    }

    _start() {
      const tick = (now) => {
        const dt = Math.min(0.05, Math.max(0.001, (now - this._lastTs) / 1000));
        this._lastTs = now;
        this._frameIndex = (this._frameIndex + 1) | 0;
        this._update(dt);
        this._draw();
        this._raf = requestAnimationFrame(tick);
      };
      this._raf = requestAnimationFrame(tick);
    }

    destroy() {
      if (this._raf) cancelAnimationFrame(this._raf);
      if (this.canvas && this._onPointerMove) {
        this.canvas.removeEventListener('pointermove', this._onPointerMove);
        this.canvas.removeEventListener('pointerleave', this._onPointerLeave);
      }
    }

    _update(dt) {
      const pal = STATE_PALETTES[this.state] || STATE_PALETTES.waiting;
      const k = 1 - Math.exp(-5.5 * dt);
      for (let i = 0; i < 3; i++) {
        const targetA = this.identityPalette && this.state === 'pairing' ? this.identityPalette[0] : pal.a;
        const targetB = this.identityPalette && this.state === 'pairing' ? this.identityPalette[1] : pal.b;
        this.colorA[i] = lerp(this.colorA[i], targetA[i], k);
        this.colorB[i] = lerp(this.colorB[i], targetB[i], k);
      }
      this.speed = lerp(this.speed, pal.speed, k);
      this.spread = lerp(this.spread, pal.spread, k);
      this.breathAmp = lerp(this.breathAmp, pal.breath, k);

      this.pointerX = lerp(this.pointerX, this.targetPointerX, 1 - Math.exp(-10 * dt));
      this.pointerY = lerp(this.pointerY, this.targetPointerY, 1 - Math.exp(-10 * dt));

      const rawAudio = Math.pow((this.audioL + this.audioR) * 0.5, 0.62);
      const audioRate = rawAudio > this.smoothAudio ? 18 : 7.5;
      this.smoothAudio = lerp(this.smoothAudio, rawAudio, 1 - Math.exp(-audioRate * dt));

      this.phase += dt * (1.5 + this.speed * 1.4);
      const identityMotion = this.identityPalette && this.state === 'pairing'
        ? 0.84 + ((this.visualSeed >>> 12) % 33) / 100
        : 1;
      this.orbitAngle += dt * (0.48 + this.speed * 0.45 + this.smoothAudio * 0.9) * identityMotion;
      this.flashEnergy = Math.max(0, this.flashEnergy - dt * 1.65);

      for (let i = this.waves.length - 1; i >= 0; i--) {
        this.waves[i].progress += dt * 1.15;
        if (this.waves[i].progress >= 1) this.waves.splice(i, 1);
      }
    }

    _currentFrameSign() {
      if (this.compat30fps) {
        return (Math.floor(this._frameIndex / 2) & 1) === 0 ? 1 : -1;
      }
      return (this._frameIndex & 1) === 0 ? 1 : -1;
    }

    _drawOpticalNebulaLayer(ctx, cx, cy, orbR, frameSign) {
      const matrix = this.opticalMatrix;
      if (!matrix || !this.opticalEnabled || this.opticalStrength <= 0.01) return null;

      const N = matrix.length;
      const halfSide = orbR * 0.69; // inscribed squarely inside the orb circle (0.69 * sqrt(2) = 0.975)
      const cellSize = (halfSide * 2) / N;
      const x0 = cx - halfSide;
      const y0 = cy - halfSide;
      const gain = this.opticalStrength;

      // Clamp base nebula color channels to [60, 198] so +/- CHROMA_DELTA never clips (zero-mean psychovisual average)
      const baseR = clampByte(lerp(this.colorA[0], this.colorB[0], 0.5) * 0.72 + 52, 60, 198);
      const baseG = clampByte(lerp(this.colorA[1], this.colorB[1], 0.5) * 0.72 + 54, 60, 198);
      const baseB = clampByte(lerp(this.colorA[2], this.colorB[2], 0.5) * 0.72 + 64, 64, 204);

      ctx.save();
      ctx.beginPath();
      ctx.arc(cx, cy, orbR * 0.985, 0, Math.PI * 2);
      ctx.clip();

      // Render swirling soft volumetric particle clouds carrying temporal chrominance modulation
      for (let r = 0; r < N; r++) {
        const row = matrix[r];
        const py = y0 + (r + 0.5) * cellSize;
        for (let c = 0; c < N; c++) {
          const phase = row[c] * frameSign; // +1 or -1
          const cr = clampByte(baseR + phase * CHROMA_DELTA[0] * gain);
          const cg = clampByte(baseG + phase * CHROMA_DELTA[1] * gain);
          const cb = clampByte(baseB + phase * CHROMA_DELTA[2] * gain);
          const px = x0 + (c + 0.5) * cellSize;

          // Soft overlapping bokeh circle per cell so human eye sees smooth nebula while camera samples clean cell centers
          const puffR = cellSize * 0.66;
          const grad = ctx.createRadialGradient(px, py, puffR * 0.15, px, py, puffR);
          grad.addColorStop(0, `rgba(${Math.round(cr)}, ${Math.round(cg)}, ${Math.round(cb)}, 0.84)`);
          grad.addColorStop(0.65, `rgba(${Math.round(cr)}, ${Math.round(cg)}, ${Math.round(cb)}, 0.42)`);
          grad.addColorStop(1, `rgba(${Math.round(cr)}, ${Math.round(cg)}, ${Math.round(cb)}, 0)`);
          ctx.fillStyle = grad;
          ctx.beginPath();
          ctx.arc(px, py, puffR, 0, Math.PI * 2);
          ctx.fill();
        }
      }
      ctx.restore();

      return { x0, y0, cellSize, N, baseR, baseG, baseB, gain };
    }

    _draw() {
      const { w, h, dpr } = this._resizeIfNeeded();
      const ctx = this.ctx;
      ctx.clearRect(0, 0, w, h);

      const cx = w * 0.5;
      const cy = h * 0.5;
      const baseR = Math.min(w, h) * 0.31;
      const breath = Math.sin(this.phase) * this.breathAmp;
      const audioBoost = this.state === 'streaming' ? this.smoothAudio * 0.14 : 0;
      const flashBoost = this.flashEnergy * 0.06;
      const disperse = this.dispersion
        ? Math.max(0, Math.min(1, (performance.now() - this.dispersion.startedAt) / this.dispersion.duration))
        : 0;
      const disperseEase = this.dispersion?.reducedMotion ? 0 : 1 - Math.pow(1 - disperse, 3);
      const orbR = baseR * (this.spread + breath + audioBoost + flashBoost) * (1 - disperseEase * 0.18);
      const frameSign = this._currentFrameSign();

      // Ambient halo behind glass sphere
      const fade = 1 - disperseEase;
      const haloGrad = ctx.createRadialGradient(cx, cy, orbR * 0.2, cx, cy, orbR * 1.75);
      haloGrad.addColorStop(0, rgba(this.colorA, (0.30 + this.smoothAudio * 0.25) * fade));
      haloGrad.addColorStop(0.55, rgba(this.colorB, (0.14 + this.flashEnergy * 0.2) * fade));
      haloGrad.addColorStop(1, 'rgba(0,0,0,0)');
      ctx.fillStyle = haloGrad;
      ctx.beginPath();
      ctx.arc(cx, cy, orbR * 1.75, 0, Math.PI * 2);
      ctx.fill();

      // Radar / pairing orbital ring when waiting or pairing
      if (this.state === 'waiting' || this.state === 'pairing') {
        const ringR = orbR * (this.state === 'pairing' ? 1.22 : 1.30 + Math.sin(this.phase * 0.7) * 0.035);
        ctx.save();
        ctx.strokeStyle = rgba(this.colorB, (this.state === 'pairing' ? 0.58 : 0.25) * fade);
        ctx.lineWidth = 1.6 * dpr;
        ctx.setLineDash([6 * dpr, 7 * dpr]);
        ctx.beginPath();
        ctx.arc(cx, cy, ringR, this.orbitAngle * 0.5, this.orbitAngle * 0.5 + Math.PI * 1.6);
        ctx.stroke();
        ctx.restore();
      }

      // Talking two-way waves (handshake / ping / tuning)
      for (const wave of this.waves) {
        const t = wave.progress;
        const eased = 1 - Math.pow(1 - t, 3);
        const radius = wave.direction === 'in'
          ? orbR * (1.9 - eased * 0.95)
          : orbR * (0.9 + eased * 0.95);
        const alpha = (1 - t) * 0.72;
        ctx.strokeStyle = rgba(wave.color, alpha);
        ctx.lineWidth = (2.6 - t * 1.6) * dpr;
        ctx.beginPath();
        ctx.arc(cx, cy, radius, 0, Math.PI * 2);
        ctx.stroke();
      }

      // Frosted Liquid Glass Core Sphere
      const specX = cx - orbR * (0.28 - this.pointerX * 0.18);
      const specY = cy - orbR * (0.30 - this.pointerY * 0.18);
      const coreGrad = ctx.createRadialGradient(specX, specY, orbR * 0.06, cx, cy, orbR);
      const activeTint = this.flashEnergy > 0.05 ? this.flashColor : this.colorB;
      coreGrad.addColorStop(0, `rgba(255, 255, 255, ${0.28 * fade})`);
      coreGrad.addColorStop(0.28, rgba(activeTint, (0.34 + this.smoothAudio * 0.20) * fade));
      coreGrad.addColorStop(0.76, rgba(this.colorA, 0.26 * fade));
      coreGrad.addColorStop(1, rgba(this.colorA, 0.08 * fade));
      ctx.fillStyle = coreGrad;
      ctx.beginPath();
      ctx.arc(cx, cy, orbR, 0, Math.PI * 2);
      ctx.fill();

      // Embedded Invisible Optical Label (Temporal Chrominance Modulation layer)
      const optInfo = this._drawOpticalNebulaLayer(ctx, cx, cy, orbR, frameSign);

      // 3D Swirling Particle Cloud (Apple Watch pairing sphere feel)
      const rotY = this.orbitAngle * 0.58 + this.pointerX * 0.32;
      const rotX = Math.sin(this.phase * 0.35) * 0.35 + this.pointerY * 0.25;
      const cosY = Math.cos(rotY);
      const sinY = Math.sin(rotY);
      const cosX = Math.cos(rotX);
      const sinX = Math.sin(rotX);

      const projected = [];
      for (const p of this.particles) {
        const wobble = 1
          + Math.sin(this.phase * 1.7 + p.seed * 12) * (0.04 + this.smoothAudio * 0.12)
          + this.flashEnergy * 0.05;
        const x1 = p.x * cosY - p.z * sinY;
        const z1 = p.x * sinY + p.z * cosY;
        const y2 = p.y * cosX - z1 * sinX;
        const z2 = p.y * sinX + z1 * cosX;

        const depth = (z2 + 1.4) / 2.4;
        const px = cx + x1 * orbR * 0.90 * wobble;
        const py = cy + y2 * orbR * 0.90 * wobble;
        projected.push({ px, py, z2, depth, seed: p.seed, size: p.size });
      }
      projected.sort((a, b) => a.z2 - b.z2);

      for (const pt of projected) {
        const mix = pt.seed;
        let r = lerp(this.colorA[0], this.colorB[0], mix);
        let g = lerp(this.colorA[1], this.colorB[1], mix);
        let b = lerp(this.colorA[2], this.colorB[2], mix);

        // Foreground particles inside the optical grid also carry matching temporal modulation
        if (optInfo) {
          const gc = Math.floor((pt.px - optInfo.x0) / optInfo.cellSize);
          const gr = Math.floor((pt.py - optInfo.y0) / optInfo.cellSize);
          if (gr >= 0 && gr < optInfo.N && gc >= 0 && gc < optInfo.N) {
            const phase = this.opticalMatrix[gr][gc] * frameSign;
            r = clampByte(r * 0.65 + 65 + phase * CHROMA_DELTA[0] * optInfo.gain);
            g = clampByte(g * 0.65 + 65 + phase * CHROMA_DELTA[1] * optInfo.gain);
            b = clampByte(b * 0.65 + 75 + phase * CHROMA_DELTA[2] * optInfo.gain);
          }
        }

        let px = pt.px;
        let py = pt.py;
        let alpha = (0.34 + pt.depth * 0.62) * (this.state === 'disconnected' ? 0.45 : 1);
        let rad = pt.size * dpr * (0.65 + pt.depth * 0.65 + this.smoothAudio * 0.30);
        if (this.dispersion) {
          const dx = pt.px - cx;
          const dy = pt.py - cy;
          const angle = Math.atan2(dy, dx) + Math.sin(pt.seed * 31 + this.visualSeed) * 0.55;
          const distance = (0.35 + pt.seed * 1.1) * orbR * disperseEase;
          px += Math.cos(angle) * distance;
          py += Math.sin(angle) * distance;
          alpha *= (1 - disperse) * (0.55 + pt.depth * 0.45);
          rad *= 1 - disperse * 0.68;
        }
        ctx.fillStyle = rgba([r, g, b], alpha);
        ctx.beginPath();
        ctx.arc(px, py, rad, 0, Math.PI * 2);
        ctx.fill();
      }

      if (this.dispersion && disperse >= 1 && !this.dispersion.completed) {
        this.dispersion.completed = true;
        this.dispersion.onComplete?.();
      }

      // Specular glass edge & top-left crescent highlight (kept subtle so optical cells remain crisp)
      ctx.strokeStyle = rgba([255, 255, 255], (0.28 + this.flashEnergy * 0.22) * fade);
      ctx.lineWidth = 1.5 * dpr;
      ctx.beginPath();
      ctx.arc(cx, cy, orbR, 0, Math.PI * 2);
      ctx.stroke();

      ctx.strokeStyle = `rgba(255, 255, 255, ${0.36 * fade})`;
      ctx.lineWidth = 1.8 * dpr;
      ctx.beginPath();
      ctx.arc(cx, cy, orbR * 0.90, -Math.PI * 0.82 + this.pointerX * 0.2, -Math.PI * 0.30 + this.pointerX * 0.2);
      ctx.stroke();

      // Orbiting satellite dots for linked devices
      if (this.satellites.length > 0) {
        const satOrbitR = orbR * 1.38;
        ctx.strokeStyle = 'rgba(255, 255, 255, 0.10)';
        ctx.lineWidth = 1 * dpr;
        ctx.beginPath();
        ctx.arc(cx, cy, satOrbitR, 0, Math.PI * 2);
        ctx.stroke();

        const count = this.satellites.length;
        for (let i = 0; i < count; i++) {
          const sat = this.satellites[i];
          const angle = this.orbitAngle * 0.75 + (i * Math.PI * 2) / count;
          const sx = cx + Math.cos(angle) * satOrbitR;
          const sy = cy + Math.sin(angle) * satOrbitR;
          const satColor = sat.muted
            ? [245, 158, 11]
            : sat.ready ? [34, 197, 94] : [56, 189, 248];

          ctx.fillStyle = rgba(satColor, 0.28);
          ctx.beginPath();
          ctx.arc(sx, sy, (8.5 + this.smoothAudio * 4) * dpr, 0, Math.PI * 2);
          ctx.fill();

          ctx.fillStyle = rgba(satColor, 0.96);
          ctx.beginPath();
          ctx.arc(sx, sy, 4.2 * dpr, 0, Math.PI * 2);
          ctx.fill();

          ctx.strokeStyle = 'rgba(255,255,255,0.75)';
          ctx.lineWidth = 1.1 * dpr;
          ctx.stroke();
        }
      }
    }
  }

  global.SoundBeamOrb = SoundBeamOrb;
})(window);
