//! A small JPEG writer (baseline, full colour detail, so that text stays sharp), and the resizing before it.

use crate::pc::Shot;

const ZIGZAG: [usize; 64] = [
    0, 1, 8, 16, 9, 2, 3, 10, 17, 24, 32, 25, 18, 11, 4, 5, 12, 19, 26, 33, 40, 48, 41, 34, 27, 20, 13, 6, 7, 14, 21, 28, 35, 42, 49, 56, 57, 50, 43, 36, 29, 22, 15, 23, 30, 37, 44, 51, 58, 59, 52, 45, 38, 31, 39, 46, 53, 60, 61, 54, 47, 55, 62, 63,
];
const LUMA: [u8; 64] = [
    16, 11, 10, 16, 24, 40, 51, 61, 12, 12, 14, 19, 26, 58, 60, 55, 14, 13, 16, 24, 40, 57, 69, 56, 14, 17, 22, 29, 51, 87, 80, 62, 18, 22, 37, 56, 68, 109, 103, 77, 24, 35, 55, 64, 81, 104, 113, 92, 49, 64, 78, 87, 103, 121, 120, 101, 72, 92, 95, 98, 112, 100, 103, 99,
];
const DC_BITS: [u8; 16] = [0, 1, 5, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0, 0, 0];
const DC: [u8; 12] = [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11];
const AC_BITS: [u8; 16] = [0, 2, 1, 3, 3, 2, 4, 3, 5, 5, 4, 4, 0, 0, 1, 0x7d];
const AC: [u8; 162] = [
    0x01, 0x02, 0x03, 0x00, 0x04, 0x11, 0x05, 0x12, 0x21, 0x31, 0x41, 0x06, 0x13, 0x51, 0x61, 0x07, 0x22, 0x71, 0x14, 0x32, 0x81, 0x91, 0xa1, 0x08, 0x23, 0x42, 0xb1, 0xc1, 0x15, 0x52, 0xd1, 0xf0, 0x24, 0x33, 0x62, 0x72, 0x82, 0x09, 0x0a, 0x16, 0x17, 0x18, 0x19, 0x1a, 0x25, 0x26, 0x27, 0x28, 0x29, 0x2a,
    0x34, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3a, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48, 0x49, 0x4a, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5a, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69, 0x6a, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7a, 0x83, 0x84, 0x85, 0x86, 0x87, 0x88, 0x89, 0x8a, 0x92, 0x93, 0x94,
    0x95, 0x96, 0x97, 0x98, 0x99, 0x9a, 0xa2, 0xa3, 0xa4, 0xa5, 0xa6, 0xa7, 0xa8, 0xa9, 0xaa, 0xb2, 0xb3, 0xb4, 0xb5, 0xb6, 0xb7, 0xb8, 0xb9, 0xba, 0xc2, 0xc3, 0xc4, 0xc5, 0xc6, 0xc7, 0xc8, 0xc9, 0xca, 0xd2, 0xd3, 0xd4, 0xd5, 0xd6, 0xd7, 0xd8, 0xd9, 0xda, 0xe1, 0xe2, 0xe3, 0xe4, 0xe5, 0xe6, 0xe7, 0xe8,
    0xe9, 0xea, 0xf1, 0xf2, 0xf3, 0xf4, 0xf5, 0xf6, 0xf7, 0xf8, 0xf9, 0xfa,
];

fn codes(bits: &[u8; 16], values: &[u8]) -> [(u16, u8); 256] {
    let (mut t, mut code, mut k) = ([(0, 0); 256], 0u16, 0);
    for (i, n) in bits.iter().enumerate() {
        for _ in 0..*n {
            t[values[k] as usize] = (code, i as u8 + 1);
            code += 1;
            k += 1;
        }
        code <<= 1;
    }
    t
}

struct Bits {
    out: Vec<u8>,
    word: u64,
    n: u32,
}

impl Bits {
    fn put(&mut self, v: u32, n: u8) {
        self.word = self.word << n | (v & ((1u32 << n) - 1)) as u64;
        self.n += n as u32;
        while self.n >= 8 {
            self.n -= 8;
            let b = (self.word >> self.n) as u8;
            self.out.push(b);
            if b == 255 {
                self.out.push(0);
            }
        }
    }
}

/// How many bits a value needs, and those bits.
fn size(v: i32) -> (u8, u32) {
    let n = 32 - v.unsigned_abs().leading_zeros();
    (n as u8, if v < 0 { (v - 1) as u32 } else { v as u32 })
}

pub fn encode(p: &Shot, quality: u32) -> Vec<u8> {
    let scale = if quality < 50 { 5000 / quality.max(1) } else { 200 - 2 * quality.min(100) };
    let q: Vec<u8> = LUMA.iter().map(|v| ((*v as u32 * scale + 50) / 100).clamp(1, 255) as u8).collect();
    let mut o = vec![0xFF, 0xD8, 0xFF, 0xDB, 0, 67, 0];
    o.extend(ZIGZAG.iter().map(|i| q[*i]));
    o.extend([0xFF, 0xC0, 0, 17, 8]);
    o.extend((p.height as u16).to_be_bytes());
    o.extend((p.width as u16).to_be_bytes());
    o.extend([3, 1, 0x11, 0, 2, 0x11, 0, 3, 0x11, 0]);
    for (kind, bits, values) in [(0u8, &DC_BITS, &DC[..]), (0x10, &AC_BITS, &AC[..])] {
        o.extend([0xFF, 0xC4]);
        o.extend((19 + values.len() as u16).to_be_bytes());
        o.push(kind);
        o.extend(bits);
        o.extend(values);
    }
    o.extend([0xFF, 0xDA, 0, 12, 3, 1, 0, 2, 0, 3, 0, 0, 63, 0]);
    let (dc, ac) = (codes(&DC_BITS, &DC), codes(&AC_BITS, &AC));
    let mut wave = [[0f32; 8]; 8];
    for (u, row) in wave.iter_mut().enumerate() {
        for (x, v) in row.iter_mut().enumerate() {
            *v = ((2 * x + 1) as f32 * u as f32 * std::f32::consts::PI / 16.0).cos() * if u == 0 { 0.125f32.sqrt() } else { 0.5 };
        }
    }
    let mut w = Bits { out: o, word: 0, n: 0 };
    let mut last = [0i32; 3];
    for by in (0..p.height).step_by(8) {
        for bx in (0..p.width).step_by(8) {
            let mut c = [[0f32; 64]; 3];
            for y in 0..8 {
                for x in 0..8 {
                    let i = ((by + y).min(p.height - 1) * p.width + (bx + x).min(p.width - 1)) * 4;
                    let (b, g, r) = (p.pixels[i] as f32, p.pixels[i + 1] as f32, p.pixels[i + 2] as f32);
                    c[0][y * 8 + x] = 0.299 * r + 0.587 * g + 0.114 * b - 128.0;
                    c[1][y * 8 + x] = -0.168736 * r - 0.331264 * g + 0.5 * b;
                    c[2][y * 8 + x] = 0.5 * r - 0.418688 * g - 0.081312 * b;
                }
            }
            for (k, block) in c.iter().enumerate() {
                let mut half = [0f32; 64];
                let flat = block.iter().all(|v| *v == block[0]);
                let mut f = [0i32; 64];
                if flat {
                    f[0] = (block[0] * 8.0 / q[0] as f32).round() as i32;
                } else {
                    for y in 0..8 {
                        for u in 0..8 {
                            half[y * 8 + u] = (0..8).map(|x| block[y * 8 + x] * wave[u][x]).sum();
                        }
                    }
                    for v in 0..8 {
                        for u in 0..8 {
                            let s: f32 = (0..8).map(|y| half[y * 8 + u] * wave[v][y]).sum();
                            f[v * 8 + u] = (s / q[v * 8 + u] as f32).round() as i32;
                        }
                    }
                }
                let (n, bits) = size(f[0] - last[k]);
                last[k] = f[0];
                w.put(dc[n as usize].0 as u32, dc[n as usize].1);
                w.put(bits, n);
                let mut zeros = 0;
                for i in &ZIGZAG[1..] {
                    let v = f[*i];
                    if v == 0 {
                        zeros += 1;
                        continue;
                    }
                    while zeros > 15 {
                        w.put(ac[0xF0].0 as u32, ac[0xF0].1);
                        zeros -= 16;
                    }
                    let (n, bits) = size(v);
                    let t = ac[(zeros << 4 | n) as usize];
                    w.put(t.0 as u32, t.1);
                    w.put(bits, n);
                    zeros = 0;
                }
                if zeros > 0 {
                    w.put(ac[0].0 as u32, ac[0].1);
                }
            }
        }
    }
    w.put(127, 7);
    w.out.extend([0xFF, 0xD9]);
    w.out
}

/// Cuts out a part and makes it at most `most` wide or high. Every pixel counts, so small text survives.
pub fn fit(p: &Shot, (x, y, w, h): (usize, usize, usize, usize), most: usize) -> Shot {
    let k = (most as f64 / w.max(h) as f64).min(1.0);
    let (tw, th) = (((w as f64 * k).round() as usize).max(1), ((h as f64 * k).round() as usize).max(1));
    let mut pixels = Vec::with_capacity(tw * th * 4);
    for ty in 0..th {
        let (y0, y1) = (ty * h / th, ((ty + 1) * h).div_ceil(th).min(h));
        for tx in 0..tw {
            let (x0, x1) = (tx * w / tw, ((tx + 1) * w).div_ceil(tw).min(w));
            let mut s = [0u32; 3];
            for sy in y0..y1 {
                let row = ((y + sy) * p.width + x) * 4;
                for px in p.pixels[row + x0 * 4..row + x1 * 4].chunks_exact(4) {
                    for c in 0..3 {
                        s[c] += px[c] as u32;
                    }
                }
            }
            let n = ((y1 - y0) * (x1 - x0)) as u32;
            pixels.extend([((s[0] + n / 2) / n) as u8, ((s[1] + n / 2) / n) as u8, ((s[2] + n / 2) / n) as u8, 0]);
        }
    }
    Shot { width: tw, height: th, pixels }
}

pub fn base64(b: &[u8]) -> String {
    const A: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut o = String::with_capacity(b.len() * 4 / 3 + 4);
    for c in b.chunks(3) {
        let v = (c[0] as u32) << 16 | (*c.get(1).unwrap_or(&0) as u32) << 8 | *c.get(2).unwrap_or(&0) as u32;
        for i in 0..4 {
            o.push(if i <= c.len() { A[(v >> (18 - 6 * i) & 63) as usize] as char } else { '=' });
        }
    }
    o
}
