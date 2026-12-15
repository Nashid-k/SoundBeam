/**
 * SoundBeamOrb — Apple Watch pairing-inspired 3D volumetric nebula particle sphere
 * with multi-stream spirograph orbits, perspective bokeh depth, vortex confirmation
 * collapse, and Temporal Chrominance Modulation (SB-OPTIC v1) at 60+ FPS.
 */
(function (global) {
  let lastIdentityPalette = -1;

  const STATE_PALETTES = {
    disconnected: { a: [94, 108, 132], b: [62, 74, 96], c: [130, 145, 170], speed: 0.22, breath: 0.025, spread: 0.90 },
    waiting: { a: [72, 138, 255], b: [56, 204, 255], c: [148, 108, 255], speed: 0.56, breath: 0.055, spread: 1.0 },
    pairing: { a: [64, 156, 255], b: [110, 224, 255], c: [176, 118, 255], speed: 1.05, breath: 0.065, spread: 0.98 },
    linked: { a: [52, 148, 255], b: [88, 214, 255], c: [120, 134, 255], speed: 0.68, breath: 0.048, spread: 1.02 },
    streaming: { a: [48, 209, 88], b: [56, 198, 255], c: [112, 240, 178], speed: 1.12, breath: 0.042, spread: 1.06 },
    muted: { a: [255, 159, 10], b: [255, 92, 96], c: [255, 200, 96], speed: 0.30, breath: 0.022, spread: 0.88 },
  };

  const PULSE_COLORS = {
    handshake: [48, 209, 88],
    'ping-in': [56, 204, 255],
    'ping-out': [130, 150, 255],
    request: [68, 224, 160],
    'Deep Bass': [255, 69, 98],
    'Cinema IMAX': [136, 106, 255],
    'Crystal Voice': [56, 204, 255],
    'Night Mode': [255, 168, 36],
    'Action & SFX': [44, 220, 240],
    Balanced: [160, 174, 196],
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
      const initPal = STATE_PALETTES[this.state] || STATE_PALETTES.waiting;
      this.colorA = [...initPal.a];
      this.colorB = [...initPal.b];
      this.colorC = [...initPal.c];
      this.speed = initPal.speed;
      this.spread = initPal.spread;
      this.breathAmp = initPal.breath;
      this.phase = 0;
      this.orbitAngle = 0;
      this.waves = [];
      this.flashEnergy = 0;
      this.flashColor = [56, 204, 255];
      this.pointerX = 0;
      this.pointerY = 0;
      this.targetPointerX = 0;
      this.targetPointerY = 0;
      this.visualSeed = 0;
      this.identityPalette = null;
      this.dispersion = null;
      this.entrance = null;
      this.suppressed = false;
      this._activeFullscreenCleanup = null;

      // Optical label (Temporal Chrominance Modulation) state
      this.opticalMatrix = null;
      this.opticalEnabled = Boolean(options.opticalEnabled);
      this.opticalStrength = options.opticalStrength ?? 0.92;
      this.compat30fps = Boolean(options.compat30fps);
      this._frameIndex = 0;

      // Use higher particle density for authentic Apple Watch nebula filaments
      const requestedCount = options.particleCount || 320;
      this.particles = this._buildNebulaParticles(Math.max(240, Math.round(requestedCount * 1.45)));
      this._projected = new Array(this.particles.length);
      for (let i = 0; i < this.particles.length; i++) {
        this._projected[i] = { px: 0, py: 0, z2: 0, depth: 0, persp: 1, seed: 0, size: 1, band: 0, stream: 0 };
      }

      if (options.animateEntrance !== false) {
        this.materialize({ duration: options.entranceDuration || 960 });
      }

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

    _buildNebulaParticles(count) {
      const pts = [];
      const goldenAngle = Math.PI * (3 - Math.sqrt(5));
      // 4 inclined spirograph orbital planes create interlocking Apple Watch nebula ribbons
      const streamTilts = [0.42, -0.58, 0.95, -0.18];
      const streamTwists = [0.0, 1.3, 2.5, 3.9];

      for (let i = 0; i < count; i++) {
        const seed = ((i * 0.6180339887498949) % 1);
        const seed2 = (((i * 0.3819660112501051) + 0.17) % 1);
        const stream = i % streamTilts.length;
        const tilt = streamTilts[stream];
        const twist = streamTwists[stream];

        // Assign particles across inner core (0), main vortex filaments (1), and outer corona dust (2)
        const roleRoll = i % 10;
        let band = 1;
        let radius = 0.72 + seed2 * 0.26;
        let size = 1.05 + (i % 5) * 0.28;
        if (roleRoll < 2) {
          band = 0; // Luminous inner core filaments
          radius = 0.26 + seed2 * 0.34;
          size = 1.35 + (i % 4) * 0.35;
        } else if (roleRoll === 9) {
          band = 2; // Airy outer corona dust
          radius = 0.92 + seed2 * 0.16;
          size = 0.75 + (i % 3) * 0.24;
        }

        // Spirograph / spherical curve coordinates
        const u = (i / count) * Math.PI * 2 * 7 + twist;
        const v = Math.acos(1 - 2 * ((i + 0.5) / count));
        const phi = goldenAngle * i;

        // Blend Fibonacci sphere with spirograph ribbon clustering
        const ribbonPull = band === 1 ? 0.55 : 0.25;
        const baseLat = lerp(v - Math.PI * 0.5, Math.sin(u * 0.5) * 0.85, ribbonPull);
        const baseLon = lerp(phi, u, ribbonPull * 0.45);

        const cosLat = Math.cos(baseLat);
        let x = cosLat * Math.cos(baseLon) * radius;
        let y = Math.sin(baseLat) * radius;
        let z = cosLat * Math.sin(baseLon) * radius;

        // Tilt the orbital plane per stream
        const ct = Math.cos(tilt);
        const st = Math.sin(tilt);
        const yt = y * ct - z * st;
        const zt = y * st + z * ct;

        // Precompute wide 3D scatter origin for startup materialization
        const scatterAngle = phi * 1.7 + seed2 * Math.PI * 2;
        const scatterDist = 2.6 + seed * 2.8;
        const sx = Math.cos(scatterAngle) * scatterDist;
        const sy = Math.sin(scatterAngle) * scatterDist * 0.92 + (seed2 - 0.5) * 1.6;
        const sz = (seed - 0.5) * 3.4;

        pts.push({
          x,
          y: yt,
          z: zt,
          sx,
          sy,
          sz,
          radius,
          seed,
          seed2,
          size,
          band,
          stream,
          orbitRate: band === 0 ? 1.48 : band === 1 ? (0.85 + (stream % 2) * 0.28) : 0.52,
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
      // Authentic Apple Watch cosmic nebula palettes (cobalt-cyan-violet, aurora-teal, solar-iris)
      const palettes = [
        [[48, 144, 255], [96, 218, 255], [164, 114, 255]],
        [[112, 92, 255], [88, 206, 255], [218, 128, 255]],
        [[32, 198, 236], [132, 244, 255], [76, 134, 255]],
        [[48, 209, 138], [134, 248, 212], [56, 188, 255]],
        [[244, 164, 64], [255, 222, 144], [238, 108, 168]],
        [[228, 92, 164], [142, 126, 255], [88, 210, 255]],
      ];
      let paletteIndex = this.visualSeed % palettes.length;
      if (paletteIndex === lastIdentityPalette) paletteIndex = (paletteIndex + 1) % palettes.length;
      lastIdentityPalette = paletteIndex;
      const palette = palettes[paletteIndex];
      this.identityPalette = palette;
      this.colorA = [...palette[0]];
      this.colorB = [...palette[1]];
      this.colorC = [...palette[2]];
      this.orbitAngle = ((this.visualSeed >>> 8) % 628) / 100;
      this.phase = ((this.visualSeed >>> 16) % 628) / 100;
      this.waves = [];
      this.dispersion = null;
    }

    setSuppressed(flag) {
      this.suppressed = Boolean(flag);
      if (this.suppressed && this.ctx && this.canvas) {
        this.ctx.clearRect(0, 0, this.canvas.width, this.canvas.height);
      }
    }

    materialize(options = {}) {
      const reducedMotion = typeof matchMedia === 'function' && matchMedia('(prefers-reduced-motion: reduce)').matches;
      this.suppressed = false;
      this.dispersion = null;
      this.entrance = {
        startedAt: performance.now(),
        duration: reducedMotion ? 180 : Math.max(320, Number(options.duration) || 960),
        reducedMotion,
      };
    }

    dissolve(onComplete) {
      if (this.dispersion) return;
      this.setOpticalMatrix(null, { enabled: false });
      this.pulse('handshake');
      const reducedMotion = typeof matchMedia === 'function' && matchMedia('(prefers-reduced-motion: reduce)').matches;
      this.dispersion = {
        mode: 'vortex',
        startedAt: performance.now(),
        duration: reducedMotion ? 240 : 1250,
        reducedMotion,
        onComplete,
        completed: false,
      };
    }

    dissolveFullscreen(options = {}, legacyCallback) {
      const opts = typeof options === 'function'
        ? { onComplete: options }
        : { ...(options || {}) };
      if (typeof legacyCallback === 'function' && !opts.onComplete) {
        opts.onComplete = legacyCallback;
      }

      if (this._activeFullscreenCleanup) {
        this._activeFullscreenCleanup();
      }

      const reducedMotion = typeof matchMedia === 'function' && matchMedia('(prefers-reduced-motion: reduce)').matches;
      const keepSource = Boolean(opts.keepSource);
      const onComplete = typeof opts.onComplete === 'function' ? opts.onComplete : null;
      const accentColor = Array.isArray(opts.accentColor) ? opts.accentColor : [48, 209, 88];
      const duration = reducedMotion ? 260 : Math.max(850, Number(opts.duration) || 1380);

      this.setOpticalMatrix(null, { enabled: false });

      if (!this.canvas || typeof document === 'undefined') {
        onComplete?.();
        return;
      }

      const rect = this.canvas.getBoundingClientRect();
      if (!rect.width || !rect.height) {
        if (!keepSource) this.setSuppressed(true);
        onComplete?.();
        return;
      }

      const vw = Math.max(window.innerWidth || 0, document.documentElement.clientWidth || 0, 320);
      const vh = Math.max(window.innerHeight || 0, document.documentElement.clientHeight || 0, 320);
      const dpr = Math.min(window.devicePixelRatio || 1, 2);
      const srcDpr = this.canvas.width > 0 ? (this.canvas.width / rect.width) : dpr;
      const originCx = rect.left + rect.width * 0.5;
      const originCy = rect.top + rect.height * 0.5;
      const originOrbR = Math.min(rect.width, rect.height) * 0.34;
      const maxCornerDist = Math.hypot(
        Math.max(originCx, vw - originCx),
        Math.max(originCy, vh - originCy)
      ) * 1.16;

      // Ensure _projected has fresh coordinates before snapshotting
      if (this._projected.length > 0 && this._projected[0].px === 0 && this._projected[0].py === 0) {
        this._draw();
      }

      const particles = [];
      const count = this._projected.length;
      for (let i = 0; i < count; i++) {
        const pt = this._projected[i];
        const x0 = rect.left + pt.px / srcDpr;
        const y0 = rect.top + pt.py / srcDpr;
        const dx = x0 - originCx;
        const dy = y0 - originCy;
        const r0 = Math.max(2, Math.hypot(dx, dy));
        const baseAngle = Math.atan2(dy, dx);

        const mix = pt.seed;
        const targetSecond = (pt.stream % 2 === 0) ? this.colorB : this.colorC;
        const r = lerp(this.colorA[0], targetSecond[0], mix);
        const g = lerp(this.colorA[1], targetSecond[1], mix);
        const b = lerp(this.colorA[2], targetSecond[2], mix);

        const spinDir = (pt.stream % 2 === 0) ? 1 : -1;
        const reach = maxCornerDist * (0.58 + pt.seed * 0.56 + (pt.band === 2 ? 0.16 : 0));
        const rad = Math.max(1.1, (pt.size * (0.62 + pt.depth * 0.65) * pt.persp));

        particles.push({
          x0,
          y0,
          r0,
          baseAngle,
          reach,
          swirl: spinDir * (1.25 + pt.seed * 1.95),
          driftY: (pt.seed - 0.5) * vh * 0.12,
          seed: pt.seed,
          depth: pt.depth,
          band: pt.band,
          rad,
          r,
          g,
          b,
          alphaBase: pt.band === 2 ? 0.34 : (0.45 + pt.depth * 0.52),
          x: x0,
          y: y0,
          prevX: x0,
          prevY: y0,
        });
      }

      // Add luminous outer corona stardust so full-screen dispersion fills large desktop displays richly
      const extraCount = reducedMotion ? 0 : 140;
      for (let i = 0; i < extraCount; i++) {
        const seed = ((i * 0.6180339887) % 1);
        const seed2 = (((i * 0.3819660112) + 0.31) % 1);
        const baseAngle = seed2 * Math.PI * 2;
        const r0 = originOrbR * (0.35 + seed * 0.72);
        const x0 = originCx + Math.cos(baseAngle) * r0;
        const y0 = originCy + Math.sin(baseAngle) * r0;
        const cPick = i % 3 === 0 ? this.colorA : i % 3 === 1 ? this.colorB : accentColor;
        particles.push({
          x0,
          y0,
          r0,
          baseAngle,
          reach: maxCornerDist * (0.72 + seed * 0.55),
          swirl: (i % 2 === 0 ? 1 : -1) * (1.5 + seed2 * 2.1),
          driftY: (seed - 0.5) * vh * 0.18,
          seed,
          depth: 0.78,
          band: 1,
          rad: 1.3 + seed * 1.7,
          r: cPick[0],
          g: cPick[1],
          b: cPick[2],
          alphaBase: 0.55 + seed * 0.35,
          x: x0,
          y: y0,
          prevX: x0,
          prevY: y0,
        });
      }

      const overlay = document.createElement('canvas');
      overlay.className = 'sb-fullscreen-dissolve';
      overlay.setAttribute('aria-hidden', 'true');
      overlay.style.cssText = [
        'position:fixed',
        'inset:0',
        'width:100vw',
        'height:100vh',
        'margin:0',
        'padding:0',
        'border:0',
        'background:transparent',
        'pointer-events:none',
        'z-index:2147483647',
      ].join(';');
      overlay.width = Math.round(vw * dpr);
      overlay.height = Math.round(vh * dpr);

      if ('popover' in overlay && typeof overlay.showPopover === 'function') {
        overlay.popover = 'manual';
      }
      document.body.append(overlay);
      if (typeof overlay.showPopover === 'function') {
        try { overlay.showPopover(); } catch (_) {}
      }

      if (!keepSource) {
        this.setSuppressed(true);
      } else {
        this.pulse('handshake');
      }

      const octx = overlay.getContext('2d', { alpha: true });
      const startedAt = performance.now();
      let rafId = 0;
      let safetyTimer = 0;
      let finished = false;

      const cleanup = () => {
        if (finished) return;
        finished = true;
        if (rafId) cancelAnimationFrame(rafId);
        if (safetyTimer) clearTimeout(safetyTimer);
        if (typeof overlay.hidePopover === 'function') {
          try { overlay.hidePopover(); } catch (_) {}
        }
        overlay.remove();
        if (this._activeFullscreenCleanup === cleanup) {
          this._activeFullscreenCleanup = null;
        }
        onComplete?.();
      };
      this._activeFullscreenCleanup = cleanup;
      safetyTimer = setTimeout(cleanup, duration + 300);

      const renderFrame = (now) => {
        if (finished) return;
        const rawT = Math.max(0, Math.min(1, (now - startedAt) / duration));

        octx.setTransform(dpr, 0, 0, dpr, 0, 0);
        octx.clearRect(0, 0, vw, vh);

        // Two-beat watchOS-inspired choreography:
        // Beat 1 (0..0.16): brief inward magnetic gather & confirmation flash
        // Beat 2 (0.16..1.0): explosive full-screen cosmic scatter & complete fade-out
        const gatherEnd = reducedMotion ? 0.08 : 0.16;
        const gatherT = Math.min(1, rawT / gatherEnd);
        const scatterRaw = rawT <= gatherEnd ? 0 : (rawT - gatherEnd) / (1 - gatherEnd);
        const scatterEase = 1 - Math.pow(1 - scatterRaw, 2.35);

        // 1. Expanding full-screen confirmation pulse wave from the orb's center
        if (rawT < 0.72) {
          const waveT = rawT / 0.72;
          const waveEase = 1 - Math.pow(1 - waveT, 3);
          const waveR = originOrbR * 0.7 + waveEase * maxCornerDist * 0.78;
          const waveAlpha = (1 - waveT) * (1 - waveT) * 0.36;
          octx.strokeStyle = rgba(accentColor, waveAlpha);
          octx.lineWidth = Math.max(1, 2.8 * (1 - waveT * 0.65));
          octx.beginPath();
          octx.arc(originCx, originCy, waveR, 0, Math.PI * 2);
          octx.stroke();
        }

        // 2. Central confirmation bloom during Beat 1 -> early Beat 2
        if (rawT < 0.48) {
          const bloomPhase = rawT < gatherEnd
            ? Math.sin((gatherT) * Math.PI * 0.5)
            : Math.max(0, 1 - (rawT - gatherEnd) / (0.48 - gatherEnd));
          const bloomR = originOrbR * (0.42 + (1 - gatherT) * 0.55 + scatterEase * 1.4);
          const bGrad = octx.createRadialGradient(originCx, originCy, 0, originCx, originCy, bloomR);
          bGrad.addColorStop(0, `rgba(255, 255, 255, ${(0.72 * bloomPhase).toFixed(3)})`);
          bGrad.addColorStop(0.35, rgba(accentColor, 0.45 * bloomPhase));
          bGrad.addColorStop(0.75, rgba(this.colorB, 0.18 * bloomPhase));
          bGrad.addColorStop(1, 'rgba(0, 0, 0, 0)');
          octx.fillStyle = bGrad;
          octx.beginPath();
          octx.arc(originCx, originCy, bloomR, 0, Math.PI * 2);
          octx.fill();
        }

        // 3. Full-screen particle scatter with velocity streaks & soft bokeh fade
        octx.save();
        octx.globalCompositeOperation = 'lighter';

        for (let i = 0; i < particles.length; i++) {
          const p = particles[i];
          p.prevX = p.x;
          p.prevY = p.y;

          let curX;
          let curY;
          let alpha;
          let rad = p.rad;

          if (rawT <= gatherEnd) {
            // Brief inward magnetic squeeze + angular snap
            const pull = 1 - Math.sin(gatherT * Math.PI * 0.5) * 0.16;
            const ang = p.baseAngle + gatherT * 0.24 * (p.swirl > 0 ? 1 : -1);
            curX = originCx + Math.cos(ang) * p.r0 * pull;
            curY = originCy + Math.sin(ang) * p.r0 * pull;
            alpha = p.alphaBase * (0.95 + gatherT * 0.25);
            rad *= (1 + gatherT * 0.18);
          } else {
            // Per-particle staggered outward expansion across entire screen
            const pT = Math.max(0, Math.min(1, (scatterRaw - p.seed * 0.12) / 0.88));
            const pEase = reducedMotion ? pT : (1 - Math.pow(1 - pT, 2.25));
            const curRadius = p.r0 * 0.84 + pEase * p.reach;
            const curAngle = p.baseAngle + 0.24 * (p.swirl > 0 ? 1 : -1) + pEase * p.swirl;
            curX = originCx + Math.cos(curAngle) * curRadius;
            curY = originCy + Math.sin(curAngle) * curRadius + pEase * p.driftY;

            const fadeOut = Math.pow(Math.max(0, 1 - pT), 1.65);
            alpha = p.alphaBase * fadeOut;
            rad *= Math.max(0.15, (1.18 - pT * 0.85));
          }

          p.x = curX;
          p.y = curY;

          if (alpha <= 0.008) continue;

          // Blend toward luminous emerald/white during peak burst then back to cosmic nebula color
          const surge = rawT < 0.36 ? Math.sin((rawT / 0.36) * Math.PI) * 0.55 : 0;
          const cr = lerp(p.r, lerp(accentColor[0], 255, 0.45), surge);
          const cg = lerp(p.g, lerp(accentColor[1], 255, 0.45), surge);
          const cb = lerp(p.b, lerp(accentColor[2], 255, 0.45), surge);

          // Draw subtle luminous motion streak during rapid outward sweep
          if (rawT > gatherEnd && !reducedMotion) {
            const streakDx = curX - p.prevX;
            const streakDy = curY - p.prevY;
            if (streakDx * streakDx + streakDy * streakDy > 1.5) {
              octx.strokeStyle = rgba([cr, cg, cb], alpha * 0.42);
              octx.lineWidth = Math.max(0.8, rad * 1.15);
              octx.lineCap = 'round';
              octx.beginPath();
              octx.moveTo(curX - streakDx * 2.2, curY - streakDy * 2.2);
              octx.lineTo(curX, curY);
              octx.stroke();
            }
          }

          // Soft bokeh outer halo
          if (p.depth > 0.55 && alpha > 0.14) {
            octx.fillStyle = rgba([cr, cg, cb], alpha * 0.22);
            octx.beginPath();
            octx.arc(curX, curY, rad * 2.4, 0, Math.PI * 2);
            octx.fill();
          }

          octx.fillStyle = rgba([cr, cg, cb], alpha);
          octx.beginPath();
          octx.arc(curX, curY, rad, 0, Math.PI * 2);
          octx.fill();
        }

        octx.restore();

        if (rawT >= 1) {
          cleanup();
          return;
        }
        rafId = requestAnimationFrame(renderFrame);
      };

      rafId = requestAnimationFrame(renderFrame);
    }

    dismiss(onComplete) {
      if (this.dispersion) return;
      this.setOpticalMatrix(null, { enabled: false });
      const reducedMotion = typeof matchMedia === 'function' && matchMedia('(prefers-reduced-motion: reduce)').matches;
      this.dispersion = {
        mode: 'dismiss',
        startedAt: performance.now(),
        duration: reducedMotion ? 120 : 520,
        reducedMotion,
        onComplete,
        completed: false,
      };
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
      if (this._activeFullscreenCleanup) {
        this._activeFullscreenCleanup();
      }
      if (this.canvas && this._onPointerMove) {
        this.canvas.removeEventListener('pointermove', this._onPointerMove);
        this.canvas.removeEventListener('pointerleave', this._onPointerLeave);
      }
    }

    _update(dt) {
      const pal = STATE_PALETTES[this.state] || STATE_PALETTES.waiting;
      const k = 1 - Math.exp(-5.5 * dt);
      const useIdentity = Boolean(this.identityPalette && this.state === 'pairing');
      const targetA = useIdentity ? this.identityPalette[0] : pal.a;
      const targetB = useIdentity ? this.identityPalette[1] : pal.b;
      const targetC = useIdentity ? this.identityPalette[2] : pal.c;

      for (let i = 0; i < 3; i++) {
        this.colorA[i] = lerp(this.colorA[i], targetA[i], k);
        this.colorB[i] = lerp(this.colorB[i], targetB[i], k);
        this.colorC[i] = lerp(this.colorC[i], targetC[i], k);
      }
      this.speed = lerp(this.speed, pal.speed, k);
      this.spread = lerp(this.spread, pal.spread, k);
      this.breathAmp = lerp(this.breathAmp, pal.breath, k);

      this.pointerX = lerp(this.pointerX, this.targetPointerX, 1 - Math.exp(-10 * dt));
      this.pointerY = lerp(this.pointerY, this.targetPointerY, 1 - Math.exp(-10 * dt));

      const rawAudio = Math.pow((this.audioL + this.audioR) * 0.5, 0.62);
      const audioRate = rawAudio > this.smoothAudio ? 18 : 7.5;
      this.smoothAudio = lerp(this.smoothAudio, rawAudio, 1 - Math.exp(-audioRate * dt));

      this.phase += dt * (1.35 + this.speed * 1.25);
      const identityMotion = useIdentity ? 0.88 + ((this.visualSeed >>> 12) % 28) / 100 : 1;
      this.orbitAngle += dt * (0.42 + this.speed * 0.52 + this.smoothAudio * 0.95) * identityMotion;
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

      for (let r = 0; r < N; r++) {
        const row = matrix[r];
        const py = y0 + (r + 0.5) * cellSize;
        for (let c = 0; c < N; c++) {
          const phase = row[c] * frameSign; // +1 or -1
          const cr = clampByte(baseR + phase * CHROMA_DELTA[0] * gain);
          const cg = clampByte(baseG + phase * CHROMA_DELTA[1] * gain);
          const cb = clampByte(baseB + phase * CHROMA_DELTA[2] * gain);
          const px = x0 + (c + 0.5) * cellSize;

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

    _drawNebulaClouds(ctx, cx, cy, orbR, fade, activeOptical) {
      // Volumetric multi-lobe cosmic aurora drifting behind particles (no hard bubble border)
      const alphaScale = activeOptical ? 0.45 : 1.0;
      const lobe1X = cx + Math.cos(this.phase * 0.52) * orbR * 0.22;
      const lobe1Y = cy + Math.sin(this.phase * 0.44) * orbR * 0.18;
      const lobe2X = cx - Math.cos(this.phase * 0.41 + 1.2) * orbR * 0.24;
      const lobe2Y = cy - Math.sin(this.phase * 0.58 + 0.8) * orbR * 0.20;

      // Outer deep ambient glow
      const outerHalo = ctx.createRadialGradient(cx, cy, orbR * 0.15, cx, cy, orbR * 1.65);
      outerHalo.addColorStop(0, rgba(this.colorA, (0.26 + this.smoothAudio * 0.22) * fade * alphaScale));
      outerHalo.addColorStop(0.50, rgba(this.colorC, (0.11 + this.flashEnergy * 0.14) * fade * alphaScale));
      outerHalo.addColorStop(1, 'rgba(0,0,0,0)');
      ctx.fillStyle = outerHalo;
      ctx.beginPath();
      ctx.arc(cx, cy, orbR * 1.65, 0, Math.PI * 2);
      ctx.fill();

      if (!activeOptical) {
        ctx.save();
        ctx.globalCompositeOperation = 'lighter';

        const g1 = ctx.createRadialGradient(lobe1X, lobe1Y, orbR * 0.04, lobe1X, lobe1Y, orbR * 0.82);
        g1.addColorStop(0, rgba(this.colorB, (0.22 + this.smoothAudio * 0.16) * fade));
        g1.addColorStop(0.55, rgba(this.colorA, 0.10 * fade));
        g1.addColorStop(1, 'rgba(0,0,0,0)');
        ctx.fillStyle = g1;
        ctx.beginPath();
        ctx.arc(lobe1X, lobe1Y, orbR * 0.82, 0, Math.PI * 2);
        ctx.fill();

        const g2 = ctx.createRadialGradient(lobe2X, lobe2Y, orbR * 0.04, lobe2X, lobe2Y, orbR * 0.76);
        g2.addColorStop(0, rgba(this.colorC, (0.20 + this.flashEnergy * 0.16) * fade));
        g2.addColorStop(0.55, rgba(this.colorA, 0.08 * fade));
        g2.addColorStop(1, 'rgba(0,0,0,0)');
        ctx.fillStyle = g2;
        ctx.beginPath();
        ctx.arc(lobe2X, lobe2Y, orbR * 0.76, 0, Math.PI * 2);
        ctx.fill();

        ctx.restore();
      }
    }

    _draw() {
      const { w, h, dpr } = this._resizeIfNeeded();
      const ctx = this.ctx;
      ctx.clearRect(0, 0, w, h);
      if (this.suppressed) return;

      const now = performance.now();
      let entranceRaw = 1;
      if (this.entrance) {
        entranceRaw = Math.max(0, Math.min(1, (now - this.entrance.startedAt) / this.entrance.duration));
        if (entranceRaw >= 1) {
          this.entrance = null;
          entranceRaw = 1;
        }
      }
      const entranceAlpha = this.entrance
        ? (this.entrance.reducedMotion ? entranceRaw : Math.min(1, Math.pow(entranceRaw, 0.65) * 1.12))
        : 1;
      const entranceRadiusScale = this.entrance && !this.entrance.reducedMotion
        ? (0.45 + 0.55 * (1 - Math.pow(1 - entranceRaw, 2.8)))
        : 1;

      const cx = w * 0.5;
      const cy = h * 0.5;
      const baseR = Math.min(w, h) * 0.34;
      const breath = Math.sin(this.phase) * this.breathAmp;
      const audioBoost = this.state === 'streaming' ? this.smoothAudio * 0.14 : 0;
      const flashBoost = this.flashEnergy * 0.05;
      const disperse = this.dispersion
        ? Math.max(0, Math.min(1, (now - this.dispersion.startedAt) / this.dispersion.duration))
        : 0;
      const isVortex = this.dispersion?.mode === 'vortex';
      const disperseEase = this.dispersion?.reducedMotion
        ? disperse
        : isVortex
          ? Math.pow(disperse, 1.85)
          : 1 - Math.pow(1 - disperse, 3);

      const orbR = baseR * entranceRadiusScale * (this.spread + breath + audioBoost + flashBoost) * (isVortex ? (1 - disperseEase * 0.65) : (1 - disperseEase * 0.18));
      const frameSign = this._currentFrameSign();
      const fade = (1 - disperseEase) * entranceAlpha;
      const opticalReadyScale = this.entrance ? Math.max(0, Math.min(1, (entranceRaw - 0.42) / 0.40)) : 1;
      const activeOptical = Boolean(this.opticalMatrix && this.opticalEnabled && this.opticalStrength > 0.01 && opticalReadyScale > 0.05);

      // 1. Volumetric Nebula Clouds (true deep-space OLED feel, zero soap-bubble stroke)
      this._drawNebulaClouds(ctx, cx, cy, orbR, fade, activeOptical);

      // 2. Subtle orbital framing arc during active pairing
      if (this.state === 'pairing' && !this.dispersion) {
        const ringR = orbR * 1.18;
        ctx.save();
        ctx.strokeStyle = rgba(this.colorB, 0.28 * fade);
        ctx.lineWidth = 1.25 * dpr;
        ctx.beginPath();
        ctx.arc(cx, cy, ringR, this.orbitAngle * 0.45, this.orbitAngle * 0.45 + Math.PI * 1.15);
        ctx.stroke();
        ctx.beginPath();
        ctx.arc(cx, cy, ringR, this.orbitAngle * 0.45 + Math.PI, this.orbitAngle * 0.45 + Math.PI * 1.75);
        ctx.stroke();
        ctx.restore();
      }

      // 3. Handshake / Ping / Tuning pulse waves
      for (const wave of this.waves) {
        const t = wave.progress;
        const eased = 1 - Math.pow(1 - t, 3);
        const radius = wave.direction === 'in'
          ? orbR * (1.75 - eased * 0.85)
          : orbR * (0.82 + eased * 0.95);
        const alpha = (1 - t) * 0.65 * entranceAlpha;
        ctx.strokeStyle = rgba(wave.color, alpha);
        ctx.lineWidth = (2.2 - t * 1.4) * dpr;
        ctx.beginPath();
        ctx.arc(cx, cy, radius, 0, Math.PI * 2);
        ctx.stroke();
      }

      // 4. Embedded Invisible Optical Label (Temporal Chrominance Modulation layer for Camera2 / WebRTC scanner)
      let optInfo = null;
      if (activeOptical) {
        const savedStrength = this.opticalStrength;
        this.opticalStrength = savedStrength * opticalReadyScale;
        optInfo = this._drawOpticalNebulaLayer(ctx, cx, cy, orbR, frameSign);
        this.opticalStrength = savedStrength;
      }

      // 5. Differential Multi-Stream 3D Particle Sphere (Apple Watch pairing cloud physics)
      const baseRotX = Math.sin(this.phase * 0.32) * 0.32 + this.pointerY * 0.28;
      const cosX = Math.cos(baseRotX);
      const sinX = Math.sin(baseRotX);
      const fov = 3.2;
      const stereoDelta = Math.abs(this.audioL - this.audioR) * 0.14;

      const count = this.particles.length;
      for (let i = 0; i < count; i++) {
        const p = this.particles[i];
        // Startup materialization: staggered spiral convergence from wide cosmic scatter
        let localEntEase = 1;
        let localEntSwirl = 0;
        if (this.entrance && !this.entrance.reducedMotion) {
          const pEntRaw = Math.max(0, Math.min(1, (entranceRaw - p.seed * 0.28) / 0.72));
          // Smooth spring-like overshoot & settle into orbital plane
          localEntEase = 1 - Math.pow(1 - pEntRaw, 3.2);
          localEntSwirl = (1 - localEntEase) * 2.25;
        }

        // Differential angular velocity + organic spirograph precession per stream
        const streamAngle = this.orbitAngle * p.orbitRate + p.stream * 0.45 + localEntSwirl + (isVortex ? disperseEase * 5.2 : 0);
        const cosY = Math.cos(streamAngle + this.pointerX * 0.34);
        const sinY = Math.sin(streamAngle + this.pointerX * 0.34);

        const ribbonWave = Math.sin(this.phase * 1.45 + p.seed * 14 + p.stream) * (0.045 + this.smoothAudio * 0.14 + stereoDelta);
        const wobble = 1 + ribbonWave + this.flashEnergy * 0.04;

        const mx = localEntEase < 1 ? lerp(p.sx, p.x, localEntEase) : p.x;
        const my = localEntEase < 1 ? lerp(p.sy, p.y, localEntEase) : p.y;
        const mz = localEntEase < 1 ? lerp(p.sz, p.z, localEntEase) : p.z;

        let x1 = mx * cosY - mz * sinY;
        let z1 = mx * sinY + mz * cosY;
        let y2 = my * cosX - z1 * sinX;
        let z2 = my * sinX + z1 * cosX;

        // Subtle organic swirl turbulence along Y
        const swirlOffset = Math.sin(this.phase * 0.9 + p.seed2 * 9.0) * 0.045 * localEntEase;
        y2 += swirlOffset;

        const persp = fov / Math.max(1.2, fov - z2);
        const depth = Math.max(0, Math.min(1, (z2 + 1.1) / 2.2));
        const proj = this._projected[i];
        proj.px = cx + x1 * orbR * 0.96 * wobble * persp;
        proj.py = cy + y2 * orbR * 0.96 * wobble * persp;
        proj.z2 = z2;
        proj.depth = depth;
        proj.persp = persp;
        proj.seed = p.seed;
        proj.size = p.size;
        proj.band = p.band;
        proj.stream = p.stream;
        proj.entAlpha = localEntEase < 1 ? Math.min(1, localEntEase * 1.2) : 1;
      }

      this._projected.sort((a, b) => a.z2 - b.z2);

      ctx.save();
      if (!activeOptical) {
        ctx.globalCompositeOperation = 'lighter';
      }

      for (let i = 0; i < count; i++) {
        const pt = this._projected[i];
        // Blend smoothly across all 3 nebula colors based on stream and seed
        const mix = pt.seed;
        const triMix = (pt.stream % 2 === 0);
        const targetSecond = triMix ? this.colorB : this.colorC;
        let r = lerp(this.colorA[0], targetSecond[0], mix);
        let g = lerp(this.colorA[1], targetSecond[1], mix);
        let b = lerp(this.colorA[2], targetSecond[2], mix);

        // Foreground white-hot highlight on closest core particles (cosmic shimmer)
        if (pt.band === 0 && pt.depth > 0.65 && !activeOptical) {
          const hot = (pt.depth - 0.65) * 0.85;
          r = lerp(r, 255, hot);
          g = lerp(g, 255, hot);
          b = lerp(b, 255, hot);
        }

        // Preserve exact temporal chrominance modulation inside optical pairing grid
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
        let alpha = (pt.band === 2 ? 0.24 : 0.28 + pt.depth * 0.68) * (this.state === 'disconnected' ? 0.42 : 1) * (pt.entAlpha ?? 1) * entranceAlpha;
        let rad = pt.size * dpr * (0.58 + pt.depth * 0.62 + this.smoothAudio * 0.26) * pt.persp;

        if (this.dispersion) {
          if (isVortex && !this.dispersion.reducedMotion) {
            // Apple Watch success: particles spiral smoothly inward into a luminous confirmation center
            const dx = px - cx;
            const dy = py - cy;
            const dist = Math.hypot(dx, dy);
            const swirlAngle = Math.atan2(dy, dx) + disperseEase * 3.8;
            const shrink = 1 - disperseEase * 0.94;
            px = cx + Math.cos(swirlAngle) * dist * shrink;
            py = cy + Math.sin(swirlAngle) * dist * shrink;
            alpha *= disperse < 0.72 ? 1 : Math.max(0, 1 - (disperse - 0.72) / 0.28);
            rad *= 1 - disperseEase * 0.45;
          } else {
            const dx = px - cx;
            const dy = py - cy;
            const angle = Math.atan2(dy, dx) + Math.sin(pt.seed * 31 + this.visualSeed) * 0.45;
            const distance = (0.3 + pt.seed * 0.9) * orbR * disperseEase;
            px += Math.cos(angle) * distance;
            py += Math.sin(angle) * distance;
            alpha *= (1 - disperse);
            rad *= 1 - disperse * 0.6;
          }
        }

        // Soft bokeh halo on bright foreground particles (no extra gradient allocation)
        if (!activeOptical && pt.depth > 0.56 && alpha > 0.25) {
          ctx.fillStyle = rgba([r, g, b], alpha * 0.20);
          ctx.beginPath();
          ctx.arc(px, py, rad * 2.5, 0, Math.PI * 2);
          ctx.fill();
        }

        ctx.fillStyle = rgba([r, g, b], alpha);
        ctx.beginPath();
        ctx.arc(px, py, rad, 0, Math.PI * 2);
        ctx.fill();
      }
      ctx.restore();

      // Luminous center convergence bloom on Apple Watch vortex completion
      if (isVortex && disperse > 0.35) {
        const peak = Math.sin(Math.min(1, (disperse - 0.35) / 0.65) * Math.PI);
        const flashR = orbR * (0.28 + peak * 0.42);
        const cGrad = ctx.createRadialGradient(cx, cy, 0, cx, cy, flashR);
        cGrad.addColorStop(0, `rgba(255, 255, 255, ${0.85 * peak})`);
        cGrad.addColorStop(0.45, rgba([48, 209, 88], 0.55 * peak));
        cGrad.addColorStop(1, 'rgba(0,0,0,0)');
        ctx.fillStyle = cGrad;
        ctx.beginPath();
        ctx.arc(cx, cy, flashR, 0, Math.PI * 2);
        ctx.fill();
      }

      if (this.dispersion && disperse >= 1 && !this.dispersion.completed) {
        this.dispersion.completed = true;
        this.dispersion.onComplete?.();
      }

      // 6. Orbiting satellite nodes for linked listener devices
      if (this.satellites.length > 0 && !this.dispersion) {
        const satOrbitR = orbR * 1.32;
        ctx.strokeStyle = 'rgba(255, 255, 255, 0.08)';
        ctx.lineWidth = 1 * dpr;
        ctx.beginPath();
        ctx.arc(cx, cy, satOrbitR, 0, Math.PI * 2);
        ctx.stroke();

        const satCount = this.satellites.length;
        for (let i = 0; i < satCount; i++) {
          const sat = this.satellites[i];
          const angle = this.orbitAngle * 0.72 + (i * Math.PI * 2) / satCount;
          const sx = cx + Math.cos(angle) * satOrbitR;
          const sy = cy + Math.sin(angle) * satOrbitR;
          const satColor = sat.muted
            ? [255, 159, 10]
            : sat.ready ? [48, 209, 88] : [56, 204, 255];

          ctx.fillStyle = rgba(satColor, 0.28);
          ctx.beginPath();
          ctx.arc(sx, sy, (8 + this.smoothAudio * 3.5) * dpr, 0, Math.PI * 2);
          ctx.fill();

          ctx.fillStyle = rgba(satColor, 0.96);
          ctx.beginPath();
          ctx.arc(sx, sy, 3.8 * dpr, 0, Math.PI * 2);
          ctx.fill();

          ctx.strokeStyle = 'rgba(255,255,255,0.80)';
          ctx.lineWidth = 1 * dpr;
          ctx.stroke();
        }
      }
    }
  }

  global.SoundBeamOrb = SoundBeamOrb;
})(window);
