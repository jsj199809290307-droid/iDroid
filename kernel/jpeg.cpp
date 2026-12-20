// SPDX-License-Identifier: GPL-3.0-or-later

#include "jpeg.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <vector>

namespace idroid::jpeg {
namespace {

constexpr uint32_t fourcc(const char (&s)[5]) {
  return uint32_t(uint8_t(s[0])) << 24 | uint32_t(uint8_t(s[1])) << 16 | uint32_t(uint8_t(s[2])) << 8 |
         uint8_t(s[3]);
}

// Natural (row-major 8x8) index of each zigzag coefficient.
constexpr uint8_t kZigzag[64] = {
    0,  1,  8,  16, 9,  2,  3,  10, 17, 24, 32, 25, 18, 11, 4,  5,
    12, 19, 26, 33, 40, 48, 41, 34, 27, 20, 13, 6,  7,  14, 21, 28,
    35, 42, 49, 56, 57, 50, 43, 36, 29, 22, 15, 23, 30, 37, 44, 51,
    58, 59, 52, 45, 38, 31, 39, 46, 53, 60, 61, 54, 47, 55, 62, 63,
};

// ITU-T T.81 Annex K example tables, natural order.
constexpr uint16_t kStdLuma[64] = {
    16, 11, 10, 16, 24, 40, 51, 61, 12, 12, 14, 19, 26, 58, 60, 55,
    14, 13, 16, 24, 40, 57, 69, 56, 14, 17, 22, 29, 51, 87, 80, 62,
    18, 22, 37, 56, 68, 109, 103, 77, 24, 35, 55, 64, 81, 104, 113, 92,
    49, 64, 78, 87, 103, 121, 120, 101, 72, 92, 95, 98, 112, 100, 103, 99,
};
constexpr uint16_t kStdChroma[64] = {
    17, 18, 24, 47, 99, 99, 99, 99, 18, 21, 26, 66, 99, 99, 99, 99,
    24, 26, 56, 99, 99, 99, 99, 99, 47, 66, 99, 99, 99, 99, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99,
};

// ITU-T T.81 Annex K Huffman tables.
constexpr uint8_t kDcLumaBits[16] = {0, 1, 5, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0, 0, 0};
constexpr uint8_t kDcLumaVals[12] = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11};
constexpr uint8_t kDcChromaBits[16] = {0, 3, 1, 1, 1, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0};
constexpr uint8_t kDcChromaVals[12] = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11};
constexpr uint8_t kAcLumaBits[16] = {0, 2, 1, 3, 3, 2, 4, 3, 5, 5, 4, 4, 0, 0, 1, 0x7d};
constexpr uint8_t kAcLumaVals[162] = {
    0x01, 0x02, 0x03, 0x00, 0x04, 0x11, 0x05, 0x12, 0x21, 0x31, 0x41, 0x06, 0x13, 0x51, 0x61, 0x07,
    0x22, 0x71, 0x14, 0x32, 0x81, 0x91, 0xa1, 0x08, 0x23, 0x42, 0xb1, 0xc1, 0x15, 0x52, 0xd1, 0xf0,
    0x24, 0x33, 0x62, 0x72, 0x82, 0x09, 0x0a, 0x16, 0x17, 0x18, 0x19, 0x1a, 0x25, 0x26, 0x27, 0x28,
    0x29, 0x2a, 0x34, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3a, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48, 0x49,
    0x4a, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5a, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69,
    0x6a, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7a, 0x83, 0x84, 0x85, 0x86, 0x87, 0x88, 0x89,
    0x8a, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9a, 0xa2, 0xa3, 0xa4, 0xa5, 0xa6, 0xa7,
    0xa8, 0xa9, 0xaa, 0xb2, 0xb3, 0xb4, 0xb5, 0xb6, 0xb7, 0xb8, 0xb9, 0xba, 0xc2, 0xc3, 0xc4, 0xc5,
    0xc6, 0xc7, 0xc8, 0xc9, 0xca, 0xd2, 0xd3, 0xd4, 0xd5, 0xd6, 0xd7, 0xd8, 0xd9, 0xda, 0xe1, 0xe2,
    0xe3, 0xe4, 0xe5, 0xe6, 0xe7, 0xe8, 0xe9, 0xea, 0xf1, 0xf2, 0xf3, 0xf4, 0xf5, 0xf6, 0xf7, 0xf8,
    0xf9, 0xfa,
};
constexpr uint8_t kAcChromaBits[16] = {0, 2, 1, 2, 4, 4, 3, 4, 7, 5, 4, 4, 0, 1, 2, 0x77};
constexpr uint8_t kAcChromaVals[162] = {
    0x00, 0x01, 0x02, 0x03, 0x11, 0x04, 0x05, 0x21, 0x31, 0x06, 0x12, 0x41, 0x51, 0x07, 0x61, 0x71,
    0x13, 0x22, 0x32, 0x81, 0x08, 0x14, 0x42, 0x91, 0xa1, 0xb1, 0xc1, 0x09, 0x23, 0x33, 0x52, 0xf0,
    0x15, 0x62, 0x72, 0xd1, 0x0a, 0x16, 0x24, 0x34, 0xe1, 0x25, 0xf1, 0x17, 0x18, 0x19, 0x1a, 0x26,
    0x27, 0x28, 0x29, 0x2a, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3a, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48,
    0x49, 0x4a, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5a, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68,
    0x69, 0x6a, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7a, 0x82, 0x83, 0x84, 0x85, 0x86, 0x87,
    0x88, 0x89, 0x8a, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9a, 0xa2, 0xa3, 0xa4, 0xa5,
    0xa6, 0xa7, 0xa8, 0xa9, 0xaa, 0xb2, 0xb3, 0xb4, 0xb5, 0xb6, 0xb7, 0xb8, 0xb9, 0xba, 0xc2, 0xc3,
    0xc4, 0xc5, 0xc6, 0xc7, 0xc8, 0xc9, 0xca, 0xd2, 0xd3, 0xd4, 0xd5, 0xd6, 0xd7, 0xd8, 0xd9, 0xda,
    0xe2, 0xe3, 0xe4, 0xe5, 0xe6, 0xe7, 0xe8, 0xe9, 0xea, 0xf2, 0xf3, 0xf4, 0xf5, 0xf6, 0xf7, 0xf8,
    0xf9, 0xfa,
};

struct Huffman {
  uint16_t code[256];
  uint8_t bits[256];  // 0 = not in the table
};

bool build_huffman(Huffman& h, const uint8_t bits[16], const uint8_t* vals, int n) {
  std::memset(&h, 0, sizeof h);
  int code = 0, k = 0;
  for (int len = 1; len <= 16; ++len) {
    for (int i = 0; i < bits[len - 1]; ++i) {
      if (k >= n) return false;
      const uint8_t sym = vals[k++];
      h.code[sym] = static_cast<uint16_t>(code);
      h.bits[sym] = static_cast<uint8_t>(len);
      ++code;
    }
    code <<= 1;
  }
  return k == n;
}

class Writer {
 public:
  Writer(uint8_t* out, size_t cap) : p_(out), cap_(cap) {}
  bool ok() const { return ok_; }
  size_t size() const { return pos_; }

  void byte(uint8_t v) {
    if (pos_ >= cap_) {
      ok_ = false;
      return;
    }
    p_[pos_++] = v;
  }
  void bytes(const void* d, size_t n) {
    if (!ok_ || n > cap_ - pos_) {
      ok_ = false;
      return;
    }
    std::memcpy(p_ + pos_, d, n);
    pos_ += n;
  }
  void u16be(uint16_t v) {
    byte(static_cast<uint8_t>(v >> 8));
    byte(static_cast<uint8_t>(v));
  }

  // Entropy-coded data: bytes of 0xff are followed by a stuffed 0x00.
  void entropy_bit(uint32_t bit) {
    acc_ = (acc_ << 1) | (bit & 1);
    if (++nbits_ == 8) {
      const uint8_t b = static_cast<uint8_t>(acc_);
      byte(b);
      if (b == 0xff) byte(0x00);
      acc_ = 0;
      nbits_ = 0;
    }
  }
  void entropy_bits(uint32_t v, int n) {
    for (int i = n - 1; i >= 0; --i) entropy_bit(v >> i);
  }
  void entropy_flush() {
    if (nbits_) {
      const int pad = 8 - nbits_;
      const uint8_t b = static_cast<uint8_t>((acc_ << pad) | ((1u << pad) - 1));
      byte(b);
      if (b == 0xff) byte(0x00);
      acc_ = 0;
      nbits_ = 0;
    }
  }

 private:
  uint8_t* p_;
  size_t cap_, pos_ = 0;
  uint32_t acc_ = 0;
  int nbits_ = 0;
  bool ok_ = true;
};

struct Source {
  enum Kind { kNone, kYuv420_8, kYuv420_10, kRgb32, kGray8 };
  Kind kind = kNone;
  bool full_range = true;
  int r = 0, g = 1, b = 2, a = 3;
  uint32_t w = 0, h = 0;
  const uint8_t* y = nullptr;
  const uint8_t* c = nullptr;
  uint64_t ys = 0, cs = 0;

  static Source of(const Surface& s) {
    Source r;
    r.w = s.width;
    r.h = s.height;
    r.y = s.plane[0];
    r.c = s.plane[1];
    r.ys = s.stride[0];
    r.cs = s.stride[1];
    switch (s.pixel_format) {
      case fourcc("420f"):
        r.kind = kYuv420_8;
        r.full_range = true;
        break;
      case fourcc("420v"):
        r.kind = kYuv420_8;
        r.full_range = false;
        break;
      case fourcc("xf20"):
        r.kind = kYuv420_10;
        r.full_range = true;
        break;
      case fourcc("x420"):
        r.kind = kYuv420_10;
        r.full_range = false;
        break;
      case fourcc("BGRA"):
        r.kind = kRgb32;
        r.r = 2, r.g = 1, r.b = 0, r.a = 3;
        break;
      case fourcc("RGBA"):
        r.kind = kRgb32;
        r.r = 0, r.g = 1, r.b = 2, r.a = 3;
        break;
      case 0x20:  // kCVPixelFormatType_32ARGB: A R G B bytes
      case fourcc("ARGB"):
        r.kind = kRgb32;
        r.r = 1, r.g = 2, r.b = 3, r.a = 0;
        break;
      case fourcc("L008"):
        r.kind = kGray8;
        break;
      default:
        break;
    }
    return r;
  }
  bool ok() const { return kind != kNone && w && h && y; }

  // Units of the source's own pixel format expanded to 8-bit full-range YCbCr codes.
  void rgb_at(uint32_t x, uint32_t yc, int& yy, int& cb, int& cr) const {
    const uint8_t* p = y + uint64_t(yc) * ys + uint64_t(x) * 4;
    const int R = p[r], G = p[g], B = p[b];
    int Y = (77 * R + 150 * G + 29 * B + 128) >> 8;
    int Cb = ((-43 * R - 85 * G + 128 * B + 128) >> 8) + 128;
    int Cr = ((128 * R - 107 * G - 21 * B + 128) >> 8) + 128;
    yy = Y < 0 ? 0 : Y > 255 ? 255 : Y;
    cb = Cb < 0 ? 0 : Cb > 255 ? 255 : Cb;
    cr = Cr < 0 ? 0 : Cr > 255 ? 255 : Cr;
  }
  void yuv_at(uint32_t x, uint32_t yc, int& yy, int& cb, int& cr) const {
    if (kind == kYuv420_8) {
      int Y = y[uint64_t(yc) * ys + x];
      const uint8_t* cp = c + uint64_t(yc >> 1) * cs + uint64_t(x >> 1) * 2;
      int Cb = cp[0], Cr = cp[1];
      if (!full_range) {
        Y = (Y - 16) * 255 / 219;
        Cb = 128 + (Cb - 128) * 255 / 224;
        Cr = 128 + (Cr - 128) * 255 / 224;
      }
      yy = Y < 0 ? 0 : Y > 255 ? 255 : Y;
      cb = Cb < 0 ? 0 : Cb > 255 ? 255 : Cb;
      cr = Cr < 0 ? 0 : Cr > 255 ? 255 : Cr;
    } else if (kind == kYuv420_10) {
      const uint8_t* yp = y + uint64_t(yc) * ys + uint64_t(x) * 2;
      uint16_t yw;
      std::memcpy(&yw, yp, 2);
      const uint8_t* cp = c + uint64_t(yc >> 1) * cs + uint64_t(x >> 1) * 4;
      uint16_t cw[2];
      std::memcpy(cw, cp, 4);
      int Y = int(yw >> 6), Cb = int(cw[0] >> 6), Cr = int(cw[1] >> 6);
      if (!full_range) {
        Y = (Y - 64) * 1023 / 876;
        Cb = 512 + (Cb - 512) * 1023 / 896;
        Cr = 512 + (Cr - 512) * 1023 / 896;
      }
      yy = (Y * 255 + 511) / 1023;
      cb = (Cb * 255 + 511) / 1023;
      cr = (Cr * 255 + 511) / 1023;
    } else if (kind == kRgb32) {
      rgb_at(x, yc, yy, cb, cr);
    } else {
      int Y = y[uint64_t(yc) * ys + x];
      yy = Y, cb = 128, cr = 128;
    }
  }
};

// One 8x8 block of samples (already centred: sample - 128).
void fdct(const int in[64], double cosv[8][8], const uint8_t qzz[64], int out[64]) {
  double tmp[64];
  for (int row = 0; row < 8; ++row) {
    const int* src = in + row * 8;
    for (int u = 0; u < 8; ++u) {
      double s = 0;
      for (int x = 0; x < 8; ++x) s += src[x] * cosv[u][x];
      const double c = u == 0 ? 0.3535533905932738 : 0.5;  // 0.5 * C(u)
      tmp[row * 8 + u] = s * c;
    }
  }
  double f[64];
  for (int u = 0; u < 8; ++u) {
    for (int v = 0; v < 8; ++v) {
      double s = 0;
      for (int y = 0; y < 8; ++y) s += tmp[y * 8 + u] * cosv[v][y];
      const double c = v == 0 ? 0.3535533905932738 : 0.5;
      f[v * 8 + u] = s * c;
    }
  }
  for (int k = 0; k < 64; ++k) {
    const double x = f[kZigzag[k]] / qzz[k];
    const double r = x >= 0 ? x + 0.5 : x - 0.5;
    int v = static_cast<int>(r);
    if (k == 0) {
      if (v > 1023) v = 1023;
      if (v < -1024) v = -1024;
    } else {
      if (v > 1023) v = 1023;
      if (v < -1023) v = -1023;
    }
    out[k] = v;
  }
}

int magnitude_category(int v) {
  int a = v < 0 ? -v : v;
  int n = 0;
  while (a) {
    ++n;
    a >>= 1;
  }
  return n;
}

void encode_block(Writer& w, const int coef[64], const Huffman& dc, const Huffman& ac, int& prev_dc) {
  const int diff = coef[0] - prev_dc;
  prev_dc = coef[0];
  const int cat = magnitude_category(diff);
  if (cat > 11) return;  // cannot be coded in baseline; caller's quant tables are pathological
  w.entropy_bits(dc.code[cat], dc.bits[cat]);
  if (cat) {
    const int bits = diff >= 0 ? diff : diff + (1 << cat) - 1;
    w.entropy_bits(static_cast<uint32_t>(bits), cat);
  }
  int run = 0;
  for (int k = 1; k < 64; ++k) {
    const int v = coef[k];
    if (v == 0) {
      ++run;
      continue;
    }
    while (run >= 16) {
      w.entropy_bits(ac.code[0xf0], ac.bits[0xf0]);
      run -= 16;
    }
    const int n = magnitude_category(v);
    if (n > 10) return;
    const uint8_t sym = static_cast<uint8_t>((run << 4) | n);
    w.entropy_bits(ac.code[sym], ac.bits[sym]);
    const int bits = v >= 0 ? v : v + (1 << n) - 1;
    w.entropy_bits(static_cast<uint32_t>(bits), n);
    run = 0;
  }
  if (run) w.entropy_bits(ac.code[0x00], ac.bits[0x00]);
}

void write_dqt(Writer& w, int id, const uint8_t q[64]) {
  w.u16be(0xffdb);
  w.u16be(67);
  w.byte(id & 0x0f);  // 8-bit precision, table id
  w.bytes(q, 64);
}

void write_dht(Writer& w, int cls, int id, const uint8_t bits[16], const uint8_t* vals, int n) {
  w.u16be(0xffc4);
  w.u16be(static_cast<uint16_t>(2 + 1 + 16 + n));
  w.byte(static_cast<uint8_t>((cls << 4) | id));
  w.bytes(bits, 16);
  w.bytes(vals, static_cast<size_t>(n));
}

void make_table(const uint16_t* q, const uint16_t* std_natural, uint8_t out_zz[64]) {
  bool any = false;
  if (q) {
    for (int k = 0; k < 64; ++k)
      if (q[k]) any = true;
  }
  for (int k = 0; k < 64; ++k) {
    int v = any ? q[k] : int(std_natural[kZigzag[k]]);
    if (v < 1) v = 1;
    if (v > 255) v = 255;
    out_zz[k] = static_cast<uint8_t>(v);
  }
}

}  // namespace

bool can_encode(uint32_t pixel_format) {
  switch (pixel_format) {
    case fourcc("420f"):
    case fourcc("420v"):
    case fourcc("xf20"):
    case fourcc("x420"):
    case fourcc("BGRA"):
    case fourcc("RGBA"):
    case fourcc("ARGB"):
    case 0x20:
    case fourcc("L008"):
      return true;
    default:
      return false;
  }
}

size_t encode_jpeg(const Surface& src, const EncodeOptions& opt, uint8_t* out, size_t cap) {
  Source s = Source::of(src);
  if (!s.ok() || !out) return 0;
  const uint32_t w = opt.width ? opt.width : s.w;
  const uint32_t h = opt.height ? opt.height : s.h;
  if (!w || !h || uint64_t(opt.x) + w > s.w || uint64_t(opt.y) + h > s.h) return 0;
  const uint8_t sub = opt.subsampling;
  int hsam = 1, vsam = 1;
  switch (sub) {
    case 0: hsam = 1, vsam = 1; break;
    case 1: hsam = 2, vsam = 1; break;
    case 3: hsam = 2, vsam = 2; break;
    case 4: hsam = 4, vsam = 1; break;
    default: return 0;
  }
  const int mcu_w = 8 * hsam, mcu_h = 8 * vsam;

  uint8_t qy[64], qc[64];
  make_table(opt.luma_quant, kStdLuma, qy);
  make_table(opt.chroma_quant, kStdChroma, qc);

  Huffman dc_y, ac_y, dc_c, ac_c;
  if (!build_huffman(dc_y, kDcLumaBits, kDcLumaVals, 12) ||
      !build_huffman(ac_y, kAcLumaBits, kAcLumaVals, 162) ||
      !build_huffman(dc_c, kDcChromaBits, kDcChromaVals, 12) ||
      !build_huffman(ac_c, kAcChromaBits, kAcChromaVals, 162))
    return 0;

  double cosv[8][8];
  const double pi = 3.14159265358979323846;
  for (int u = 0; u < 8; ++u)
    for (int x = 0; x < 8; ++x) cosv[u][x] = std::cos((2.0 * x + 1.0) * u * pi / 16.0);

  Writer wr(out, cap);
  // Start of image and JFIF header.
  static const uint8_t kJfif[18] = {0xff, 0xd8, 0xff, 0xe0, 0x00, 0x10, 'J',  'F',  'I',  'F',
                                    0x00, 0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01};
  // (The three trailing zeros of the APP0 payload follow: density 1x1, thumb 0x0.)
  wr.bytes(kJfif, sizeof kJfif);
  wr.byte(0x00);
  wr.byte(0x00);

  write_dqt(wr, 0, qy);
  write_dqt(wr, 1, qc);

  // SOF0
  wr.u16be(0xffc0);
  wr.u16be(17);
  wr.byte(8);
  wr.u16be(static_cast<uint16_t>(h));
  wr.u16be(static_cast<uint16_t>(w));
  wr.byte(3);
  wr.byte(1);
  wr.byte(static_cast<uint8_t>((hsam << 4) | vsam));
  wr.byte(0);
  wr.byte(2);
  wr.byte(0x11);
  wr.byte(1);
  wr.byte(3);
  wr.byte(0x11);
  wr.byte(1);

  write_dht(wr, 0, 0, kDcLumaBits, kDcLumaVals, 12);
  write_dht(wr, 1, 0, kAcLumaBits, kAcLumaVals, 162);
  write_dht(wr, 0, 1, kDcChromaBits, kDcChromaVals, 12);
  write_dht(wr, 1, 1, kAcChromaBits, kAcChromaVals, 162);

  // SOS
  wr.u16be(0xffda);
  wr.u16be(12);
  wr.byte(3);
  wr.byte(1);
  wr.byte(0x00);
  wr.byte(2);
  wr.byte(0x11);
  wr.byte(3);
  wr.byte(0x11);
  wr.byte(0);
  wr.byte(63);
  wr.byte(0);

  int prev_y = 0, prev_cb = 0, prev_cr = 0;
  const uint32_t mcus_x = (w + mcu_w - 1) / mcu_w;
  const uint32_t mcus_y = (h + mcu_h - 1) / mcu_h;
  const int blocks_x = hsam, blocks_y = vsam;
  int yblock[64], cbb[64], crb[64], coef[64];

  auto load_luma_block = [&](uint32_t ox, uint32_t oy) {
    for (int j = 0; j < 8; ++j) {
      uint32_t py = oy + j;
      if (py >= h) py = h - 1;
      for (int i = 0; i < 8; ++i) {
        uint32_t px = ox + i;
        if (px >= w) px = w - 1;
        int Y, Cb, Cr;
        s.yuv_at(opt.x + px, opt.y + py, Y, Cb, Cr);
        yblock[j * 8 + i] = Y - 128;
      }
    }
  };
  auto load_chroma_block = [&](uint32_t ox, uint32_t oy, uint32_t sh, uint32_t sv, bool want_cr, int* out) {
    for (int j = 0; j < 8; ++j) {
      uint32_t py = oy + uint32_t(j) * sv;
      for (int i = 0; i < 8; ++i) {
        uint32_t px = ox + uint32_t(i) * sh;
        int sum = 0;
        for (uint32_t dy = 0; dy < sv; ++dy) {
          for (uint32_t dx = 0; dx < sh; ++dx) {
            uint32_t qx = px + dx, qy = py + dy;
            if (qx >= w) qx = w - 1;
            if (qy >= h) qy = h - 1;
            int Y, Cb, Cr;
            s.yuv_at(opt.x + qx, opt.y + qy, Y, Cb, Cr);
            sum += want_cr ? Cr : Cb;
          }
        }
        const int avg = (sum + static_cast<int>(sh * sv) / 2) / static_cast<int>(sh * sv);
        out[j * 8 + i] = avg - 128;
      }
    }
  };

  for (uint32_t my = 0; my < mcus_y && wr.ok(); ++my) {
    for (uint32_t mx = 0; mx < mcus_x && wr.ok(); ++mx) {
      const uint32_t mcu_x = mx * mcu_w, mcu_y = my * mcu_h;
      for (int by = 0; by < blocks_y; ++by) {
        for (int bx = 0; bx < blocks_x; ++bx) {
          load_luma_block(mcu_x + bx * 8, mcu_y + by * 8);
          fdct(yblock, cosv, qy, coef);
          encode_block(wr, coef, dc_y, ac_y, prev_y);
        }
      }
      load_chroma_block(mcu_x, mcu_y, hsam, vsam, false, cbb);
      fdct(cbb, cosv, qc, coef);
      encode_block(wr, coef, dc_c, ac_c, prev_cb);
      load_chroma_block(mcu_x, mcu_y, hsam, vsam, true, crb);
      fdct(crb, cosv, qc, coef);
      encode_block(wr, coef, dc_c, ac_c, prev_cr);
    }
  }
  wr.entropy_flush();
  wr.u16be(0xffd9);
  if (!wr.ok()) return 0;
  return wr.size();
}

namespace {

struct HuffDec {
  uint8_t counts[17] = {};
  uint16_t first_code[17] = {};
  int first_index[17] = {};
  uint8_t vals[256] = {};
  int nvals = 0;
  bool valid = false;
};

bool build_decoder(HuffDec& h, const uint8_t bits[16], const uint8_t* vals, int n) {
  std::memset(&h, 0, sizeof h);
  if (n < 1 || n > 256) return false;
  int code = 0, idx = 0;
  for (int len = 1; len <= 16; ++len) {
    const int count = bits[len - 1];
    if (idx + count > n || idx + count > 256) return false;
    h.counts[len] = static_cast<uint8_t>(count);
    h.first_code[len] = static_cast<uint16_t>(code);
    h.first_index[len] = idx;
    if (len == 16 && code + count > 0x10000) return false;
    idx += count;
    code = (code + count) << 1;
  }
  if (idx != n) return false;
  std::memcpy(h.vals, vals, static_cast<size_t>(n));
  h.nvals = n;
  h.valid = true;
  return true;
}

struct BitReader {
  const uint8_t* p;
  size_t n, pos = 0;
  uint8_t acc = 0;
  int nbits = 0;
  bool err = false;

  uint8_t next_data_byte() {
    while (pos < n) {
      const uint8_t b = p[pos++];
      if (b != 0xff) return b;
      if (pos < n && p[pos] == 0x00) {
        ++pos;
        return 0xff;
      }
      --pos;  // a marker: leave it for the caller and run out of data
      err = true;
      return 0;
    }
    err = true;
    return 0;
  }
  int bit() {
    if (!nbits) {
      acc = next_data_byte();
      if (err) return 0;
      nbits = 8;
    }
    const int b = (acc >> 7) & 1;
    acc = static_cast<uint8_t>(acc << 1);
    --nbits;
    return b;
  }
  int bits(int s) {
    int v = 0;
    for (int i = 0; i < s; ++i) v = (v << 1) | bit();
    return v;
  }
};

int decode_huff(BitReader& br, const HuffDec& h) {
  if (!h.valid) {
    br.err = true;
    return -1;
  }
  int code = 0;
  for (int len = 1; len <= 16; ++len) {
    code = (code << 1) | br.bit();
    if (br.err) return -1;
    const int count = h.counts[len];
    if (count && code >= h.first_code[len] && code - h.first_code[len] < count)
      return h.vals[h.first_index[len] + code - h.first_code[len]];
  }
  br.err = true;
  return -1;
}

int receive_extend(BitReader& br, int s) {
  if (!s) return 0;
  int v = br.bits(s);
  if (v < (1 << (s - 1))) v += (-1 << s) + 1;
  return v;
}

void idct(const int nat[64], double cosv[8][8], uint8_t out[64]) {
  // Separable inverse DCT: scale 0.5*C(u) horizontally, then 0.5*C(v) vertically.
  double tmp[64];
  for (int v = 0; v < 8; ++v) {
    for (int x = 0; x < 8; ++x) {
      double s = 0;
      for (int u = 0; u < 8; ++u) {
        const double cu = u == 0 ? 0.3535533905932738 : 0.5;
        s += nat[v * 8 + u] * cu * cosv[u][x];
      }
      tmp[v * 8 + x] = s;
    }
  }
  for (int y = 0; y < 8; ++y) {
    for (int x = 0; x < 8; ++x) {
      double s = 0;
      for (int v = 0; v < 8; ++v) {
        const double cv = v == 0 ? 0.3535533905932738 : 0.5;
        s += tmp[v * 8 + x] * cv * cosv[v][y];
      }
      const int val = static_cast<int>(std::floor(s + 128.5));
      out[y * 8 + x] = static_cast<uint8_t>(val < 0 ? 0 : val > 255 ? 255 : val);
    }
  }
}

struct Comp {
  int id = 0, hs = 1, vs = 1, qid = 0;
  int dc_tab = 0, ac_tab = 0;
  int stride = 0, height = 0;
  std::vector<uint8_t> px;
};

int clamp_idx(int v, int n) { return v < 0 ? 0 : v >= n ? n - 1 : v; }

}  // namespace

bool decode_jpeg(const uint8_t* data, size_t size, const SurfaceOut& dst,
                 uint32_t* jpeg_width, uint32_t* jpeg_height) {
  if (!data || size < 4 || data[0] != 0xff || data[1] != 0xd8) return false;
  uint8_t qtab[4][64] = {};
  bool qvalid[4] = {};
  HuffDec dct[4], act[4];
  Comp comps[4];
  int ncomp = 0, width = 0, height = 0, max_h = 1, max_v = 1;
  int restart = 0;
  size_t pos = 2;
  bool seen_sos = false;
  int scan_ns = 0, scan_idx[4] = {0}, scan_td[4] = {0}, scan_ta[4] = {0};
  size_t scan_pos = 0;
  bool scan_seen[4] = {};

  while (pos + 1 < size) {
    if (data[pos] != 0xff) return false;
    while (pos < size && data[pos] == 0xff) ++pos;
    if (pos >= size) return false;
    const uint8_t marker = data[pos++];
    if (marker == 0xd8 || marker == 0x01 || (marker >= 0xd0 && marker <= 0xd7)) continue;
    if (marker == 0xd9) break;
    if (pos + 2 > size) return false;
    const uint16_t len = static_cast<uint16_t>((data[pos] << 8) | data[pos + 1]);
    if (len < 2 || pos + len > size) return false;
    const uint8_t* seg = data + pos + 2;
    const size_t slen = len - 2;
    pos += len;
    if (marker == 0xdb) {
      size_t o = 0;
      while (o < slen) {
        if (o + 65 > slen) return false;
        const uint8_t pq = seg[o] >> 4, tq = seg[o] & 15;
        ++o;
        if (pq != 0 || tq > 3) return false;
        std::memcpy(qtab[tq], seg + o, 64);
        qvalid[tq] = true;
        o += 64;
      }
    } else if (marker == 0xc0) {
      if (slen < 6 || seg[0] != 8) return false;
      height = (seg[1] << 8) | seg[2];
      width = (seg[3] << 8) | seg[4];
      ncomp = seg[5];
      if (!width || !height || (ncomp != 1 && ncomp != 3) || slen < static_cast<size_t>(6 + 3 * ncomp))
        return false;  // only grayscale and three-component YCbCr are implemented
      max_h = max_v = 1;
      for (int i = 0; i < ncomp; ++i) {
        Comp& c = comps[i];
        c.id = seg[6 + 3 * i];
        const uint8_t hv = seg[7 + 3 * i];
        c.hs = hv >> 4;
        c.vs = hv & 15;
        c.qid = seg[8 + 3 * i];
        if (c.hs < 1 || c.hs > 4 || c.vs < 1 || c.vs > 4 || c.qid > 3 || !qvalid[c.qid])
          return false;
        max_h = std::max(max_h, c.hs);
        max_v = std::max(max_v, c.vs);
      }
    } else if (marker >= 0xc1 && marker <= 0xc3) {
      return false;  // non-baseline (extended/progressive/lossless)
    } else if (marker == 0xc4) {
      size_t o = 0;
      while (o < slen) {
        if (o + 17 > slen) return false;
        const uint8_t tc = seg[o] >> 4, th = seg[o] & 15;
        if (tc > 1 || th > 3) return false;
        uint8_t bits[16];
        std::memcpy(bits, seg + o + 1, 16);
        int sum = 0;
        for (int i = 0; i < 16; ++i) sum += bits[i];
        if (sum < 1 || sum > 256 || o + 17 + sum > slen) return false;
        if (tc == 0) {
          if (!build_decoder(dct[th], bits, seg + o + 17, sum)) return false;
        } else {
          if (!build_decoder(act[th], bits, seg + o + 17, sum)) return false;
        }
        o += 17 + static_cast<size_t>(sum);
      }
    } else if (marker == 0xdd) {
      if (slen < 2) return false;
      restart = (seg[0] << 8) | seg[1];
      if (restart) return false;  // restart markers are not written by the capture path
    } else if (marker == 0xda) {
      if (slen < 4) return false;
      scan_ns = seg[0];
      if (scan_ns < 1 || scan_ns > 4 || slen < static_cast<size_t>(1 + 2 * scan_ns + 3))
        return false;
      for (int i = 0; i < scan_ns; ++i) {
        const int cs = seg[1 + 2 * i], tabs = seg[2 + 2 * i];
        int found = -1;
        for (int k = 0; k < ncomp; ++k)
          if (comps[k].id == cs) found = k;
        if (found < 0 || scan_seen[found]) return false;  // unknown or duplicate component
        scan_seen[found] = true;
        const int td = tabs >> 4, ta = tabs & 15;
        if (td > 3 || ta > 3 || !dct[td].valid || !act[ta].valid) return false;
        scan_idx[i] = found;
        scan_td[i] = td;
        scan_ta[i] = ta;
        comps[found].dc_tab = td;
        comps[found].ac_tab = ta;
      }
      if (scan_ns != ncomp) return false;  // one interleaved scan must cover every component
      if (seg[1 + 2 * scan_ns] != 0 || seg[2 + 2 * scan_ns] != 63 ||
          seg[3 + 2 * scan_ns] != 0)
        return false;  // only the baseline sequential scan
      scan_pos = pos;
      seen_sos = true;
      break;
    } else if (marker == 0xc8) {
      return false;
    }
  }
  if (!seen_sos || ncomp < 1) return false;
  if (scan_ns == 1 && ncomp != 1) return false;

  // Component sample grids, padded to whole MCUs.
  const int sc_ns = scan_ns;
  int sh = 1, sv = 1;
  if (sc_ns == 1) {
    sh = comps[0].hs;
    sv = comps[0].vs;
  } else {
    sh = max_h;
    sv = max_v;
  }
  const int mcu_w = 8 * sh, mcu_h = 8 * sv;
  const int mcus_x = (width + mcu_w - 1) / mcu_w;
  const int mcus_y = (height + mcu_h - 1) / mcu_h;
  for (int i = 0; i < ncomp; ++i) {
    Comp& c = comps[i];
    c.stride = mcus_x * c.hs * 8;
    c.height = mcus_y * c.vs * 8;
    if (c.stride <= 0 || c.height <= 0) return false;
    const size_t bytes = static_cast<size_t>(c.stride) * static_cast<size_t>(c.height);
    if (bytes > (64u << 20)) return false;
    c.px.assign(bytes, 0);
  }

  double cosv[8][8];
  const double pi = 3.14159265358979323846;
  for (int u = 0; u < 8; ++u)
    for (int x = 0; x < 8; ++x) cosv[u][x] = std::cos((2.0 * x + 1.0) * u * pi / 16.0);

  BitReader br{data + scan_pos, size - scan_pos};
  int prev_dc[4] = {0, 0, 0, 0};
  uint8_t blk[64];
  int coef[64];
  int nat[64];

  auto decode_block = [&](int ci) {
    Comp& c = comps[ci];
    std::memset(coef, 0, sizeof coef);
    const int s = decode_huff(br, dct[c.dc_tab]);
    if (s < 0 || s > 11) {
      br.err = true;
      return;
    }
    prev_dc[ci] += receive_extend(br, s);
    coef[0] = prev_dc[ci];
    for (int k = 1; k < 64 && !br.err;) {
      const int rs = decode_huff(br, act[c.ac_tab]);
      if (rs < 0) return;
      const int r = rs >> 4, sz = rs & 15;
      if (sz == 0) {
        if (r == 15) {
          k += 16;
          continue;
        }
        break;
      }
      k += r;
      if (k >= 64) {
        br.err = true;
        return;
      }
      coef[k] = receive_extend(br, sz);
      ++k;
    }
    if (br.err) return;
    for (int k = 0; k < 64; ++k) nat[kZigzag[k]] = coef[k] * qtab[c.qid][k];
    idct(nat, cosv, blk);
  };

  for (int my = 0; my < mcus_y && !br.err; ++my) {
    for (int mx = 0; mx < mcus_x && !br.err; ++mx) {
      for (int s = 0; s < sc_ns && !br.err; ++s) {
        const int ci = scan_idx[s];
        Comp& c = comps[ci];
        for (int by = 0; by < c.vs && !br.err; ++by) {
          for (int bx = 0; bx < c.hs && !br.err; ++bx) {
            decode_block(ci);
            if (br.err) break;
            const int ox = (mx * c.hs + bx) * 8;
            const int oy = (my * c.vs + by) * 8;
            for (int y = 0; y < 8; ++y)
              std::memcpy(c.px.data() + static_cast<size_t>(oy + y) * c.stride + ox, blk + y * 8, 8);
          }
        }
      }
    }
  }
  if (br.err) return false;

  if (jpeg_width) *jpeg_width = static_cast<uint32_t>(width);
  if (jpeg_height) *jpeg_height = static_cast<uint32_t>(height);
  const uint32_t fmt = dst.pixel_format;
  const bool is420f = fmt == fourcc("420f"), is420v = fmt == fourcc("420v");
  const bool isxf20 = fmt == fourcc("xf20"), isx420 = fmt == fourcc("x420");
  const bool isBgra = fmt == fourcc("BGRA"), isRgba = fmt == fourcc("RGBA");
  const bool isArgb = fmt == fourcc("ARGB") || fmt == 0x20;
  const bool isGray = fmt == fourcc("L008");
  if (!(is420f || is420v || isxf20 || isx420 || isBgra || isRgba || isArgb || isGray))
    return false;
  int r_at = 2, g_at = 1, b_at = 0, a_at = 3;
  if (isRgba) {
    r_at = 0, g_at = 1, b_at = 2, a_at = 3;
  } else if (isArgb) {
    r_at = 1, g_at = 2, b_at = 3, a_at = 0;
  }
  const bool yuv = is420f || is420v || isxf20 || isx420;
  if (yuv && (!dst.plane[0] || !dst.plane[1])) return false;
  if ((isBgra || isRgba || isArgb || isGray) && !dst.plane[0]) return false;
  const int ow = dst.width ? std::min<int>(dst.width, width) : width;
  const int oh = dst.height ? std::min<int>(dst.height, height) : height;
  if (ow <= 0 || oh <= 0) return false;

  auto sample_comp = [&](const Comp& c, int x, int y) -> int {
    x = clamp_idx(x, width);
    y = clamp_idx(y, height);
    const int sx = std::min(c.stride - 1, (x * c.hs) / max_h);
    const int sy = std::min(c.height - 1, (y * c.vs) / max_v);
    return c.px[static_cast<size_t>(sy) * c.stride + sx];
  };
  auto get_ycc = [&](int x, int y, int& Y, int& Cb, int& Cr) {
    if (ncomp == 1) {
      Y = sample_comp(comps[0], x, y);
      Cb = Cr = 128;
      return;
    }
    Y = sample_comp(comps[0], x, y);
    Cb = sample_comp(comps[1], x, y);
    Cr = sample_comp(comps[2], x, y);
  };
  auto range_adjust = [&](int Y, int Cb, int Cr, bool full, int& Y2, int& Cb2, int& Cr2) {
    if (full) {
      Y2 = Y, Cb2 = Cb, Cr2 = Cr;
    } else {
      Y2 = std::min(255, std::max(0, ((Y * 219 + 127) / 255) + 16));
      Cb2 = std::min(255, std::max(0, ((Cb - 128) * 224 + 127) / 255 + 128));
      Cr2 = std::min(255, std::max(0, ((Cr - 128) * 224 + 127) / 255 + 128));
    }
  };

  if (yuv) {
    const bool ten = isxf20 || isx420;
    const bool full = is420f || isxf20;
    const int cw = (ow + 1) / 2, ch = (oh + 1) / 2;
    for (int y = 0; y < oh; ++y) {
      uint8_t* yrow = dst.plane[0] + static_cast<size_t>(y) * dst.stride[0];
      for (int x = 0; x < ow; ++x) {
        int Y, Cb, Cr;
        get_ycc(x, y, Y, Cb, Cr);
        int Y2, Cb2, Cr2;
        range_adjust(Y, Cb, Cr, full, Y2, Cb2, Cr2);
        if (ten) {
          const uint16_t w = static_cast<uint16_t>(((Y2 * 1023 + 127) / 255) << 6);
          std::memcpy(yrow + static_cast<size_t>(x) * 2, &w, 2);
        } else {
          yrow[x] = static_cast<uint8_t>(Y2);
        }
      }
    }
    for (int y = 0; y < ch; ++y) {
      uint8_t* crow = dst.plane[1] + static_cast<size_t>(y) * dst.stride[1];
      for (int x = 0; x < cw; ++x) {
        int Y, Cb, Cr;
        get_ycc(std::min(x * 2, width - 1), std::min(y * 2, height - 1), Y, Cb, Cr);
        int Y2, Cb2, Cr2;
        range_adjust(Y, Cb, Cr, full, Y2, Cb2, Cr2);
        if (ten) {
          uint16_t w[2] = {static_cast<uint16_t>(((Cb2 * 1023 + 127) / 255) << 6),
                           static_cast<uint16_t>(((Cr2 * 1023 + 127) / 255) << 6)};
          std::memcpy(crow + static_cast<size_t>(x) * 4, w, 4);
        } else {
          const uint8_t w[2] = {static_cast<uint8_t>(Cb2), static_cast<uint8_t>(Cr2)};
          std::memcpy(crow + static_cast<size_t>(x) * 2, w, 2);
        }
      }
    }
  } else if (isGray) {
    for (int y = 0; y < oh; ++y) {
      uint8_t* row = dst.plane[0] + static_cast<size_t>(y) * dst.stride[0];
      for (int x = 0; x < ow; ++x) {
        int Y, Cb, Cr;
        get_ycc(x, y, Y, Cb, Cr);
        row[x] = static_cast<uint8_t>(Y);
      }
    }
  } else {
    for (int y = 0; y < oh; ++y) {
      uint8_t* row = dst.plane[0] + static_cast<size_t>(y) * dst.stride[0];
      for (int x = 0; x < ow; ++x) {
        int Y, Cb, Cr;
        get_ycc(x, y, Y, Cb, Cr);
        const int cb = Cb - 128, cr = Cr - 128;
        int R = Y + ((359 * cr + 128) >> 8);
        int G = Y - ((88 * cb + 183 * cr + 128) >> 8);
        int B = Y + ((454 * cb + 128) >> 8);
        R = std::min(255, std::max(0, R));
        G = std::min(255, std::max(0, G));
        B = std::min(255, std::max(0, B));
        uint8_t* p = row + static_cast<size_t>(x) * 4;
        p[r_at] = static_cast<uint8_t>(R);
        p[g_at] = static_cast<uint8_t>(G);
        p[b_at] = static_cast<uint8_t>(B);
        p[a_at] = 255;
      }
    }
  }
  return true;
}

}  // namespace idroid::jpeg
