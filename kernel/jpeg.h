// SPDX-License-Identifier: GPL-3.0-or-later

// A small baseline JPEG encoder for the emulated AppleJPEGDriver. The quantisation and
// Huffman tables are the examples of ITU-T T.81 (JPEG), Annex K; the entropy coder and
// forward DCT are written from that standard.
#pragma once

#include <cstddef>
#include <cstdint>

namespace idroid::jpeg {

struct Surface {
  uint32_t pixel_format;
  uint32_t width, height;
  const uint8_t* plane[3] = {nullptr, nullptr, nullptr};
  uint64_t stride[3] = {0, 0, 0};
};

struct EncodeOptions {
  // The visible region encoded, in source pixels: (x, y, width, height).
  uint32_t x, y, width, height;
  // 0 = 4:4:4, 1 = 4:2:2, 3 = 4:2:0, 4 = 4:1:1.
  uint8_t subsampling;
  // 64 values in zigzag order (as written to DQT). All zero selects the standard tables.
  const uint16_t* luma_quant;
  const uint16_t* chroma_quant;
};

// Whether the pixel format is one encode_jpeg() reads (8-bit YCbCr 4:2:0, 10-bit
// YCbCr 4:2:0 or 32-bit RGB).
bool can_encode(uint32_t pixel_format);

// Writes a baseline JPEG to out[0..cap), returning its size, or 0 if the surface/format
// is not supported or the output does not fit. No partial output is promised on 0.
size_t encode_jpeg(const Surface& src, const EncodeOptions& opt, uint8_t* out, size_t cap);

// A destination surface for decode_jpeg(): 8-bit YCbCr 4:2:0 (biplanar '420f'/'420v'),
// 10-bit YCbCr 4:2:0 ('xf20'/'x420'), 32-bit RGB ('BGRA'/'RGBA'/'ARGB') or L008.
struct SurfaceOut {
  uint32_t pixel_format;
  uint32_t width, height;
  uint8_t* plane[3] = {nullptr, nullptr, nullptr};
  uint64_t stride[3] = {0, 0, 0};
};

// Decodes an 8-bit baseline sequential JPEG into dst (at most dst.width x dst.height; a
// smaller surface gets the image's top-left). Returns false for unsupported formats or
// malformed data. jpeg_width/jpeg_height, when given, receive the JPEG's own dimensions.
bool decode_jpeg(const uint8_t* data, size_t size, const SurfaceOut& dst,
                 uint32_t* jpeg_width = nullptr, uint32_t* jpeg_height = nullptr);

}  // namespace idroid::jpeg
