// SPDX-License-Identifier: GPL-3.0-or-later

#include "applejpeg.h"

#include <time.h>

#include <algorithm>
#include <atomic>
#include <cstring>

#include "iosurface.h"
#include "jpeg.h"
#include "log.h"
#include "scaler.h"

namespace idroid {
extern char g_exe_path[1024];
}

namespace idroid::applejpeg {
namespace {

constexpr int32_t kIOReturnSuccess = 0;
constexpr int32_t kIOReturnBadArgument = static_cast<int32_t>(0xe00002c2);
constexpr int32_t kIOReturnUnsupported = static_cast<int32_t>(0xe00002c7);
// The error CMPhotoUnifiedJPEGEncoderEncode treats as "the destination is too small" and
// retries with a larger surface.
constexpr int32_t kIOReturnJPEGNoSpace = static_cast<int32_t>(0xe00002e8);

constexpr size_t kStructSize = 0xda0;

uint32_t u32(const std::string& s, size_t o) {
  uint32_t v = 0;
  if (o + 4 <= s.size()) std::memcpy(&v, s.data() + o, 4);
  return v;
}

uint64_t now_us() {
  struct timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return uint64_t(ts.tv_sec) * 1000000 + uint64_t(ts.tv_nsec) / 1000;
}

// The image surfaces used by the JPEG codec: the scaler's checks cover the shared RGB/YUV
// formats, including each plane's geometry and allocation. L008 gets the same treatment here.
bool jpegSurfaceLayout(const iosurface::Props& p) {
  if (p.pixel_format != 0x4c303038) return scaler::knows(p);
  if (!p.width || !p.height || p.plane_count > 1) return false;
  const bool planar = p.plane_count == 1;
  const iosurface::Plane& pl = p.planes[0];
  const uint64_t offset = planar ? pl.offset : p.offset;
  const uint64_t stride = planar ? pl.bytes_per_row : p.bytes_per_row;
  const uint64_t elements = planar ? pl.bytes_per_element : p.bytes_per_element;
  const uint64_t ew = planar ? pl.element_width : p.element_width;
  const uint64_t eh = planar ? pl.element_height : p.element_height;
  if (elements > 1 || ew > 1 || eh > 1 || stride < p.width) return false;
  if (planar && (pl.width < p.width || pl.height < p.height)) return false;
  uint64_t last = 0;
  if (__builtin_mul_overflow(p.height - 1, stride, &last) ||
      __builtin_add_overflow(last, p.width, &last)) return false;
  return offset <= p.alloc_size && last <= p.alloc_size - offset;
}

struct HeldSurface {  uint32_t id = 0;
  iosurface::Props p{};
  uint8_t* base = nullptr;
  bool held = false;

  ~HeldSurface() {
    if (held) iosurface::unhold(id);
  }
  bool take(uint32_t surface) {
    void* b = nullptr;
    if (!iosurface::hold(surface, &p, &b)) return false;
    id = surface;
    base = static_cast<uint8_t*>(b);
    held = true;
    return true;
  }
  const uint8_t* plane(int i, uint64_t* stride) const {
    if (i < 4 && i < static_cast<int>(p.plane_count)) {
      if (stride) *stride = p.planes[i].bytes_per_row;
      return base + p.planes[i].offset;
    }
    if (i == 0 && p.plane_count == 0) {
      if (stride) *stride = p.bytes_per_row;
      return base + p.offset;
    }
    return nullptr;
  }
  uint8_t* dest(size_t* cap) const {
    uint64_t off = p.plane_count ? p.planes[0].offset : p.offset;
    if (off >= p.alloc_size) return nullptr;
    *cap = static_cast<size_t>(p.alloc_size - off);
    return base + off;
  }
};

const char* fmt_code(uint32_t f, char out[5]) {
  out[0] = static_cast<char>(f >> 24);
  out[1] = static_cast<char>(f >> 16);
  out[2] = static_cast<char>(f >> 8);
  out[3] = static_cast<char>(f);
  out[4] = 0;
  for (int i = 0; i < 4; ++i)
    if (out[i] && (out[i] < 0x20 || out[i] > 0x7e)) out[i] = '?';
  return out;
}

int32_t encode(const std::string& in, std::vector<uint8_t>& out) {
  static std::atomic<int> logged{0};
  const uint32_t src_id = u32(in, 0x00);
  const uint32_t src_size = u32(in, 0x04);
  const uint32_t dst_id = u32(in, 0x08);
  const uint32_t dst_size = u32(in, 0x0c);
  const uint32_t width = u32(in, 0x14);
  const uint32_t height = u32(in, 0x18);
  const uint32_t flags = u32(in, 0x20);
  const uint32_t xoff = u32(in, 0x24);
  const uint32_t yoff = u32(in, 0x28);
  const uint32_t subsampling = u32(in, 0x2c);
  const uint32_t codec = u32(in, 0x48);
  const uint32_t out_width = u32(in, 0x4c);
  const uint32_t out_height = u32(in, 0x50);
  const uint32_t field54 = u32(in, 0x54);
  const uint32_t field58 = u32(in, 0x58);
  const size_t first_log = logged.fetch_add(1);

  HeldSurface src, dst;
  if (!src.take(src_id)) {
    ILOG(kMissing, "AppleJPEG encode: source surface %u not found", src_id);
    return kIOReturnBadArgument;
  }
  if (!dst.take(dst_id)) {
    ILOG(kMissing, "AppleJPEG encode: destination surface %u not found", dst_id);
    return kIOReturnBadArgument;
  }
  char sf[5], df[5], cf[5];
  if (first_log < 4) {
    logf("AppleJPEG encode #%zu: src %u %s %ux%u planes %u bpr %llu size %llu | dst %u %s %ux%u "
         "planes %u bpr %llu size %llu | in: size %u/%u wh %ux%u xy %u,%u sub %u flags %#x codec %#x %s "
         "outwh %ux%u f54 %u f58 %u",
         first_log, src_id, fmt_code(src.p.pixel_format, sf), unsigned(src.p.width),
         unsigned(src.p.height), unsigned(src.p.plane_count),
         (unsigned long long)src.p.bytes_per_row, (unsigned long long)src.p.alloc_size, dst_id,
         fmt_code(dst.p.pixel_format, df), unsigned(dst.p.width), unsigned(dst.p.height),
         unsigned(dst.p.plane_count), (unsigned long long)dst.p.bytes_per_row,
         (unsigned long long)dst.p.alloc_size, src_size, dst_size, width, height, xoff, yoff,
         subsampling, flags, codec, fmt_code(codec, cf), out_width, out_height, field54, field58);
  }
  if (!jpeg::can_encode(src.p.pixel_format)) {
    ILOG(kMissing, "AppleJPEG encode: unsupported source format %#x '%s'", src.p.pixel_format,
         fmt_code(src.p.pixel_format, sf));
    return kIOReturnUnsupported;
  }
  if (!jpegSurfaceLayout(src.p)) {
    ILOG(kMissing, "AppleJPEG encode: source surface %u has an incompatible plane layout", src_id);
    return kIOReturnBadArgument;
  }
  // The request's geometry fields have varied in order across request paths; pick the
  // first reading that describes a region inside the source surface, falling back to the
  // whole surface.
  uint32_t ex = xoff, ey = yoff, ew = width, eh = height;
  auto fits = [&](uint32_t x, uint32_t y, uint32_t w, uint32_t h) {
    return w && h && uint64_t(x) + w <= src.p.width && uint64_t(y) + h <= src.p.height;
  };
  if (!fits(ex, ey, ew, eh)) {
    if (fits(xoff, yoff, height, width)) {
      ew = height, eh = width;
    } else if (fits(yoff, xoff, width, height)) {
      ex = yoff, ey = xoff;
    } else if (fits(yoff, xoff, height, width)) {
      ex = yoff, ey = xoff, ew = height, eh = width;
    } else if (fits(0, 0, width, height)) {
      ex = ey = 0;
    } else if (fits(0, 0, height, width)) {
      ex = ey = 0, ew = height, eh = width;
    } else {
      ex = ey = 0, ew = src.p.width, eh = src.p.height;
    }
  }
  if (first_log < 4) {
    logf("AppleJPEG encode #%zu: region retry/fallback %u,%u %ux%u (raw %u,%u %ux%u) in %ux%u",
         first_log, ex, ey, ew, eh, xoff, yoff, width, height, unsigned(src.p.width),
         unsigned(src.p.height));
  }

  jpeg::Surface surf{};
  surf.pixel_format = src.p.pixel_format;
  surf.width = src.p.width;
  surf.height = src.p.height;
  for (int i = 0; i < 3; ++i) {
    uint64_t stride = 0;
    surf.plane[i] = src.plane(i, &stride);
    surf.stride[i] = stride;
  }
  if (!surf.plane[0]) return kIOReturnBadArgument;
  if (src.p.plane_count < 2 && src.p.pixel_format != 0x20 &&
      src.p.pixel_format != 0x42475241 && src.p.pixel_format != 0x52474241 &&
      src.p.pixel_format != 0x41524742 && src.p.pixel_format != 0x4c303038) {
    return kIOReturnBadArgument;
  }

  uint16_t qy[64], qc[64];
  std::memcpy(qy, in.data() + 0x5c, sizeof qy);
  std::memcpy(qc, in.data() + 0xdc, sizeof qc);
  jpeg::EncodeOptions opt{};
  opt.x = ex;
  opt.y = ey;
  opt.width = ew;
  opt.height = eh;
  opt.subsampling = subsampling <= 4 ? static_cast<uint8_t>(subsampling) : uint8_t{3};
  opt.luma_quant = qy;
  opt.chroma_quant = qc;

  size_t cap = 0;
  uint8_t* dest = dst.dest(&cap);
  if (!dest || !cap) {
    ILOG(kMissing, "AppleJPEG encode: destination surface %u has no room", dst_id);
    return kIOReturnBadArgument;
  }
  iosurface::cpu_reads(src_id);
  iosurface::cpu_writes(dst_id);
  const uint64_t t0 = now_us();
  const size_t n = jpeg::encode_jpeg(surf, opt, dest, cap);
  if (first_log < 4) {
    logf("AppleJPEG encode #%zu: wrote %zu bytes of %zu (sub %u q0 %u/%u qc0 %u/%u) in %llu us",
         first_log, n, cap, subsampling, qy[0], qy[1], qc[0], qc[1],
         static_cast<unsigned long long>(now_us() - t0));
  }
  if (!n) return kIOReturnJPEGNoSpace;
  if (out.size() < 0x10 + 4) return kIOReturnBadArgument;
  const uint32_t size32 = static_cast<uint32_t>(n);
  std::memcpy(out.data() + 0x10, &size32, 4);
  return kIOReturnSuccess;
}

int32_t decode(const std::string& in, std::vector<uint8_t>& out) {
  static std::atomic<int> logged{0};
  const size_t first_log = logged.fetch_add(1);
  const uint32_t src_id = u32(in, 0x00);
  const uint32_t src_size = u32(in, 0x04);
  const uint32_t dst_id = u32(in, 0x08);
  const uint32_t dst_size = u32(in, 0x0c);
  const uint32_t width = u32(in, 0x14);
  const uint32_t height = u32(in, 0x18);
  const uint32_t flags = u32(in, 0x20);
  const uint32_t xoff = u32(in, 0x24);
  const uint32_t yoff = u32(in, 0x28);
  const uint32_t sub = u32(in, 0x2c);
  const uint32_t codec = u32(in, 0x48);
  const uint32_t outw = u32(in, 0x4c);
  const uint32_t outh = u32(in, 0x50);

  HeldSurface src, dst;
  if (!src.take(src_id) || !dst.take(dst_id)) {
    ILOG(kMissing, "AppleJPEG decode: surface %u/%u not found", src_id, dst_id);
    return kIOReturnBadArgument;
  }
  const uint64_t src_off = src.p.plane_count ? src.p.planes[0].offset : src.p.offset;
  const uint64_t src_avail = src.p.alloc_size > src_off ? src.p.alloc_size - src_off : 0;
  size_t len = src_size && src_size <= src_avail ? src_size : static_cast<size_t>(src_avail);
  char sf[5], df[5], cf[5];
  if (first_log < 4) {
    logf("AppleJPEG decode #%zu: src %u %s %ux%u planes %u size %llu (len %zu) | dst %u %s %ux%u "
         "planes %u bpr %llu size %llu | in: size %u/%u wh %ux%u xy %u,%u sub %u flags %#x "
         "codec %#x %s outwh %ux%u",
         first_log, src_id, fmt_code(src.p.pixel_format, sf), unsigned(src.p.width),
         unsigned(src.p.height), unsigned(src.p.plane_count),
         (unsigned long long)src.p.alloc_size, len, dst_id,
         fmt_code(dst.p.pixel_format, df), unsigned(dst.p.width), unsigned(dst.p.height),
         unsigned(dst.p.plane_count), (unsigned long long)dst.p.bytes_per_row,
         (unsigned long long)dst.p.alloc_size, src_size, dst_size, width, height, xoff, yoff,
         sub, flags, codec, fmt_code(codec, cf), outw, outh);
  }
  if (!len) return kIOReturnBadArgument;

  // Destination geometry from the surface, or from the request when the surface reports none.
  jpeg::SurfaceOut surf{};
  surf.pixel_format = dst.p.pixel_format;
  surf.width = dst.p.width ? dst.p.width : outw;
  surf.height = dst.p.height ? dst.p.height : outh;
  for (int i = 0; i < 3; ++i) {
    if (i < 4 && i < static_cast<int>(dst.p.plane_count)) {
      surf.plane[i] = dst.base + dst.p.planes[i].offset;
      surf.stride[i] = dst.p.planes[i].bytes_per_row;
    } else if (i == 0 && dst.p.plane_count == 0) {
      surf.plane[0] = dst.base + dst.p.offset;
      surf.stride[0] = dst.p.bytes_per_row;
    }
  }
  if (!surf.plane[0]) {
    ILOG(kMissing, "AppleJPEG decode: destination surface %u has no plane", dst_id);
    return kIOReturnBadArgument;
  }
  iosurface::Props checked = dst.p;
  if (!checked.width) checked.width = surf.width;
  if (!checked.height) checked.height = surf.height;
  if (!jpegSurfaceLayout(checked)) {
    ILOG(kMissing, "AppleJPEG decode: destination surface %u has an incompatible plane layout", dst_id);
    return kIOReturnBadArgument;
  }
  iosurface::cpu_reads(src_id);
  iosurface::cpu_writes(dst_id);
  const uint64_t t0 = now_us();
  uint32_t jw = 0, jh = 0;
  const bool ok = jpeg::decode_jpeg(src.base + src_off, len, surf, &jw, &jh);
  if (first_log < 4) {
    logf("AppleJPEG decode #%zu: %s (%ux%u) in %llu us", first_log,
         ok ? "done" : "unsupported/failed", jw, jh, static_cast<unsigned long long>(now_us() - t0));
  }
  if (!ok) {
    ILOG(kMissing, "AppleJPEG decode: failed for %u -> %u (%s)", src_id, dst_id,
         fmt_code(dst.p.pixel_format, df));
    // CMPhoto's JPEGDecompressSurface falls back to its software decoder when hardware
    // decode fails.
    return kIOReturnUnsupported;
  }
  // The driver reports the decoded image dimensions in the output structure; CMPhoto's
  // JPEGDecompressSurface copies +0x14/+0x18 from it to its width/height outputs.
  const uint32_t ow32 = jw, oh32 = jh;
  if (out.size() >= 0x1c) {
    std::memcpy(out.data() + 0x14, &ow32, 4);
    std::memcpy(out.data() + 0x18, &oh32, 4);
  }
  return kIOReturnSuccess;
}

}  // namespace

bool available() {
  return std::strcmp(g_exe_path, "/usr/libexec/cameracaptured") == 0;
}

int32_t method(uint32_t selector, const std::string& in, std::vector<uint8_t>& out) {
  if (out.size() < kStructSize) return kIOReturnBadArgument;
  if (in.size() < kStructSize) {
    ILOG(kMissing, "AppleJPEG selector %u: input %zu bytes, want %zu", selector, in.size(), kStructSize);
    return kIOReturnBadArgument;
  }
  std::fill(out.begin(), out.begin() + kStructSize, 0);
  switch (selector) {
    case 6:
      return encode(in, out);
    case 7:
      return decode(in, out);
    default:
      ILOG(kMissing, "AppleJPEG selector %u: unsupported", selector);
      return kIOReturnUnsupported;
  }
}

}  // namespace idroid::applejpeg
