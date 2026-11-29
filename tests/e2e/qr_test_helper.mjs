import zlib from "node:zlib";

// GF(256) arithmetic with primitive polynomial x^8 + x^4 + x^3 + x^2 + 1 (0x11d)
const GF_EXP = new Uint8Array(512);
const GF_LOG = new Uint8Array(256);
{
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
}

function gfMul(a, b) {
  if (a === 0 || b === 0) return 0;
  return GF_EXP[GF_LOG[a] + GF_LOG[b]];
}

function rsGeneratorPoly(ecCount) {
  let poly = [1];
  for (let i = 0; i < ecCount; i++) {
    const next = new Array(poly.length + 1).fill(0);
    const factor = GF_EXP[i];
    for (let j = 0; j < poly.length; j++) {
      next[j] ^= poly[j];
      next[j + 1] ^= gfMul(poly[j], factor);
    }
    poly = next;
  }
  return poly;
}

function rsEncodeBlock(data, ecCount) {
  const gen = rsGeneratorPoly(ecCount);
  const msg = new Uint8Array(data.length + ecCount);
  msg.set(data, 0);
  for (let i = 0; i < data.length; i++) {
    const coef = msg[i];
    if (coef !== 0) {
      for (let j = 0; j < gen.length; j++) {
        msg[i + j] ^= gfMul(gen[j], coef);
      }
    }
  }
  return msg.slice(data.length);
}

// ISO/IEC 18004 ECC Level M specification for Versions 1..10
// [version, totalCodewords, dataCodewords, ecPerBlock, g1Blocks, g1Data, g2Blocks, g2Data, alignCenters]
const QR_SPECS_M = [
  null,
  [1, 26, 16, 10, 1, 16, 0, 0, []],
  [2, 44, 28, 16, 1, 28, 0, 0, [6, 18]],
  [3, 70, 44, 26, 1, 44, 0, 0, [6, 22]],
  [4, 100, 64, 18, 2, 32, 0, 0, [6, 26]],
  [5, 134, 86, 24, 2, 43, 0, 0, [6, 30]],
  [6, 172, 108, 16, 4, 27, 0, 0, [6, 34]],
  [7, 196, 124, 18, 4, 31, 0, 0, [6, 22, 38]],
  [8, 242, 154, 22, 2, 38, 2, 39, [6, 24, 42]],
  [9, 292, 182, 22, 3, 36, 2, 37, [6, 26, 46]],
  [10, 346, 216, 26, 4, 43, 1, 44, [6, 28, 50]],
];

function selectVersionM(byteLen) {
  for (let v = 1; v <= 10; v++) {
    const countBits = v <= 9 ? 8 : 16;
    const totalBitsNeeded = 4 + countBits + byteLen * 8;
    if (totalBitsNeeded <= QR_SPECS_M[v][2] * 8) {
      return QR_SPECS_M[v];
    }
  }
  throw new Error(`QR payload too long (${byteLen} bytes > 213 bytes max for V10-M)`);
}

function encodeDataCodewords(bytes, spec) {
  const [version, , dataCodewords] = spec;
  const bits = [];
  const pushBits = (val, len) => {
    for (let i = len - 1; i >= 0; i--) {
      bits.push((val >>> i) & 1);
    }
  };
  // Byte mode: 0100
  pushBits(0b0100, 4);
  pushBits(bytes.length, version <= 9 ? 8 : 16);
  for (const b of bytes) pushBits(b, 8);

  const maxBits = dataCodewords * 8;
  const termLen = Math.min(4, maxBits - bits.length);
  pushBits(0, termLen);
  while (bits.length % 8 !== 0) bits.push(0);

  const codewords = [];
  for (let i = 0; i < bits.length; i += 8) {
    let byte = 0;
    for (let j = 0; j < 8; j++) byte = (byte << 1) | bits[i + j];
    codewords.push(byte);
  }
  const padBytes = [0xec, 0x11];
  let padIdx = 0;
  while (codewords.length < dataCodewords) {
    codewords.push(padBytes[padIdx % 2]);
    padIdx++;
  }
  return new Uint8Array(codewords);
}

function interleaveCodewords(data, spec) {
  const [, , , ecPerBlock, g1Blocks, g1Data, g2Blocks, g2Data] = spec;
  const dataBlocks = [];
  const ecBlocks = [];
  let offset = 0;

  for (let i = 0; i < g1Blocks; i++) {
    const blk = data.slice(offset, offset + g1Data);
    offset += g1Data;
    dataBlocks.push(blk);
    ecBlocks.push(rsEncodeBlock(blk, ecPerBlock));
  }
  for (let i = 0; i < g2Blocks; i++) {
    const blk = data.slice(offset, offset + g2Data);
    offset += g2Data;
    dataBlocks.push(blk);
    ecBlocks.push(rsEncodeBlock(blk, ecPerBlock));
  }

  const out = [];
  const maxDataLen = Math.max(g1Data, g2Data);
  for (let i = 0; i < maxDataLen; i++) {
    for (const blk of dataBlocks) {
      if (i < blk.length) out.push(blk[i]);
    }
  }
  for (let i = 0; i < ecPerBlock; i++) {
    for (const blk of ecBlocks) {
      if (i < blk.length) out.push(blk[i]);
    }
  }
  return out;
}

function bchFormatBits(eccIndicator2Bit, maskId3Bit) {
  const data = (eccIndicator2Bit << 3) | maskId3Bit;
  let d = data << 10;
  const gen = 0x537;
  for (let i = 14; i >= 10; i--) {
    if ((d >>> i) & 1) d ^= gen << (i - 10);
  }
  return ((data << 10) | d) ^ 0x5412;
}

function bchVersionBits(version) {
  let d = version << 12;
  const gen = 0x1f25;
  for (let i = 17; i >= 12; i--) {
    if ((d >>> i) & 1) d ^= gen << (i - 12);
  }
  return (version << 12) | d;
}

function buildBaseMatrix(version, alignCenters) {
  const size = 17 + 4 * version;
  // values: null = free, true/false = fixed function module
  const grid = Array.from({ length: size }, () => new Array(size).fill(null));

  const setFixed = (r, c, val) => {
    if (r >= 0 && r < size && c >= 0 && c < size) {
      grid[r][c] = Boolean(val);
    }
  };

  const placeFinder = (top, left) => {
    for (let r = -1; r <= 7; r++) {
      for (let c = -1; c <= 7; c++) {
        const rr = top + r;
        const cc = left + c;
        if (rr < 0 || rr >= size || cc < 0 || cc >= size) continue;
        if (r === -1 || r === 7 || c === -1 || c === 7) {
          setFixed(rr, cc, false);
        } else {
          const onOuter = r === 0 || r === 6 || c === 0 || c === 6;
          const onInner = r >= 2 && r <= 4 && c >= 2 && c <= 4;
          setFixed(rr, cc, onOuter || onInner);
        }
      }
    }
  };

  placeFinder(0, 0);
  placeFinder(0, size - 7);
  placeFinder(size - 7, 0);

  // Alignment patterns
  for (const r of alignCenters) {
    for (const c of alignCenters) {
      if (grid[r][c] !== null) continue;
      for (let dr = -2; dr <= 2; dr++) {
        for (let dc = -2; dc <= 2; dc++) {
          const dark = Math.abs(dr) === 2 || Math.abs(dc) === 2 || (dr === 0 && dc === 0);
          setFixed(r + dr, c + dc, dark);
        }
      }
    }
  }

  // Timing patterns
  for (let i = 8; i < size - 8; i++) {
    if (grid[6][i] === null) setFixed(6, i, i % 2 === 0);
    if (grid[i][6] === null) setFixed(i, 6, i % 2 === 0);
  }

  // Dark module
  setFixed(4 * version + 9, 8, true);

  // Reserve format info spots
  for (let i = 0; i <= 8; i++) {
    if (grid[8][i] === null) grid[8][i] = false;
    if (grid[i][8] === null) grid[i][8] = false;
  }
  for (let i = 0; i < 8; i++) {
    if (grid[8][size - 1 - i] === null) grid[8][size - 1 - i] = false;
    if (grid[size - 1 - i][8] === null) grid[size - 1 - i][8] = false;
  }

  // Version info for V >= 7
  if (version >= 7) {
    const vBits = bchVersionBits(version);
    for (let i = 0; i < 18; i++) {
      const bit = ((vBits >>> i) & 1) === 1;
      const r = Math.floor(i / 3);
      const c = size - 11 + (i % 3);
      grid[r][c] = bit;
      grid[c][r] = bit;
    }
  }

  return grid;
}

function maskCondition(maskId, r, c) {
  switch (maskId) {
    case 0: return (r + c) % 2 === 0;
    case 1: return r % 2 === 0;
    case 2: return c % 3 === 0;
    case 3: return (r + c) % 3 === 0;
    case 4: return (Math.floor(r / 2) + Math.floor(c / 3)) % 2 === 0;
    case 5: return ((r * c) % 2) + ((r * c) % 3) === 0;
    case 6: return (((r * c) % 2) + ((r * c) % 3)) % 2 === 0;
    case 7: return (((r + c) % 2) + ((r * c) % 3)) % 2 === 0;
    default: return false;
  }
}

function applyFormatBits(grid, maskId) {
  const size = grid.length;
  // ECC Level M = 0b00
  const fmt = bchFormatBits(0b00, maskId);
  const getBit = (idx) => ((fmt >>> idx) & 1) === 1;

  // Around top-left finder
  const tlCoords = [
    [8, 0], [8, 1], [8, 2], [8, 3], [8, 4], [8, 5], [8, 7], [8, 8],
    [7, 8], [5, 8], [4, 8], [3, 8], [2, 8], [1, 8], [0, 8],
  ];
  for (let i = 0; i < 15; i++) {
    const [r, c] = tlCoords[i];
    grid[r][c] = getBit(14 - i);
  }

  // Split across bottom-left and top-right
  for (let i = 0; i < 7; i++) {
    grid[size - 1 - i][8] = getBit(i);
  }
  for (let i = 0; i < 8; i++) {
    grid[8][size - 8 + i] = getBit(7 + i);
  }
}

function evaluatePenalty(grid) {
  const n = grid.length;
  let penalty = 0;

  // N1: 5+ consecutive same color in row/col
  for (let r = 0; r < n; r++) {
    let run = 1;
    for (let c = 1; c < n; c++) {
      if (grid[r][c] === grid[r][c - 1]) {
        run++;
      } else {
        if (run >= 5) penalty += 3 + (run - 5);
        run = 1;
      }
    }
    if (run >= 5) penalty += 3 + (run - 5);
  }
  for (let c = 0; c < n; c++) {
    let run = 1;
    for (let r = 1; r < n; r++) {
      if (grid[r][c] === grid[r - 1][c]) {
        run++;
      } else {
        if (run >= 5) penalty += 3 + (run - 5);
        run = 1;
      }
    }
    if (run >= 5) penalty += 3 + (run - 5);
  }

  // N2: 2x2 blocks
  for (let r = 0; r < n - 1; r++) {
    for (let c = 0; c < n - 1; c++) {
      const v = grid[r][c];
      if (v === grid[r][c + 1] && v === grid[r + 1][c] && v === grid[r + 1][c + 1]) {
        penalty += 3;
      }
    }
  }

  // N3: 1:1:3:1:1:4 or 4:1:1:3:1:1 finder-like patterns
  const p1 = [true, false, true, true, true, false, true, false, false, false, false];
  const p2 = [false, false, false, false, true, false, true, true, true, false, true];
  for (let r = 0; r < n; r++) {
    for (let c = 0; c <= n - 11; c++) {
      let m1 = true, m2 = true;
      for (let k = 0; k < 11; k++) {
        if (grid[r][c + k] !== p1[k]) m1 = false;
        if (grid[r][c + k] !== p2[k]) m2 = false;
      }
      if (m1) penalty += 40;
      if (m2) penalty += 40;
    }
  }
  for (let c = 0; c < n; c++) {
    for (let r = 0; r <= n - 11; r++) {
      let m1 = true, m2 = true;
      for (let k = 0; k < 11; k++) {
        if (grid[r + k][c] !== p1[k]) m1 = false;
        if (grid[r + k][c] !== p2[k]) m2 = false;
      }
      if (m1) penalty += 40;
      if (m2) penalty += 40;
    }
  }

  // N4: dark ratio
  let dark = 0;
  for (let r = 0; r < n; r++) {
    for (let c = 0; c < n; c++) {
      if (grid[r][c]) dark++;
    }
  }
  const pct = (dark * 100) / (n * n);
  const prev5 = Math.abs(Math.floor(pct / 5) * 5 - 50) / 5;
  const next5 = Math.abs(Math.ceil(pct / 5) * 5 - 50) / 5;
  penalty += Math.min(prev5, next5) * 10;
  return penalty;
}

export function encodeQrMatrix(text) {
  const bytes = new TextEncoder().encode(String(text));
  const spec = selectVersionM(bytes.length);
  const [version, , , , , , , , alignCenters] = spec;
  const dataCw = encodeDataCodewords(bytes, spec);
  const allCw = interleaveCodewords(dataCw, spec);

  const bits = [];
  for (const cw of allCw) {
    for (let b = 7; b >= 0; b--) bits.push(((cw >>> b) & 1) === 1);
  }

  const base = buildBaseMatrix(version, alignCenters);
  const size = base.length;

  let bestGrid = null;
  let bestPenalty = Infinity;

  for (let maskId = 0; maskId < 8; maskId++) {
    const grid = base.map((row) => row.slice());
    let bitIdx = 0;
    let dirUp = true;
    for (let col = size - 1; col > 0; col -= 2) {
      if (col === 6) col--;
      for (let step = 0; step < size; step++) {
        const r = dirUp ? size - 1 - step : step;
        for (let dc = 0; dc < 2; dc++) {
          const c = col - dc;
          if (grid[r][c] === null) {
            const bit = bitIdx < bits.length ? bits[bitIdx++] : false;
            grid[r][c] = maskCondition(maskId, r, c) ? !bit : bit;
          }
        }
      }
      dirUp = !dirUp;
    }
    applyFormatBits(grid, maskId);
    const p = evaluatePenalty(grid);
    if (p < bestPenalty) {
      bestPenalty = p;
      bestGrid = grid;
    }
  }

  return bestGrid.map((row) => row.map((v) => (v ? 1 : 0)));
}

export function matrixToRgba(matrix, scale = 6, quiet = 4) {
  const n = matrix.length;
  const dim = (n + quiet * 2) * scale;
  const data = new Uint8ClampedArray(dim * dim * 4);
  data.fill(255);
  for (let r = 0; r < n; r++) {
    for (let c = 0; c < n; c++) {
      if (!matrix[r][c]) continue;
      const y0 = (r + quiet) * scale;
      const x0 = (c + quiet) * scale;
      for (let dy = 0; dy < scale; dy++) {
        for (let dx = 0; dx < scale; dx++) {
          const idx = ((y0 + dy) * dim + (x0 + dx)) * 4;
          data[idx] = 0;
          data[idx + 1] = 0;
          data[idx + 2] = 0;
          data[idx + 3] = 255;
        }
      }
    }
  }
  return { width: dim, height: dim, data };
}

// CRC32 for PNG chunks
const CRC_TABLE = new Uint32Array(256);
for (let n = 0; n < 256; n++) {
  let c = n;
  for (let k = 0; k < 8; k++) {
    c = (c & 1) ? (0xedb88320 ^ (c >>> 1)) : (c >>> 1);
  }
  CRC_TABLE[n] = c >>> 0;
}

function crc32(buf) {
  let c = 0xffffffff;
  for (let i = 0; i < buf.length; i++) {
    c = CRC_TABLE[(c ^ buf[i]) & 0xff] ^ (c >>> 8);
  }
  return (c ^ 0xffffffff) >>> 0;
}

function makePngChunk(type, payload) {
  const len = payload.length;
  const out = Buffer.alloc(12 + len);
  out.writeUInt32BE(len, 0);
  out.write(type, 4, 4, "ascii");
  Buffer.from(payload).copy(out, 8);
  const crc = crc32(out.subarray(4, 8 + len));
  out.writeUInt32BE(crc, 8 + len);
  return out;
}

export function rgbaToPngDataUrl(rgba, width, height) {
  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(width, 0);
  ihdr.writeUInt32BE(height, 4);
  ihdr[8] = 8; // bit depth
  ihdr[9] = 6; // RGBA
  ihdr[10] = 0;
  ihdr[11] = 0;
  ihdr[12] = 0;

  const stride = width * 4;
  const raw = Buffer.alloc((stride + 1) * height);
  for (let y = 0; y < height; y++) {
    const rowOff = y * (stride + 1);
    raw[rowOff] = 0; // Filter type 0 (None)
    const srcOff = y * stride;
    for (let x = 0; x < stride; x++) {
      raw[rowOff + 1 + x] = rgba[srcOff + x];
    }
  }
  const compressed = zlib.deflateSync(raw);
  const sig = Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]);
  const png = Buffer.concat([
    sig,
    makePngChunk("IHDR", ihdr),
    makePngChunk("IDAT", compressed),
    makePngChunk("IEND", Buffer.alloc(0)),
  ]);
  return `data:image/png;base64,${png.toString("base64")}`;
}

export function encodeTextToPngDataUrl(text, { scale = 6, quiet = 4 } = {}) {
  const matrix = encodeQrMatrix(text);
  const { width, height, data } = matrixToRgba(matrix, scale, quiet);
  return {
    matrix,
    width,
    height,
    dataUrl: rgbaToPngDataUrl(data, width, height),
  };
}

function paethPredictor(a, b, c) {
  const p = a + b - c;
  const pa = Math.abs(p - a);
  const pb = Math.abs(p - b);
  const pc = Math.abs(p - c);
  if (pa <= pb && pa <= pc) return a;
  if (pb <= pc) return b;
  return c;
}

export function decodePngDataUrl(dataUrl) {
  const m = /^data:image\/png;base64,([A-Za-z0-9+/=\s]+)$/i.exec(String(dataUrl || ""));
  if (!m) throw new Error("Expected base64 PNG data URL");
  const buf = Buffer.from(m[1].replace(/\s+/g, ""), "base64");
  const sig = [137, 80, 78, 71, 13, 10, 26, 10];
  for (let i = 0; i < 8; i++) {
    if (buf[i] !== sig[i]) throw new Error("Invalid PNG signature");
  }
  let pos = 8;
  let width = 0, height = 0, bitDepth = 0, colorType = 0;
  const idatParts = [];
  let palette = null;

  while (pos + 8 <= buf.length) {
    const len = buf.readUInt32BE(pos);
    const type = buf.toString("ascii", pos + 4, pos + 8);
    const chunkData = buf.subarray(pos + 8, pos + 8 + len);
    pos += 12 + len;

    if (type === "IHDR") {
      width = chunkData.readUInt32BE(0);
      height = chunkData.readUInt32BE(4);
      bitDepth = chunkData[8];
      colorType = chunkData[9];
      if (bitDepth !== 8) throw new Error(`Unsupported PNG bit depth ${bitDepth}`);
    } else if (type === "PLTE") {
      palette = chunkData;
    } else if (type === "IDAT") {
      idatParts.push(chunkData);
    } else if (type === "IEND") {
      break;
    }
  }

  const bppMap = { 0: 1, 2: 3, 3: 1, 4: 2, 6: 4 };
  const bpp = bppMap[colorType];
  if (!bpp) throw new Error(`Unsupported PNG colorType ${colorType}`);

  const inflated = zlib.inflateSync(Buffer.concat(idatParts));
  const stride = width * bpp;
  const unfiltered = new Uint8Array(height * stride);

  for (let y = 0; y < height; y++) {
    const srcRow = y * (stride + 1);
    const filter = inflated[srcRow];
    const dstRow = y * stride;
    for (let x = 0; x < stride; x++) {
      const rawByte = inflated[srcRow + 1 + x];
      const a = x >= bpp ? unfiltered[dstRow + x - bpp] : 0;
      const b = y > 0 ? unfiltered[dstRow - stride + x] : 0;
      const c = (x >= bpp && y > 0) ? unfiltered[dstRow - stride + x - bpp] : 0;
      let val = rawByte;
      if (filter === 1) val = (rawByte + a) & 0xff;
      else if (filter === 2) val = (rawByte + b) & 0xff;
      else if (filter === 3) val = (rawByte + ((a + b) >> 1)) & 0xff;
      else if (filter === 4) val = (rawByte + paethPredictor(a, b, c)) & 0xff;
      else if (filter !== 0) throw new Error(`Unsupported PNG filter ${filter}`);
      unfiltered[dstRow + x] = val;
    }
  }

  const out = new Uint8ClampedArray(width * height * 4);
  for (let i = 0; i < width * height; i++) {
    const s = i * bpp;
    const d = i * 4;
    if (colorType === 6) {
      out[d] = unfiltered[s];
      out[d + 1] = unfiltered[s + 1];
      out[d + 2] = unfiltered[s + 2];
      out[d + 3] = unfiltered[s + 3];
    } else if (colorType === 2) {
      out[d] = unfiltered[s];
      out[d + 1] = unfiltered[s + 1];
      out[d + 2] = unfiltered[s + 2];
      out[d + 3] = 255;
    } else if (colorType === 0) {
      out[d] = out[d + 1] = out[d + 2] = unfiltered[s];
      out[d + 3] = 255;
    } else if (colorType === 4) {
      out[d] = out[d + 1] = out[d + 2] = unfiltered[s];
      out[d + 3] = unfiltered[s + 1];
    } else if (colorType === 3 && palette) {
      const idx = unfiltered[s] * 3;
      out[d] = palette[idx];
      out[d + 1] = palette[idx + 1];
      out[d + 2] = palette[idx + 2];
      out[d + 3] = 255;
    }
  }

  return { width, height, data: out };
}

function parseAttr(tagStr, name) {
  const re = new RegExp(`\\b${name}\\s*=\\s*(?:"([^"]*)"|'([^']*)'|([^\\s>]+))`, "i");
  const m = re.exec(tagStr);
  return m ? (m[1] ?? m[2] ?? m[3] ?? "") : null;
}

function isDarkColor(fill) {
  if (!fill) return true;
  const f = fill.trim().toLowerCase();
  if (f === "none" || f === "transparent" || f === "white" || f === "#fff" || f === "#ffffff") return false;
  if (f === "black" || f === "#000" || f === "#000000" || f === "currentcolor") return true;
  const hex = /^#([0-9a-f]{3}|[0-9a-f]{6})$/i.exec(f);
  if (hex) {
    let h = hex[1];
    if (h.length === 3) h = h[0] + h[0] + h[1] + h[1] + h[2] + h[2];
    const r = parseInt(h.slice(0, 2), 16);
    const g = parseInt(h.slice(2, 4), 16);
    const b = parseInt(h.slice(4, 6), 16);
    return (0.299 * r + 0.587 * g + 0.114 * b) < 128;
  }
  return true;
}

// Parse orthogonal <path d="..."> subpaths into grid cells or polygons and rasterize with even-odd rule
function parseSvgPathSegments(d) {
  const tokens = String(d || "").match(/[a-zA-Z]|[-+]?(?:\d*\.\d+|\d+)(?:[eE][-+]?\d+)?/g) || [];
  let idx = 0;
  let cmd = "";
  let cx = 0, cy = 0, sx = 0, sy = 0;
  const edges = [];

  const nextNum = () => parseFloat(tokens[idx++]);
  const isNum = () => idx < tokens.length && !/^[a-zA-Z]$/.test(tokens[idx]);

  while (idx < tokens.length) {
    if (/^[a-zA-Z]$/.test(tokens[idx])) {
      cmd = tokens[idx++];
      if (cmd === "Z" || cmd === "z") {
        if (cx !== sx || cy !== sy) edges.push([cx, cy, sx, sy]);
        cx = sx;
        cy = sy;
        continue;
      }
    }
    while (isNum()) {
      let nx = cx, ny = cy;
      if (cmd === "M") {
        nx = nextNum(); ny = nextNum();
        cx = sx = nx; cy = sy = ny;
        cmd = "L";
        continue;
      } else if (cmd === "m") {
        nx = cx + nextNum(); ny = cy + nextNum();
        cx = sx = nx; cy = sy = ny;
        cmd = "l";
        continue;
      } else if (cmd === "L") {
        nx = nextNum(); ny = nextNum();
      } else if (cmd === "l") {
        nx = cx + nextNum(); ny = cy + nextNum();
      } else if (cmd === "H") {
        nx = nextNum();
      } else if (cmd === "h") {
        nx = cx + nextNum();
      } else if (cmd === "V") {
        ny = nextNum();
      } else if (cmd === "v") {
        ny = cy + nextNum();
      } else {
        // Skip unsupported curve operands gracefully
        idx++;
        continue;
      }
      edges.push([cx, cy, nx, ny]);
      cx = nx;
      cy = ny;
    }
  }
  return edges;
}

function pointInPolygonEvenOdd(px, py, edges) {
  let inside = false;
  for (let i = 0; i < edges.length; i++) {
    const [x1, y1, x2, y2] = edges[i];
    if ((y1 > py) !== (y2 > py)) {
      const xInt = ((x2 - x1) * (py - y1)) / (y2 - y1) + x1;
      if (px < xInt) inside = !inside;
    }
  }
  return inside;
}

export function rasterizeSvgToRgba(svgMarkup, scale = 8, quiet = 4) {
  const svgStr = String(svgMarkup || "");
  const svgOpen = /<svg\b[^>]*>/i.exec(svgStr);
  if (!svgOpen) throw new Error("No <svg> element found");

  let minX = 0, minY = 0, vw = 0, vh = 0;
  const vb = parseAttr(svgOpen[0], "viewBox");
  if (vb) {
    const parts = vb.trim().split(/[\s,]+/).map(Number);
    if (parts.length === 4 && parts.every(Number.isFinite)) {
      [minX, minY, vw, vh] = parts;
    }
  }
  if (!vw || !vh) {
    vw = parseFloat(parseAttr(svgOpen[0], "width") || "0");
    vh = parseFloat(parseAttr(svgOpen[0], "height") || "0");
  }

  const rects = [];
  const rectRe = /<rect\b[^>]*>/gi;
  let rm;
  while ((rm = rectRe.exec(svgStr)) !== null) {
    const tag = rm[0];
    const fill = parseAttr(tag, "fill");
    const x = parseFloat(parseAttr(tag, "x") || "0");
    const y = parseFloat(parseAttr(tag, "y") || "0");
    const w = parseFloat(parseAttr(tag, "width") || "0");
    const h = parseFloat(parseAttr(tag, "height") || "0");
    if (w > 0 && h > 0) {
      rects.push({ x, y, w, h, dark: isDarkColor(fill) });
    }
  }

  const pathPolys = [];
  const pathRe = /<path\b[^>]*>/gi;
  let pm;
  while ((pm = pathRe.exec(svgStr)) !== null) {
    const tag = pm[0];
    const fill = parseAttr(tag, "fill");
    if (!isDarkColor(fill)) continue;
    const d = parseAttr(tag, "d");
    if (d) {
      const edges = parseSvgPathSegments(d);
      if (edges.length > 0) pathPolys.push(edges);
    }
  }

  if (!vw || !vh) {
    let maxX = 0, maxY = 0;
    for (const r of rects) {
      maxX = Math.max(maxX, r.x + r.w);
      maxY = Math.max(maxY, r.y + r.h);
    }
    for (const edges of pathPolys) {
      for (const [x1, y1, x2, y2] of edges) {
        maxX = Math.max(maxX, x1, x2);
        maxY = Math.max(maxY, y1, y2);
      }
    }
    vw = maxX;
    vh = maxY;
  }
  if (!vw || !vh) throw new Error("Unable to determine SVG dimensions");

  // Detect module unit size (e.g., 1 if viewBox is 29x29, or 4 if viewBox is 116x116 with rect width=4)
  let unit = 1;
  const smallRects = rects.filter((r) => r.dark && r.w < vw * 0.5 && r.h < vh * 0.5);
  if (smallRects.length > 0) {
    unit = Math.min(...smallRects.map((r) => Math.min(r.w, r.h)));
  }
  const pxPerUnit = scale / unit;
  const quietUnits = quiet * unit;
  const outW = Math.round((vw + quietUnits * 2) * pxPerUnit);
  const outH = Math.round((vh + quietUnits * 2) * pxPerUnit);
  const data = new Uint8ClampedArray(outW * outH * 4);
  data.fill(255);

  const paintRect = (rx, ry, rw, rh, dark) => {
    const x0 = Math.max(0, Math.round((rx - minX + quietUnits) * pxPerUnit));
    const y0 = Math.max(0, Math.round((ry - minY + quietUnits) * pxPerUnit));
    const x1 = Math.min(outW, Math.round((rx + rw - minX + quietUnits) * pxPerUnit));
    const y1 = Math.min(outH, Math.round((ry + rh - minY + quietUnits) * pxPerUnit));
    const v = dark ? 0 : 255;
    for (let y = y0; y < y1; y++) {
      for (let x = x0; x < x1; x++) {
        const idx = (y * outW + x) * 4;
        data[idx] = v;
        data[idx + 1] = v;
        data[idx + 2] = v;
        data[idx + 3] = 255;
      }
    }
  };

  for (const r of rects) {
    // Skip full-canvas white background rect after clearing, or paint explicit dark/light
    paintRect(r.x, r.y, r.w, r.h, r.dark);
  }

  if (pathPolys.length > 0) {
    for (let y = 0; y < outH; y++) {
      const sy = (y + 0.5) / pxPerUnit - quietUnits + minY;
      if (sy < minY || sy > minY + vh) continue;
      for (let x = 0; x < outW; x++) {
        const sx = (x + 0.5) / pxPerUnit - quietUnits + minX;
        if (sx < minX || sx > minX + vw) continue;
        let dark = false;
        for (const edges of pathPolys) {
          if (pointInPolygonEvenOdd(sx, sy, edges)) {
            dark = true;
            break;
          }
        }
        if (dark) {
          const idx = (y * outW + x) * 4;
          data[idx] = 0;
          data[idx + 1] = 0;
          data[idx + 2] = 0;
          data[idx + 3] = 255;
        }
      }
    }
  }

  return { width: outW, height: outH, data };
}
