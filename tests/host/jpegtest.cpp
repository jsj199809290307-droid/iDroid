// SPDX-License-Identifier: GPL-3.0-or-later

// Baseline JPEG codec checks, including rejection of component layouts the converter
// does not implement. Build through scripts/test-host.sh (jpegtest).
#include "../../kernel/jpeg.h"

#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <vector>

namespace {

uint32_t fourcc(const char (&s)[5]) {
  return uint32_t(uint8_t(s[0])) << 24 | uint32_t(uint8_t(s[1])) << 16 |
         uint32_t(uint8_t(s[2])) << 8 | uint8_t(s[3]);
}

size_t marker(const std::vector<uint8_t>& data, uint8_t wanted) {
  for (size_t i = 0; i + 1 < data.size(); ++i)
    if (data[i] == 0xff && data[i + 1] == wanted) return i;
  return data.size();
}

bool decode(const std::vector<uint8_t>& data) {
  uint8_t y[64] = {}, uv[32] = {};
  idroid::jpeg::SurfaceOut out{};
  out.pixel_format = fourcc("420f");
  out.width = out.height = 8;
  out.plane[0] = y;
  out.plane[1] = uv;
  out.stride[0] = out.stride[1] = 8;
  return idroid::jpeg::decode_jpeg(data.data(), data.size(), out);
}

void expect(bool got, bool wanted, const char* name) {
  if (got != wanted) {
    std::fprintf(stderr, "jpegtest: %s: got %d, want %d\n", name, got, wanted);
    std::exit(1);
  }
}

}  // namespace

int main() {
  uint8_t gray[64] = {};
  idroid::jpeg::Surface graySrc{};
  graySrc.pixel_format = fourcc("L008");
  graySrc.width = graySrc.height = 8;
  graySrc.plane[0] = gray;
  graySrc.stride[0] = 8;
  idroid::jpeg::EncodeOptions options{};
  options.width = options.height = 8;
  std::vector<uint8_t> grayJpeg(8192);
  size_t graySize = idroid::jpeg::encode_jpeg(graySrc, options, grayJpeg.data(), grayJpeg.size());
  expect(graySize != 0, true, "grayscale encode");
  grayJpeg.resize(graySize);
  expect(decode(grayJpeg), true, "grayscale decode");

  uint8_t y[64] = {}, uv[32] = {};
  idroid::jpeg::Surface colorSrc{};
  colorSrc.pixel_format = fourcc("420f");
  colorSrc.width = colorSrc.height = 8;
  colorSrc.plane[0] = y;
  colorSrc.plane[1] = uv;
  colorSrc.stride[0] = colorSrc.stride[1] = 8;
  options.subsampling = 3;
  std::vector<uint8_t> jpeg(8192);
  size_t size = idroid::jpeg::encode_jpeg(colorSrc, options, jpeg.data(), jpeg.size());
  expect(size != 0, true, "YCbCr encode");
  jpeg.resize(size);
  expect(decode(jpeg), true, "YCbCr decode");

  const size_t sof = marker(jpeg, 0xc0), sos = marker(jpeg, 0xda);
  expect(sof != jpeg.size() && sos != jpeg.size(), true, "markers");
  for (uint8_t count : {uint8_t{2}, uint8_t{4}}) {
    std::vector<uint8_t> bad = jpeg;
    bad[sof + 9] = count;  // SOF0: marker, length, precision, height, width, component count
    expect(decode(bad), false, "unsupported component count");
  }
  std::vector<uint8_t> duplicate = jpeg;
  duplicate[sos + 5] = duplicate[sos + 7];  // the first scan repeats the second component
  expect(decode(duplicate), false, "duplicate scan component");
  std::vector<uint8_t> incomplete = jpeg;
  incomplete[sos + 4] = 2;  // only two of the three frame components
  expect(decode(incomplete), false, "incomplete scan");
  std::puts("jpegtest: OK");
}
