/**
 * SoundBeamOrbScanner — Computer Vision pipeline for decoding Temporal Chrominance
 * Modulated Particle Cloud Orbs (Frame Differencing + Matched Chrominance Filter + RS(16,11)).
 */
(function (root, factory) {
  if (typeof module === 'object' && module.exports) {
    module.exports = factory(require('./optical-codec.js'));
  } else {
    root.SoundBeamOrbScanner = factory(root.SoundBeamOptic);
  }
})(typeof globalThis !== 'undefined' ? globalThis : this, function (Optic) {
  const ROI_SIZE = 120;

  /**
   * Extract a 120x120 temporal chrominance difference map from two RGBA frames
   * (either full canvas ImageData or ROI pixel arrays of width w, height h).
   */
  function computeRgbaDiffRoi(prevRgba, currRgba, w, h, roiSize = ROI_SIZE) {
    const size = Math.min(w, h);
    const startX = Math.floor((w - size) * 0.5);
    const startY = Math.floor((h - size) * 0.5);
    const diff = new Float32Array(roiSize * roiSize);

    for (let ry = 0; ry < roiSize; ry++) {
      const sy = startY + Math.floor(((ry + 0.5) / roiSize) * size);
      const rowOff = sy * w;
      for (let rx = 0; rx < roiSize; rx++) {
        const sx = startX + Math.floor(((rx + 0.5) / roiSize) * size);
        const idx = (rowOff + sx) * 4;
        const dR = currRgba[idx] - prevRgba[idx];
        const dG = currRgba[idx + 1] - prevRgba[idx + 1];
        const dB = currRgba[idx + 2] - prevRgba[idx + 2];
        // Matched filter for isoluminant vector [+50, -34, +42]
        diff[ry * roiSize + rx] = 0.9 * dR - 1.1 * dG + 0.8 * dB;
      }
    }
    return diff;
  }

  /**
   * Locate the 12x12 modulated orb grid inside a chrominance difference ROI
   * and run multi-scale/offset alignment + Reed-Solomon decoding.
   */
  function decodeFromDiffRoi(diff, roiSize = ROI_SIZE) {
    let maxAbs = 0;
    for (let i = 0; i < diff.length; i++) {
      const a = Math.abs(diff[i]);
      if (a > maxAbs) maxAbs = a;
    }
    if (maxAbs < 14) return { decoded: null, energy: 0 };

    const thresh = Math.max(12, maxAbs * 0.26);
    let sumW = 0;
    let sumX = 0;
    let sumY = 0;
    let activeCount = 0;

    for (let y = 0; y < roiSize; y++) {
      const row = y * roiSize;
      for (let x = 0; x < roiSize; x++) {
        const a = Math.abs(diff[row + x]);
        if (a > thresh) {
          sumW += a;
          sumX += x * a;
          sumY += y * a;
          activeCount++;
        }
      }
    }

    const energy = Math.min(1, maxAbs / 90);
    if (activeCount < 48 || sumW <= 0) return { decoded: null, energy };

    const mx = sumX / sumW;
    const my = sumY / sumW;

    let varX = 0;
    let varY = 0;
    for (let y = 0; y < roiSize; y++) {
      const row = y * roiSize;
      for (let x = 0; x < roiSize; x++) {
        const a = Math.abs(diff[row + x]);
        if (a > thresh) {
          varX += a * (x - mx) * (x - mx);
          varY += a * (y - my) * (y - my);
        }
      }
    }
    const sx = Math.sqrt(varX / sumW);
    const sy = Math.sqrt(varY / sumW);
    const sigma = Math.max(sx, sy);
    if (sigma < 8) return { decoded: null, energy };

    const N = Optic.GRID_SIZE;
    const scales = [1.68, 1.56, 1.80, 1.44];
    const offsets = [[0, 0], [-1.5, 0], [1.5, 0], [0, -1.5], [0, 1.5]];
    const samples = new Float32Array(N * N);
    let bestSamples = null;

    for (const scale of scales) {
      const half = Math.max(14, sigma * scale);
      const cell = (half * 2) / N;
      for (const [ox, oy] of offsets) {
        const x0 = mx - half + ox;
        const y0 = my - half + oy;
        for (let r = 0; r < N; r++) {
          const cy = y0 + (r + 0.5) * cell;
          for (let c = 0; c < N; c++) {
            const cx = x0 + (c + 0.5) * cell;
            // Average 3x3 sub-window around cell center for noise immunity
            let acc = 0;
            let cnt = 0;
            const step = Math.max(0.75, cell * 0.24);
            for (let dy = -1; dy <= 1; dy++) {
              const py = Math.round(cy + dy * step);
              if (py < 0 || py >= roiSize) continue;
              for (let dx = -1; dx <= 1; dx++) {
                const px = Math.round(cx + dx * step);
                if (px < 0 || px >= roiSize) continue;
                acc += diff[py * roiSize + px];
                cnt++;
              }
            }
            samples[r * N + c] = cnt > 0 ? acc / cnt : 0;
          }
        }
        if (!bestSamples) bestSamples = new Float32Array(samples);
        const decoded = Optic.decodeFromSampledMatrix(samples);
        if (decoded) {
          return { decoded, energy: 1, samples };
        }
      }
    }

    return { decoded: null, energy, samples: bestSamples };
  }

  class CameraOrbScanner {
    constructor(videoEl, options = {}) {
      this.video = videoEl;
      this.onDetected = options.onDetected || (() => {});
      this.onEnergy = options.onEnergy || (() => {});
      this.onError = options.onError || (() => {});
      this._canvas = document.createElement('canvas');
      this._ctx = this._canvas.getContext('2d', { willReadFrequently: true });
      this._prevFrame = null;
      this._running = false;
      this._stream = null;
      this._raf = null;
      this._temporalHistory = [];
    }

    async start() {
      if (this._running) return;
      try {
        this._stream = await navigator.mediaDevices.getUserMedia({
          video: {
            facingMode: { ideal: 'environment' },
            width: { ideal: 640 },
            height: { ideal: 480 },
            frameRate: { ideal: 60, min: 24 },
          },
          audio: false,
        });
        this.video.srcObject = this._stream;
        await this.video.play();
        this._running = true;
        this._loop();
      } catch (err) {
        this.onError(err);
      }
    }

    stop() {
      this._running = false;
      if (this._raf) cancelAnimationFrame(this._raf);
      this._raf = null;
      if (this._stream) {
        for (const track of this._stream.getTracks()) track.stop();
        this._stream = null;
      }
      this._prevFrame = null;
      this._temporalHistory = [];
    }

    _loop() {
      if (!this._running) return;
      if (this.video.readyState >= 2 && this.video.videoWidth > 0) {
        const vw = this.video.videoWidth;
        const vh = this.video.videoHeight;
        const crop = Math.min(vw, vh);
        const target = 160;
        if (this._canvas.width !== target || this._canvas.height !== target) {
          this._canvas.width = target;
          this._canvas.height = target;
        }
        const sx = (vw - crop) * 0.5;
        const sy = (vh - crop) * 0.5;
        this._ctx.drawImage(this.video, sx, sy, crop, crop, 0, 0, target, target);
        const rgba = this._ctx.getImageData(0, 0, target, target).data;

        if (this._prevFrame && this._prevFrame.length === rgba.length) {
          const diff = computeRgbaDiffRoi(this._prevFrame, rgba, target, target, ROI_SIZE);
          const { decoded, energy, samples } = decodeFromDiffRoi(diff, ROI_SIZE);
          this.onEnergy(energy);
          if (decoded) {
            this.stop();
            this.onDetected(decoded);
            return;
          }
          // Temporal accumulation across recent polarity-aligned sample grids
          if (samples && energy > 0.2) {
            this._temporalHistory.push(samples);
            if (this._temporalHistory.length > 5) this._temporalHistory.shift();
            if (this._temporalHistory.length >= 3) {
              const acc = new Float32Array(samples.length);
              const ref = this._temporalHistory[0];
              for (const s of this._temporalHistory) {
                let dot = 0;
                for (let i = 0; i < acc.length; i++) dot += ref[i] * s[i];
                const sign = dot >= 0 ? 1 : -1;
                for (let i = 0; i < acc.length; i++) acc[i] += s[i] * sign;
              }
              const accDecoded = Optic.decodeFromSampledMatrix(acc);
              if (accDecoded) {
                this.stop();
                this.onDetected(accDecoded);
                return;
              }
            }
          }
        }
        this._prevFrame = new Uint8ClampedArray(rgba);
      }
      this._raf = requestAnimationFrame(() => this._loop());
    }
  }

  return {
    ROI_SIZE,
    computeRgbaDiffRoi,
    decodeFromDiffRoi,
    CameraOrbScanner,
  };
});
