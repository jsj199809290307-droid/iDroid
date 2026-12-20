// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <arm_neon.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

// A mild sharpening for frames Android's camera hands over with its own edge enhancement
// switched off. Above 30 fps the HALs seen so far denoise a single frame only, and their edge
// enhancement then turns its noise into bright rims; switched off, the frame is clean but soft.
// This is out = in + amount * (4 in - up - down - left - right) on the luma plane, the amount
// in 256ths and rounded to the nearest level: the Laplacian is four times the pixel's distance
// from its neighbours' mean, so 48 is an unsharp mask of 0.19 and the picture's border is
// replicated outside the frame.
// dest must not be source: rows are read while earlier ones are written.

static inline uint8_t cameraSharpenAt(const uint8_t *source, size_t width, size_t height, size_t x, size_t y,
                                      int amount) {
  size_t xm = x > 0 ? x - 1 : 0, xp = x + 1 < width ? x + 1 : width - 1;
  size_t ym = y > 0 ? y - 1 : 0, yp = y + 1 < height ? y + 1 : height - 1;
  const uint8_t *row = source + y * width;
  int value = row[x];
  int lap = 4 * value - source[ym * width + x] - source[yp * width + x] - row[xm] - row[xp];
  int scaled = lap * amount + 128;
  // the rounding shift of the vector loop, floor((x + 128) / 256), for either sign
  value += scaled >= 0 ? scaled / 256 : -((-scaled + 255) / 256);
  return value < 0 ? 0 : value > 255 ? 255 : (uint8_t)value;
}

static inline bool cameraSharpenLuma(const uint8_t *source, uint8_t *dest, size_t width, size_t height,
                                     int amount) {
  if (width < 2 || height < 2 || amount <= 0 || amount > 256) return false;
  const int16x8_t gain = vdupq_n_s16((int16_t)amount);
  const int16x4_t gain4 = vget_low_s16(gain);
  for (size_t y = 0; y < height; y++) {
    const uint8_t *up = source + (y > 0 ? y - 1 : y) * width;
    const uint8_t *row = source + y * width;
    const uint8_t *down = source + (y + 1 < height ? y + 1 : y) * width;
    uint8_t *out = dest + y * width;
    size_t x = 1;
    // Sixteen pixels at a time; the rightmost load is row[x + 16], so x + 17 must stay inside.
    for (; x + 17 < width; x += 16) {
      uint8x16_t c = vld1q_u8(row + x), u = vld1q_u8(up + x), d = vld1q_u8(down + x);
      uint8x16_t l = vld1q_u8(row + x - 1), r = vld1q_u8(row + x + 1);
      uint8x8_t cl = vget_low_u8(c), ch = vget_high_u8(c);
      uint16x8_t sum0 = vaddl_u8(vget_low_u8(u), vget_low_u8(d));
      uint16x8_t sum1 = vaddl_u8(vget_high_u8(u), vget_high_u8(d));
      sum0 = vaddw_u8(vaddw_u8(sum0, vget_low_u8(l)), vget_low_u8(r));
      sum1 = vaddw_u8(vaddw_u8(sum1, vget_high_u8(l)), vget_high_u8(r));
      int16x8_t lap0 = vreinterpretq_s16_u16(vsubq_u16(vshlq_n_u16(vmovl_u8(cl), 2), sum0));
      int16x8_t lap1 = vreinterpretq_s16_u16(vsubq_u16(vshlq_n_u16(vmovl_u8(ch), 2), sum1));
      int32x4_t t0 = vrshrq_n_s32(vmull_s16(vget_low_s16(lap0), gain4), 8);
      int32x4_t t1 = vrshrq_n_s32(vmull_high_s16(lap0, gain), 8);
      int32x4_t t2 = vrshrq_n_s32(vmull_s16(vget_low_s16(lap1), gain4), 8);
      int32x4_t t3 = vrshrq_n_s32(vmull_high_s16(lap1, gain), 8);
      int16x8_t o0 = vaddq_s16(vreinterpretq_s16_u16(vmovl_u8(cl)), vcombine_s16(vmovn_s32(t0), vmovn_s32(t1)));
      int16x8_t o1 = vaddq_s16(vreinterpretq_s16_u16(vmovl_u8(ch)), vcombine_s16(vmovn_s32(t2), vmovn_s32(t3)));
      vst1q_u8(out + x, vcombine_u8(vqmovun_s16(o0), vqmovun_s16(o1)));
    }
    for (; x + 1 < width; x++) out[x] = cameraSharpenAt(source, width, height, x, y, amount);
    out[0] = cameraSharpenAt(source, width, height, 0, y, amount);
    out[width - 1] = cameraSharpenAt(source, width, height, width - 1, y, amount);
  }
  return true;
}
