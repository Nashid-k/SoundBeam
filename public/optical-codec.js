/**
 * SoundBeamOptic — Temporal Chrominance Modulation 2D Optical Label Codec (SB-OPTIC v1).
 * Encodes (protocol, IPv4, port, 24-bit OOB pairing token, CRC-8) into a 16-byte
 * Reed-Solomon RS(16, 11) codeword mapped across a 12x12 matrix inside the swirling orb.
 */
(function (root, factory) {
  if (typeof module === 'object' && module.exports) {
    module.exports = factory();
  } else {
    root.SoundBeamOptic = factory();
  }
})(typeof globalThis !== 'undefined' ? globalThis : this, function () {
  const GRID_SIZE = 12;
  const TOTAL_BYTES = 16;
  const DATA_BYTES = 11;
  const NSYM = 5;
  const MAGIC_NIBBLE = 0xA0;

  // GF(256) with primitive polynomial 0x11d (x^8 + x^4 + x^3 + x^2 + 1)
  const GF_EXP = new Uint8Array(512);
  const GF_LOG = new Uint8Array(256);
  (function initGalois() {
    let x = 1;
    for (let i = 0; i < 255; i++) {
      GF_EXP[i] = x;
      GF_LOG[x] = i;
      x <<= 1;
      if (x & 0x100) x ^= 0x11d;
    }
    for (let i = 255; i < 512; i++) {
      GF_EXP[i] = GF_EXP[i - 255];
    }
  })();

  function gfMul(a, b) {
    if (a === 0 || b === 0) return 0;
    return GF_EXP[GF_LOG[a] + GF_LOG[b]];
  }

  function gfDiv(a, b) {
    if (b === 0) throw new Error('GF divide by zero');
    if (a === 0) return 0;
    return GF_EXP[(GF_LOG[a] + 255 - GF_LOG[b]) % 255];
  }

  function gfPow(x, power) {
    if (power === 0) return 1;
    if (x === 0) return 0;
    return GF_EXP[(GF_LOG[x] * power) % 255];
  }

  function gfPolyMul(p, q) {
    const res = new Uint8Array(p.length + q.length - 1);
    for (let j = 0; j < q.length; j++) {
      for (let i = 0; i < p.length; i++) {
        res[i + j] ^= gfMul(p[i], q[j]);
      }
    }
    return res;
  }

  function gfPolyEval(poly, x) {
    let y = poly[0];
    for (let i = 1; i < poly.length; i++) {
      y = gfMul(y, x) ^ poly[i];
    }
    return y;
  }

  const RS_GENERATOR = (function buildGenerator() {
    let g = new Uint8Array([1]);
    for (let i = 0; i < NSYM; i++) {
      g = gfPolyMul(g, new Uint8Array([1, gfPow(2, i)]));
    }
    return g;
  })();

  function rsEncode(msgBytes) {
    if (msgBytes.length !== DATA_BYTES) {
      throw new Error(`Expected ${DATA_BYTES} data bytes`);
    }
    const out = new Uint8Array(TOTAL_BYTES);
    out.set(msgBytes, 0);
    for (let i = 0; i < DATA_BYTES; i++) {
      const coef = out[i];
      if (coef !== 0) {
        for (let j = 1; j < RS_GENERATOR.length; j++) {
          out[i + j] ^= gfMul(RS_GENERATOR[j], coef);
        }
      }
    }
    out.set(msgBytes, 0);
    return out;
  }

  function rsDecode(received) {
    const msg = new Uint8Array(received);
    const synd = new Uint8Array(NSYM);
    let hasErrors = false;
    for (let i = 0; i < NSYM; i++) {
      const s = gfPolyEval(msg, gfPow(2, i));
      synd[i] = s;
      if (s !== 0) hasErrors = true;
    }
    if (!hasErrors) return msg.slice(0, DATA_BYTES);

    // Berlekamp-Massey (polynomials stored descending: highest degree at index 0)
    let errLoc = [1];
    let oldLoc = [1];
    for (let i = 0; i < NSYM; i++) {
      let delta = synd[i];
      for (let j = 1; j < errLoc.length; j++) {
        delta ^= gfMul(errLoc[errLoc.length - 1 - j], synd[i - j]);
      }
      oldLoc.push(0); // multiply oldLoc by x (descending order)
      if (delta !== 0) {
        if (oldLoc.length > errLoc.length) {
          const newLoc = oldLoc.map((v) => gfMul(v, delta));
          oldLoc = errLoc.map((v) => gfDiv(v, delta));
          errLoc = newLoc;
        }
        const offset = errLoc.length - oldLoc.length;
        for (let k = 0; k < oldLoc.length; k++) {
          errLoc[offset + k] ^= gfMul(delta, oldLoc[k]);
        }
      }
    }

    // Trim leading zeros
    while (errLoc.length > 1 && errLoc[0] === 0) errLoc.shift();
    const errs = errLoc.length - 1;
    if (errs === 0 || errs * 2 > NSYM) return null;

    // Chien search (find message byte indices 0..TOTAL_BYTES-1 where errLoc(alpha^-(TOTAL_BYTES-1-pos)) == 0)
    const errPos = [];
    for (let pos = 0; pos < TOTAL_BYTES; pos++) {
      const power = TOTAL_BYTES - 1 - pos;
      if (gfPolyEval(errLoc, gfPow(2, (255 - power) % 255)) === 0) {
        errPos.push(pos);
      }
    }
    if (errPos.length !== errs) return null;

    // Forney algorithm (fcr = 0)
    // syndPoly descending: S_{NSYM-1}*x^{NSYM-1} + ... + S_0
    const syndDesc = new Uint8Array(NSYM);
    for (let i = 0; i < NSYM; i++) syndDesc[NSYM - 1 - i] = synd[i];
    const prod = gfPolyMul(syndDesc, new Uint8Array(errLoc));
    const errEval = prod.slice(prod.length - NSYM);

    // Formal derivative of errLoc (descending)
    const deg = errLoc.length - 1;
    const errLocPrime = [];
    for (let i = 0; i < deg; i++) {
      const pwr = deg - i;
      errLocPrime.push((pwr & 1) ? errLoc[i] : 0);
    }

    for (let idx = 0; idx < errPos.length; idx++) {
      const pos = errPos[idx];
      const power = TOTAL_BYTES - 1 - pos;
      const xInv = gfPow(2, (255 - power) % 255);
      const y = gfPolyEval(errEval, xInv);
      const denom = gfPolyEval(errLocPrime, xInv);
      if (denom === 0) return null;
      // Since fcr = 0, multiplier X_k^(1-fcr) = X_k = alpha^power
      const mag = gfMul(gfPow(2, power), gfDiv(y, denom));
      msg[pos] ^= mag;
    }

    for (let i = 0; i < NSYM; i++) {
      if (gfPolyEval(msg, gfPow(2, i)) !== 0) return null;
    }
    return msg.slice(0, DATA_BYTES);
  }

  function crc8(bytes) {
    let crc = 0x5A;
    for (let i = 0; i < bytes.length; i++) {
      crc ^= bytes[i];
      for (let b = 0; b < 8; b++) {
        crc = (crc & 0x80) ? ((crc << 1) ^ 0x07) & 0xFF : (crc << 1) & 0xFF;
      }
    }
    return crc;
  }

  function isPilotCell(r, c) {
    return (r < 2 || r >= GRID_SIZE - 2) && (c < 2 || c >= GRID_SIZE - 2);
  }

  /**
   * 4 asymmetric 2x2 corner anchors so all 8 (rotation x polarity) states are distinct:
   * TL: [+1, +1; +1, +1]  TR: [+1, +1; +1, +1]
   * BL: [+1, +1; +1, -1]  BR: [-1, -1; -1, -1]
   */
  function pilotValue(r, c) {
    if (r < 2 && c < 2) return 1;
    if (r < 2 && c >= GRID_SIZE - 2) return 1;
    if (r >= GRID_SIZE - 2 && c < 2) return (r === GRID_SIZE - 1 && c === 1) ? -1 : 1;
    if (r >= GRID_SIZE - 2 && c >= GRID_SIZE - 2) return -1;
    return 0;
  }

  function parseIpv4(hostname) {
    const parts = String(hostname || '').trim().split('.');
    if (parts.length !== 4) return null;
    const nums = parts.map((p) => Number(p));
    if (nums.some((n, i) => !Number.isInteger(n) || n < 0 || n > 255 || !/^\d+$/.test(parts[i]))) {
      return null;
    }
    return nums;
  }

  function parseTokenHex(token) {
    const clean = String(token || '').replace(/[^0-9a-fA-F]/g, '').padStart(6, '0').slice(0, 6);
    return [
      parseInt(clean.slice(0, 2), 16) || 0,
      parseInt(clean.slice(2, 4), 16) || 0,
      parseInt(clean.slice(4, 6), 16) || 0,
    ];
  }

  function formatTokenHex(b0, b1, b2) {
    return [b0, b1, b2].map((b) => b.toString(16).padStart(2, '0')).join('');
  }

  function encodePayload({ serverUrl, oobToken }) {
    const parsed = new URL(serverUrl);
    const ip = parseIpv4(parsed.hostname);
    if (!ip) {
      throw new Error('Optical orb pairing requires a LAN IPv4 server address.');
    }
    const isHttps = parsed.protocol === 'https:';
    const port = parsed.port ? Number(parsed.port) : (isHttps ? 443 : 80);
    if (!Number.isInteger(port) || port < 1 || port > 65535) {
      throw new Error('Invalid server port for optical encoding.');
    }
    const tokenBytes = parseTokenHex(oobToken);

    const payload = new Uint8Array(DATA_BYTES);
    payload[0] = MAGIC_NIBBLE | (isHttps ? 0x01 : 0x00);
    payload[1] = ip[0];
    payload[2] = ip[1];
    payload[3] = ip[2];
    payload[4] = ip[3];
    payload[5] = (port >> 8) & 0xFF;
    payload[6] = port & 0xFF;
    payload[7] = tokenBytes[0];
    payload[8] = tokenBytes[1];
    payload[9] = tokenBytes[2];
    payload[10] = crc8(payload.subarray(0, 10));

    return rsEncode(payload);
  }

  function encodeToMatrix({ serverUrl, oobToken }) {
    const codeword = encodePayload({ serverUrl, oobToken });
    const matrix = Array.from({ length: GRID_SIZE }, () => new Int8Array(GRID_SIZE));
    let bitIdx = 0;

    for (let r = 0; r < GRID_SIZE; r++) {
      for (let c = 0; c < GRID_SIZE; c++) {
        if (isPilotCell(r, c)) {
          matrix[r][c] = pilotValue(r, c);
        } else {
          const byteIdx = bitIdx >> 3;
          const bitOffset = 7 - (bitIdx & 7);
          const bit = (codeword[byteIdx] >> bitOffset) & 1;
          matrix[r][c] = bit ? 1 : -1;
          bitIdx++;
        }
      }
    }
    return matrix;
  }

  function decodeCodeword(rawBytes) {
    if (!rawBytes || rawBytes.length !== TOTAL_BYTES) return null;
    const data = rsDecode(rawBytes);
    if (!data) return null;
    if ((data[0] & 0xF0) !== MAGIC_NIBBLE) return null;
    if (crc8(data.subarray(0, 10)) !== data[10]) return null;

    const isHttps = Boolean(data[0] & 0x01);
    const ip = `${data[1]}.${data[2]}.${data[3]}.${data[4]}`;
    const port = (data[5] << 8) | data[6];
    if (port < 1 || port > 65535) return null;
    const oobToken = formatTokenHex(data[7], data[8], data[9]);
    const protocol = isHttps ? 'https' : 'http';
    const defaultPort = isHttps ? 443 : 80;
    const serverUrl = port === defaultPort ? `${protocol}://${ip}` : `${protocol}://${ip}:${port}`;

    return { serverUrl, oobToken, ip, port, isHttps };
  }

  /**
   * Rotate/flip a 12x12 sampled float grid and test all 8 (rotation x polarity) symmetries.
   * Returns decoded payload on success or null.
   */
  function decodeFromSampledMatrix(samples12x12) {
    const candidates = [];
    for (let rot = 0; rot < 4; rot++) {
      for (const pol of [1, -1]) {
        let pilotScore = 0;
        for (let r = 0; r < GRID_SIZE; r++) {
          for (let c = 0; c < GRID_SIZE; c++) {
            if (!isPilotCell(r, c)) continue;
            const [sr, sc] = rotateCoord(r, c, rot);
            const val = samples12x12[sr * GRID_SIZE + sc] * pol;
            pilotScore += val * pilotValue(r, c);
          }
        }
        candidates.push({ rot, pol, pilotScore });
      }
    }

    candidates.sort((a, b) => b.pilotScore - a.pilotScore);
    for (let k = 0; k < 2; k++) {
      const { rot, pol, pilotScore } = candidates[k];
      if (pilotScore <= 0) continue;
      const bytes = new Uint8Array(TOTAL_BYTES);
      let bitIdx = 0;
      for (let r = 0; r < GRID_SIZE; r++) {
        for (let c = 0; c < GRID_SIZE; c++) {
          if (isPilotCell(r, c)) continue;
          const [sr, sc] = rotateCoord(r, c, rot);
          const bit = samples12x12[sr * GRID_SIZE + sc] * pol >= 0 ? 1 : 0;
          bytes[bitIdx >> 3] |= bit << (7 - (bitIdx & 7));
          bitIdx++;
        }
      }
      const decoded = decodeCodeword(bytes);
      if (decoded) return { ...decoded, pilotScore, rot, pol };
    }
    return null;
  }

  function rotateCoord(r, c, rot) {
    const max = GRID_SIZE - 1;
    if (rot === 0) return [r, c];
    if (rot === 1) return [max - c, r];
    if (rot === 2) return [max - r, max - c];
    return [c, max - r];
  }

  return {
    GRID_SIZE,
    TOTAL_BYTES,
    DATA_BYTES,
    isPilotCell,
    pilotValue,
    encodePayload,
    encodeToMatrix,
    decodeCodeword,
    decodeFromSampledMatrix,
  };
});
