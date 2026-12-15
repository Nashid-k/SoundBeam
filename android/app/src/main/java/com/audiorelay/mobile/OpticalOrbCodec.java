package com.audiorelay.mobile;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * OpticalOrbCodec — Java counterpart of SoundBeamOptic (SB-OPTIC v1).
 * Decodes 12x12 Temporal Chrominance Modulated particle-cloud matrices with
 * Reed-Solomon RS(16, 11) error correction and CRC-8 verification.
 */
public final class OpticalOrbCodec {
    public static final int GRID_SIZE = 12;
    public static final int TOTAL_BYTES = 16;
    public static final int DATA_BYTES = 11;
    public static final int NSYM = 5;
    public static final int ROI_SIZE = 120;
    private static final int MAGIC_NIBBLE = 0xA0;

    private static final int[] GF_EXP = new int[512];
    private static final int[] GF_LOG = new int[256];

    static {
        int x = 1;
        for (int i = 0; i < 255; i++) {
            GF_EXP[i] = x;
            GF_LOG[x] = i;
            x <<= 1;
            if ((x & 0x100) != 0) x ^= 0x11d;
        }
        for (int i = 255; i < 512; i++) {
            GF_EXP[i] = GF_EXP[i - 255];
        }
    }

    public static final class DecodedOrb {
        public final String serverUrl;
        public final String oobToken;
        public final float pilotScore;

        public DecodedOrb(String serverUrl, String oobToken, float pilotScore) {
            this.serverUrl = serverUrl;
            this.oobToken = oobToken;
            this.pilotScore = pilotScore;
        }
    }

    public static final class DiffDecodeResult {
        public final DecodedOrb decoded;
        public final float energy;
        public final float[] samples;

        public DiffDecodeResult(DecodedOrb decoded, float energy, float[] samples) {
            this.decoded = decoded;
            this.energy = energy;
            this.samples = samples;
        }
    }

    private OpticalOrbCodec() {
    }

    private static int gfMul(int a, int b) {
        if (a == 0 || b == 0) return 0;
        return GF_EXP[GF_LOG[a] + GF_LOG[b]];
    }

    private static int gfDiv(int a, int b) {
        if (b == 0) return 0;
        if (a == 0) return 0;
        return GF_EXP[(GF_LOG[a] + 255 - GF_LOG[b]) % 255];
    }

    private static int gfPow(int x, int power) {
        if (power == 0) return 1;
        if (x == 0) return 0;
        return GF_EXP[(GF_LOG[x] * power) % 255];
    }

    private static int[] gfPolyMul(int[] p, int[] q) {
        int[] res = new int[p.length + q.length - 1];
        for (int j = 0; j < q.length; j++) {
            for (int i = 0; i < p.length; i++) {
                res[i + j] ^= gfMul(p[i], q[j]);
            }
        }
        return res;
    }

    private static int gfPolyEval(int[] poly, int x) {
        int y = poly[0];
        for (int i = 1; i < poly.length; i++) {
            y = gfMul(y, x) ^ poly[i];
        }
        return y;
    }

    private static int[] rsDecode(int[] received) {
        int[] msg = Arrays.copyOf(received, received.length);
        int[] synd = new int[NSYM];
        boolean hasErrors = false;
        for (int i = 0; i < NSYM; i++) {
            int s = gfPolyEval(msg, gfPow(2, i));
            synd[i] = s;
            if (s != 0) hasErrors = true;
        }
        if (!hasErrors) return Arrays.copyOf(msg, DATA_BYTES);

        int[] errLoc = new int[]{1};
        int[] oldLoc = new int[]{1};
        for (int i = 0; i < NSYM; i++) {
            int delta = synd[i];
            for (int j = 1; j < errLoc.length; j++) {
                delta ^= gfMul(errLoc[errLoc.length - 1 - j], synd[i - j]);
            }
            oldLoc = Arrays.copyOf(oldLoc, oldLoc.length + 1);
            if (delta != 0) {
                if (oldLoc.length > errLoc.length) {
                    int[] newLoc = new int[oldLoc.length];
                    int[] nextOld = new int[errLoc.length];
                    for (int k = 0; k < oldLoc.length; k++) newLoc[k] = gfMul(oldLoc[k], delta);
                    for (int k = 0; k < errLoc.length; k++) nextOld[k] = gfDiv(errLoc[k], delta);
                    errLoc = newLoc;
                    oldLoc = nextOld;
                }
                int offset = errLoc.length - oldLoc.length;
                for (int k = 0; k < oldLoc.length; k++) {
                    errLoc[offset + k] ^= gfMul(delta, oldLoc[k]);
                }
            }
        }

        int lead = 0;
        while (lead < errLoc.length - 1 && errLoc[lead] == 0) lead++;
        if (lead > 0) errLoc = Arrays.copyOfRange(errLoc, lead, errLoc.length);

        int errs = errLoc.length - 1;
        if (errs == 0 || errs * 2 > NSYM) return null;

        List<Integer> errPos = new ArrayList<>();
        for (int pos = 0; pos < TOTAL_BYTES; pos++) {
            int power = TOTAL_BYTES - 1 - pos;
            if (gfPolyEval(errLoc, gfPow(2, (255 - power) % 255)) == 0) {
                errPos.add(pos);
            }
        }
        if (errPos.size() != errs) return null;

        int[] syndDesc = new int[NSYM];
        for (int i = 0; i < NSYM; i++) syndDesc[NSYM - 1 - i] = synd[i];
        int[] prod = gfPolyMul(syndDesc, errLoc);
        int[] errEval = Arrays.copyOfRange(prod, prod.length - NSYM, prod.length);

        int deg = errLoc.length - 1;
        int[] errLocPrime = new int[deg];
        for (int i = 0; i < deg; i++) {
            int pwr = deg - i;
            errLocPrime[i] = (pwr & 1) != 0 ? errLoc[i] : 0;
        }

        for (int pos : errPos) {
            int power = TOTAL_BYTES - 1 - pos;
            int xInv = gfPow(2, (255 - power) % 255);
            int y = gfPolyEval(errEval, xInv);
            int denom = gfPolyEval(errLocPrime, xInv);
            if (denom == 0) return null;
            int mag = gfMul(gfPow(2, power), gfDiv(y, denom));
            msg[pos] ^= mag;
        }

        for (int i = 0; i < NSYM; i++) {
            if (gfPolyEval(msg, gfPow(2, i)) != 0) return null;
        }
        return Arrays.copyOf(msg, DATA_BYTES);
    }

    private static int crc8(int[] bytes, int len) {
        int crc = 0x5A;
        for (int i = 0; i < len; i++) {
            crc ^= bytes[i];
            for (int b = 0; b < 8; b++) {
                crc = ((crc & 0x80) != 0) ? ((crc << 1) ^ 0x07) & 0xFF : (crc << 1) & 0xFF;
            }
        }
        return crc;
    }

    public static boolean isPilotCell(int r, int c) {
        return (r < 2 || r >= GRID_SIZE - 2) && (c < 2 || c >= GRID_SIZE - 2);
    }

    public static int pilotValue(int r, int c) {
        if (r < 2 && c < 2) return 1;
        if (r < 2 && c >= GRID_SIZE - 2) return 1;
        if (r >= GRID_SIZE - 2 && c < 2) return (r == GRID_SIZE - 1 && c == 1) ? -1 : 1;
        if (r >= GRID_SIZE - 2 && c >= GRID_SIZE - 2) return -1;
        return 0;
    }

    public static DecodedOrb decodeCodeword(int[] rawBytes, float pilotScore) {
        if (rawBytes == null || rawBytes.length != TOTAL_BYTES) return null;
        int[] data = rsDecode(rawBytes);
        if (data == null) return null;
        if ((data[0] & 0xF0) != MAGIC_NIBBLE) return null;
        if (crc8(data, 10) != data[10]) return null;

        boolean isHttps = (data[0] & 0x01) != 0;
        String ip = data[1] + "." + data[2] + "." + data[3] + "." + data[4];
        int port = (data[5] << 8) | data[6];
        if (port < 1 || port > 65535) return null;
        String token = String.format("%02x%02x%02x", data[7], data[8], data[9]);
        String proto = isHttps ? "https" : "http";
        int defaultPort = isHttps ? 443 : 80;
        String url = port == defaultPort ? (proto + "://" + ip) : (proto + "://" + ip + ":" + port);
        return new DecodedOrb(url, token, pilotScore);
    }

    public static DecodedOrb decodeFromSampledMatrix(float[] samples) {
        int[] bestRots = new int[8];
        int[] bestPols = new int[8];
        float[] scores = new float[8];
        int idx = 0;

        for (int rot = 0; rot < 4; rot++) {
            for (int pol : new int[]{1, -1}) {
                float score = 0f;
                for (int r = 0; r < GRID_SIZE; r++) {
                    for (int c = 0; c < GRID_SIZE; c++) {
                        if (!isPilotCell(r, c)) continue;
                        int sr = rotCoordR(r, c, rot);
                        int sc = rotCoordC(r, c, rot);
                        score += samples[sr * GRID_SIZE + sc] * pol * pilotValue(r, c);
                    }
                }
                bestRots[idx] = rot;
                bestPols[idx] = pol;
                scores[idx] = score;
                idx++;
            }
        }

        // Try top-2 scoring (rotation, polarity) hypotheses
        for (int pass = 0; pass < 2; pass++) {
            int bestIdx = -1;
            float bestVal = 0f;
            for (int i = 0; i < 8; i++) {
                if (scores[i] > bestVal) {
                    bestVal = scores[i];
                    bestIdx = i;
                }
            }
            if (bestIdx < 0) break;
            scores[bestIdx] = -1f;

            int rot = bestRots[bestIdx];
            int pol = bestPols[bestIdx];
            int[] bytes = new int[TOTAL_BYTES];
            int bitIdx = 0;

            for (int r = 0; r < GRID_SIZE; r++) {
                for (int c = 0; c < GRID_SIZE; c++) {
                    if (isPilotCell(r, c)) continue;
                    int sr = rotCoordR(r, c, rot);
                    int sc = rotCoordC(r, c, rot);
                    int bit = (samples[sr * GRID_SIZE + sc] * pol >= 0f) ? 1 : 0;
                    bytes[bitIdx >> 3] |= bit << (7 - (bitIdx & 7));
                    bitIdx++;
                }
            }
            DecodedOrb decoded = decodeCodeword(bytes, bestVal);
            if (decoded != null) return decoded;
        }
        return null;
    }

    public static DiffDecodeResult decodeFromDiffRoi(float[] diff, int roiSize) {
        float maxAbs = 0f;
        for (float v : diff) {
            float a = Math.abs(v);
            if (a > maxAbs) maxAbs = a;
        }
        if (maxAbs < 10f) return new DiffDecodeResult(null, 0f, null);

        float thresh = Math.max(8f, maxAbs * 0.25f);
        float sumW = 0f, sumX = 0f, sumY = 0f;
        int activeCount = 0;

        for (int y = 0; y < roiSize; y++) {
            int row = y * roiSize;
            for (int x = 0; x < roiSize; x++) {
                float a = Math.abs(diff[row + x]);
                if (a > thresh) {
                    sumW += a;
                    sumX += x * a;
                    sumY += y * a;
                    activeCount++;
                }
            }
        }

        float energy = Math.min(1f, maxAbs / 45f);
        if (activeCount < 48 || sumW <= 0f) return new DiffDecodeResult(null, energy, null);

        float mx = sumX / sumW;
        float my = sumY / sumW;

        float varX = 0f, varY = 0f;
        for (int y = 0; y < roiSize; y++) {
            int row = y * roiSize;
            for (int x = 0; x < roiSize; x++) {
                float a = Math.abs(diff[row + x]);
                if (a > thresh) {
                    varX += a * (x - mx) * (x - mx);
                    varY += a * (y - my) * (y - my);
                }
            }
        }

        float sx = (float) Math.sqrt(varX / sumW);
        float sy = (float) Math.sqrt(varY / sumW);
        float sigma = Math.max(sx, sy);
        if (sigma < 8f) return new DiffDecodeResult(null, energy, null);

        float[] scales = new float[]{1.68f, 1.56f, 1.80f, 1.44f};
        float[][] offsets = new float[][]{{0f, 0f}, {-1.5f, 0f}, {1.5f, 0f}, {0f, -1.5f}, {0f, 1.5f}};
        float[] samples = new float[GRID_SIZE * GRID_SIZE];
        float[] bestSamples = null;

        for (float scale : scales) {
            float half = Math.max(14f, sigma * scale);
            float cell = (half * 2f) / GRID_SIZE;
            for (float[] off : offsets) {
                float x0 = mx - half + off[0];
                float y0 = my - half + off[1];
                for (int r = 0; r < GRID_SIZE; r++) {
                    float cy = y0 + (r + 0.5f) * cell;
                    for (int c = 0; c < GRID_SIZE; c++) {
                        float cx = x0 + (c + 0.5f) * cell;
                        float acc = 0f;
                        int cnt = 0;
                        float step = Math.max(0.75f, cell * 0.24f);
                        for (int dy = -1; dy <= 1; dy++) {
                            int py = Math.round(cy + dy * step);
                            if (py < 0 || py >= roiSize) continue;
                            for (int dx = -1; dx <= 1; dx++) {
                                int px = Math.round(cx + dx * step);
                                if (px < 0 || px >= roiSize) continue;
                                acc += diff[py * roiSize + px];
                                cnt++;
                            }
                        }
                        samples[r * GRID_SIZE + c] = cnt > 0 ? acc / cnt : 0f;
                    }
                }
                if (bestSamples == null) bestSamples = Arrays.copyOf(samples, samples.length);
                DecodedOrb decoded = decodeFromSampledMatrix(samples);
                if (decoded != null) {
                    return new DiffDecodeResult(decoded, 1f, samples);
                }
            }
        }
        return new DiffDecodeResult(null, energy, bestSamples);
    }

    private static int rotCoordR(int r, int c, int rot) {
        int max = GRID_SIZE - 1;
        if (rot == 0) return r;
        if (rot == 1) return max - c;
        if (rot == 2) return max - r;
        return c;
    }

    private static int rotCoordC(int r, int c, int rot) {
        int max = GRID_SIZE - 1;
        if (rot == 0) return c;
        if (rot == 1) return r;
        if (rot == 2) return max - c;
        return max - r;
    }
}
