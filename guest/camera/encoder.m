// SPDX-License-Identifier: GPL-3.0-or-later
#import <CoreFoundation/CoreFoundation.h>
#import <Foundation/Foundation.h>
#import <VideoToolbox/VideoToolbox.h>
#include <arpa/inet.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <stdatomic.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/uio.h>
#include <unistd.h>

#include "base.h"

// VideoToolbox's local encoder interface, observed with a registered encoder
// and VTCompressionSession on iPhone14,7 (24B156). Only cameracaptured loads this ISP.
static const void *(*encoderClass)(void);
static OSStatus (*setAttributes)(void *, CFDictionaryRef);
static OSStatus (*emit)(void *, void *, OSStatus, VTEncodeInfoFlags, CMSampleBufferRef);

static atomic_uint configuring;

bool cameraEncoderStarting(void) {
  return atomic_load_explicit(&configuring, memory_order_relaxed) != 0;
}

struct Encoder {
  int socket;
  int width, height;
  // Compression properties VideoToolbox sets on the encoder object before the first frame.
  double expectedFps;
  double averageBitRate;
  double keyFrameFrames;
  double keyFrameSeconds;
  bool allowFrameReordering;
  char profileLevel[64];
  char entropyMode[32];
  char colorPrimaries[64];
  char transferFunction[64];
  char ycbcrMatrix[64];
  void *session;
  CMVideoFormatDescriptionRef format;
  uint8_t configuredHeader[16 * 4]; /* the admitted or current MediaCodec configuration */
  bool propertiesChecked;
  bool sourceStarted; /* once a source frame is submitted, the socket/format stay fixed */
  uint8_t *pixels;
  dispatch_queue_t queue;
  dispatch_semaphore_t slots;
  atomic_int failure;
};

static bool transfer(int fd, void *bytes, size_t count, bool sendFrame) {
  uint8_t *p = bytes;
  while (count) {
    // ikernel suppresses SIGPIPE on send when the Android codec disconnects.
    ssize_t n = sendFrame ? send(fd, p, count, 0) : read(fd, p, count);
    if (n < 0 && errno == EINTR) continue;
    if (n <= 0) return false;
    p += n;
    count -= n;
  }
  return true;
}

// Replies carry no frame identifiers. After a partial transfer the next reply
// can no longer be paired with a source timestamp.
static OSStatus failSession(struct Encoder *e, OSStatus status) {
  int first = 0;
  if (!atomic_compare_exchange_strong(&e->failure, &first, status)) return first;
  shutdown(e->socket, SHUT_RDWR);
  return status;
}

static int invalidate(CFTypeRef object) {
  struct Encoder *e = CMBaseObjectGetDerivedStorage(object);
  if (e->queue) dispatch_sync(e->queue, ^{});
  if (e->socket >= 0) close(e->socket);
  e->socket = -1;
  return 0;
}

static void finalize(CFTypeRef object) {
  struct Encoder *e = CMBaseObjectGetDerivedStorage(object);
  invalidate(object);
  if (e->format) CFRelease(e->format);
  if (e->slots) dispatch_release(e->slots);
  if (e->queue) dispatch_release(e->queue);
  free(e->pixels);
}

static bool numberValue(CFTypeRef value, double *out) {
  if (!value) return false;
  CFTypeID type = CFGetTypeID(value);
  if (type == CFNumberGetTypeID())
    return CFNumberGetValue((CFNumberRef)value, kCFNumberDoubleType, out);
  if (type == CFBooleanGetTypeID()) {
    *out = CFBooleanGetValue((CFBooleanRef)value) ? 1.0 : 0.0;
    return true;
  }
  return false;
}

static void copyString(CFTypeRef value, char *out, size_t capacity) {
  if (!capacity) return;
  out[0] = 0;
  if (!value || CFGetTypeID(value) != CFStringGetTypeID()) return;
  if (!CFStringGetCString((CFStringRef)value, out, (CFIndex)capacity, kCFStringEncodingUTF8))
    out[0] = 0;
}

// VideoToolbox sets the compression properties on the encoder object (through CMBaseObject)
// before the first encoded frame. Keep what describes the encoding here; mode 8's handshake
// carries it to Android so MediaCodec does not assume 30 fps, a fixed bitrate, or BT.601.
static int setProperty(CFTypeRef object, CFStringRef key, CFTypeRef value) {
  struct Encoder *e = CMBaseObjectGetDerivedStorage(object);
  if (!e || !key || !value) return 0;
  // Only VideoToolbox's pre-first-frame properties may trigger reconfiguration. A later
  // runtime change must not replace the socket/format while earlier replies are outstanding.
  if (!e->sourceStarted) e->propertiesChecked = false;
  double number = 0;
  if (CFEqual(key, CFSTR("ExpectedFrameRate")) && numberValue(value, &number))
    e->expectedFps = number;
  else if (CFEqual(key, CFSTR("AverageBitRate")) && numberValue(value, &number))
    e->averageBitRate = number;
  else if (CFEqual(key, CFSTR("MaxKeyFrameInterval")) && numberValue(value, &number))
    e->keyFrameFrames = number;
  else if (CFEqual(key, CFSTR("MaxKeyFrameIntervalDuration")) && numberValue(value, &number))
    e->keyFrameSeconds = number;
  else if (CFEqual(key, CFSTR("AllowFrameReordering")) && numberValue(value, &number))
    e->allowFrameReordering = number != 0;
  else if (CFEqual(key, CFSTR("ProfileLevel")))
    copyString(value, e->profileLevel, sizeof e->profileLevel);
  else if (CFEqual(key, CFSTR("H264EntropyMode")))
    copyString(value, e->entropyMode, sizeof e->entropyMode);
  else if (CFEqual(key, CFSTR("ColorPrimaries")))
    copyString(value, e->colorPrimaries, sizeof e->colorPrimaries);
  else if (CFEqual(key, CFSTR("TransferFunction")))
    copyString(value, e->transferFunction, sizeof e->transferFunction);
  else if (CFEqual(key, CFSTR("YCbCrMatrix")))
    copyString(value, e->ycbcrMatrix, sizeof e->ycbcrMatrix);
  return 0;
}

// Mode 8 handshake enums shared with app VideoEncoderLink.
static uint32_t profileCode(const char *name) {
  if (!name || !*name) return 0;
  if (strstr(name, "ConstrainedBaseline")) return 4;
  if (strstr(name, "ConstrainedHigh")) return 5;
  if (strstr(name, "Baseline")) return 1;
  if (strstr(name, "Main")) return 2;
  if (strstr(name, "High")) return 3;
  return 0;
}

static uint32_t entropyCode(const char *name) {
  if (!name || !*name) return 0;
  if (strstr(name, "CABAC")) return 2;
  if (strstr(name, "CAVLC")) return 1;
  return 0;
}

static uint32_t primariesCode(const char *name) {
  if (!name || !*name) return 0;
  if (strstr(name, "709")) return 1;
  if (strstr(name, "601")) return 3;
  if (strstr(name, "EBU_3213")) return 2;
  if (strstr(name, "2020")) return 4;
  if (strstr(name, "P3")) return 5;
  return 0;
}

static uint32_t transferCode(const char *name) {
  if (!name || !*name) return 0;
  if (strstr(name, "709") || strstr(name, "240M") || strstr(name, "170M")) return 1;
  if (strstr(name, "sRGB")) return 2;
  if (strstr(name, "Linear")) return 3;
  if (strstr(name, "2084") || strstr(name, "PQ")) return 4;
  if (strstr(name, "HLG")) return 5;
  return 0;
}

static uint32_t matrixCode(const char *name) {
  if (!name || !*name) return 0;
  if (strstr(name, "709")) return 1;
  if (strstr(name, "601_625")) return 2;
  if (strstr(name, "601_4") || strstr(name, "170M") || strstr(name, "601")) return 3;
  if (strstr(name, "2020")) return 4;
  if (strstr(name, "240M")) return 5;
  return 0;
}

static void put32(uint8_t *p, uint32_t value) {
  p[0] = (uint8_t)(value >> 24);
  p[1] = (uint8_t)(value >> 16);
  p[2] = (uint8_t)(value >> 8);
  p[3] = (uint8_t)value;
}

static void buildHeader(const struct Encoder *e, uint8_t *header, uint32_t flags) {
  uint32_t fps = 30;
  if (e->expectedFps >= 1 && e->expectedFps <= 240) fps = (uint32_t)(e->expectedFps + 0.5);
  if (fps < 1) fps = 1;
  uint32_t bitrate = 0;
  if (e->averageBitRate > 0) {
    double rounded = e->averageBitRate + 0.5;
    bitrate = rounded > UINT32_MAX ? UINT32_MAX : (uint32_t)rounded;
  }
  // IENC v2 carries the tighter positive keyframe limit in whole milliseconds. The frame
  // count limit is converted through the actual fps and combined with any duration limit;
  // rounding no longer turns 30 frames at 60 fps into a looser one-second interval.
  double keyInterval = 0;
  if (e->keyFrameSeconds > 0) keyInterval = e->keyFrameSeconds;
  if (e->keyFrameFrames > 0) {
    double byFrames = e->keyFrameFrames / fps;
    if (keyInterval <= 0 || byFrames < keyInterval) keyInterval = byFrames;
  }
  uint32_t keyMs = 1000;
  if (keyInterval > 0) {
    double ms = keyInterval * 1000;
    keyMs = ms <= 1 ? 1 : ms >= 10000 ? 10000 : (uint32_t)(ms + 0.5);
  }
  uint32_t fields[16] = {
    0x49454e43u,  // "IENC" handshake magic
    2,            // protocol version: keyIntervalMs, not whole seconds
    (uint32_t)e->width,
    (uint32_t)e->height,
    fps,
    bitrate,
    keyMs,
    1,            // codec: H.264/AVC (the only encoder this plugin registers)
    profileCode(e->profileLevel),
    0,            // level: 0 = let the encoder choose
    entropyCode(e->entropyMode),
    primariesCode(e->colorPrimaries),
    transferCode(e->transferFunction),
    matrixCode(e->ycbcrMatrix),
    0,            // color range: limited (video range pixel buffers)
    (e->allowFrameReordering ? 1u : 0u) | flags,
  };
  for (size_t i = 0; i < sizeof fields / sizeof fields[0]; ++i) put32(header + i * 4, fields[i]);
}

static int openEncoder(void) {
  int fd = open("/dev/idroid-camera-encoder", O_RDWR | O_CLOEXEC);
  if (fd < 0) return -1;
  // A UHD codec session can take seconds to start under load before its first SPS/PPS.
  struct timeval timeout = {10, 0};
  int one = 1;
  setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &one, sizeof(one));
  setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout));
  setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout));
  return fd;
}

static bool configure(struct Encoder *e) {
  int fd = openEncoder();
  if (fd < 0) return false;
  uint8_t header[16 * 4];
  buildHeader(e, header, 0);
  uint32_t words[2] = {0, 0};
  if (!transfer(fd, header, sizeof header, true) || !transfer(fd, words, sizeof words, false))
    goto fail;
  size_t sizes[] = {ntohl(words[0]), ntohl(words[1])};
  if (!sizes[0] || !sizes[1] || sizes[0] > UINT16_MAX || sizes[1] > UINT16_MAX) goto fail;
  NSMutableData *config = [NSMutableData dataWithLength:sizes[0] + sizes[1]];
  if (!transfer(fd, config.mutableBytes, config.length, false)) goto fail;
  const uint8_t *params[] = {config.bytes, (const uint8_t *)config.bytes + sizes[0]};
  if (CMVideoFormatDescriptionCreateFromH264ParameterSets(NULL, 2, params, sizes, 4, &e->format) != 0) goto fail;
  e->socket = fd;
  buildHeader(e, e->configuredHeader, 0);
  return true;
fail:
  close(fd);
  return false;
}

// start performs a real admission test with the properties known so far: Android must
// configure and start a codec, encode a black frame without lookahead, and return SPS/PPS.
// VideoToolbox can therefore still select its software encoder when no hardware codec works.
// It sets the final compression properties after start returns; encode reconfigures for those.
static int start(CFTypeRef object, void *session, CMVideoDimensions size) {
  struct Encoder *e = CMBaseObjectGetDerivedStorage(object);
  e->width = size.width;
  e->height = size.height;
  e->session = session;
  atomic_fetch_add_explicit(&configuring, 1, memory_order_relaxed);
  bool ready = configure(e);
  atomic_fetch_sub_explicit(&configuring, 1, memory_order_relaxed);
  if (!ready) return kVTVideoEncoderNotAvailableNowErr;
  e->pixels = malloc(1 + (size_t)e->width * e->height * 3 / 2);
  if (!e->pixels) return kVTAllocationFailedErr;
  e->queue = dispatch_queue_create("dev.idroid.camera.avc", DISPATCH_QUEUE_SERIAL);
  // Accept a full capture pool while the first encoded replies are pending.
  e->slots = dispatch_semaphore_create(6);
  NSDictionary *attributes = @{
    (id)kCVPixelBufferPixelFormatTypeKey : @(kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange),
    (id)kCVPixelBufferWidthKey : @(size.width),
    (id)kCVPixelBufferHeightKey : @(size.height),
    (id)kCVPixelBufferIOSurfacePropertiesKey : @{}
  };
  return setAttributes(session, (CFDictionaryRef)attributes);
}

static bool sendIov(int fd, struct iovec *iov, int count) {
  int index = 0;
  while (index < count) {
    while (index < count && iov[index].iov_len == 0) ++index;
    if (index == count) return true;
    struct msghdr msg = {0};
    msg.msg_iov = iov + index;
    msg.msg_iovlen = count - index;
    ssize_t n = sendmsg(fd, &msg, 0);
    if (n < 0) {
      if (errno == EINTR) continue;
      return false;
    }
    if (n == 0) return false;
    size_t sent = (size_t)n;
    while (sent > 0 && index < count) {
      if (sent >= iov[index].iov_len) {
        sent -= iov[index].iov_len;
        iov[index].iov_len = 0;
        ++index;
      } else {
        iov[index].iov_base = (uint8_t *)iov[index].iov_base + sent;
        iov[index].iov_len -= sent;
        sent = 0;
      }
    }
  }
  return true;
}

static bool sendPixel(struct Encoder *e, CVPixelBufferRef pixel, bool sync) {
  if (CVPixelBufferGetPixelFormatType(pixel) != kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange ||
      CVPixelBufferGetWidth(pixel) != e->width || CVPixelBufferGetHeight(pixel) != e->height ||
      CVPixelBufferLockBaseAddress(pixel, kCVPixelBufferLock_ReadOnly)) return false;
  const uint8_t *plane[2] = {CVPixelBufferGetBaseAddressOfPlane(pixel, 0),
                             CVPixelBufferGetBaseAddressOfPlane(pixel, 1)};
  size_t stride[2] = {CVPixelBufferGetBytesPerRowOfPlane(pixel, 0),
                      CVPixelBufferGetBytesPerRowOfPlane(pixel, 1)};
  size_t rows[2] = {CVPixelBufferGetHeightOfPlane(pixel, 0),
                    CVPixelBufferGetHeightOfPlane(pixel, 1)};
  e->pixels[0] = sync;
  bool ok;
  if (stride[0] == (size_t)e->width && stride[1] == (size_t)e->width &&
      rows[0] == (size_t)e->height && rows[1] == (size_t)(e->height / 2)) {
    // The planes are tight rows and the byte stream is flag, Y, UV: send them as they are.
    struct iovec iov[3] = {
      {e->pixels, 1},
      {(void *)plane[0], (size_t)e->width * e->height},
      {(void *)plane[1], (size_t)e->width * (e->height / 2)},
    };
    ok = sendIov(e->socket, iov, 3);
  } else {
    uint8_t *p = e->pixels + 1;
    for (int i = 0; i < 2; ++i) {
      for (size_t y = 0; y < rows[i]; ++y) {
        memcpy(p, plane[i] + y * stride[i], e->width);
        p += e->width;
      }
    }
    ok = transfer(e->socket, e->pixels, p - e->pixels, true);
  }
  CVPixelBufferUnlockBaseAddress(pixel, kCVPixelBufferLock_ReadOnly);
  return ok;
}

// Annex B can mix three- and four-byte start codes. MOV samples use four-byte lengths.
static size_t nextNAL(const uint8_t *p, size_t pos, size_t end) {
  while (pos + 3 <= end) {
    if (!p[pos] && !p[pos + 1] && (p[pos + 2] == 1 ||
        (!p[pos + 2] && pos + 3 < end && p[pos + 3] == 1))) return pos;
    ++pos;
  }
  return end;
}

static CMBlockBufferRef accessUnit(const uint8_t *p, size_t size) {
  CMBlockBufferRef block = NULL;
  if (CMBlockBufferCreateEmpty(NULL, 1, 0, &block)) return NULL;
  size_t offset = 0;
  while (offset < size) {
    if (nextNAL(p, offset, size) != offset) goto fail;
    size_t begin = offset + (p[offset + 2] == 1 ? 3 : 4);
    offset = nextNAL(p, begin, size);
    if (offset <= begin) goto fail;
    size_t count = offset - begin;
    uint32_t length = htonl(count);
    size_t at = CMBlockBufferGetDataLength(block);
    if (CMBlockBufferAppendMemoryBlock(block, NULL, count + 4, NULL, NULL, 0, count + 4, 0) ||
        CMBlockBufferReplaceDataBytes(&length, block, at, 4) ||
        CMBlockBufferReplaceDataBytes(p + begin, block, at + 4, count)) goto fail;
  }
  return block;
fail:
  CFRelease(block);
  return NULL;
}

static OSStatus receiveSample(struct Encoder *e, CMTime pts, CMTime duration,
                         CMSampleBufferRef *out) {
  uint32_t word;
  if (!transfer(e->socket, &word, sizeof(word), false))
    return kVTVideoEncoderMalfunctionErr;
  int32_t length = ntohl(word);
  size_t size = llabs(length);
  if (!size || size > 4 * 1024 * 1024) return kVTVideoEncoderMalfunctionErr;
  NSMutableData *bytes = [NSMutableData dataWithLength:size];
  if (!transfer(e->socket, bytes.mutableBytes, size, false)) return kVTVideoEncoderMalfunctionErr;
  CMBlockBufferRef block = accessUnit(bytes.bytes, size);
  if (!block) return kVTVideoEncoderMalfunctionErr;
  size_t count = CMBlockBufferGetDataLength(block);
  CMSampleTimingInfo timing = {duration, pts, kCMTimeInvalid};
  CMSampleBufferRef sample = NULL;
  OSStatus status = CMSampleBufferCreateReady(NULL, block, e->format, 1, 1, &timing, 1, &count, &sample);
  CFRelease(block);
  if (status) return status;
  if (length < 0) {
    CFArrayRef attachments = CMSampleBufferGetSampleAttachmentsArray(sample, true);
    CFDictionarySetValue((CFMutableDictionaryRef)CFArrayGetValueAtIndex(attachments, 0),
                         kCMSampleAttachmentKey_NotSync, kCFBooleanTrue);
  }
  *out = sample;
  return 0;
}

static void defaultCompressionProperties(struct Encoder *e) {
  e->expectedFps = 0;
  e->averageBitRate = 0;
  e->keyFrameFrames = 0;
  e->keyFrameSeconds = 0;
  e->allowFrameReordering = false;
  e->profileLevel[0] = 0;
  e->entropyMode[0] = 0;
  e->colorPrimaries[0] = 0;
  e->transferFunction[0] = 0;
  e->ycbcrMatrix[0] = 0;
}

static void adoptConfiguration(struct Encoder *e, struct Encoder *candidate) {
  e->socket = candidate->socket;
  e->format = candidate->format;
  memcpy(e->configuredHeader, candidate->configuredHeader, sizeof e->configuredHeader);
}

// Close for replacement, not for finalization. Android answers EOF only after record()'s
// writer has joined and MediaCodec has been released. Drain any pending replies until that
// EOF (bounded), so a phone with one hardware codec does not open its replacement too early.
static void closeAdmittedEncoder(struct Encoder *e) {
  shutdown(e->socket, SHUT_WR);
  struct timeval timeout = {3, 0};
  setsockopt(e->socket, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout));
  uint8_t drain[8192];
  for (;;) {
    ssize_t n = recv(e->socket, drain, sizeof drain, 0);
    if (n > 0) continue;
    if (n < 0 && errno == EINTR) continue;
    break;
  }
  close(e->socket);
  e->socket = -1;
}

// VideoToolbox publishes the final compression properties only after start admitted the
// default configuration. Reconfigure before the first source frame when they differ. Only one
// Android codec is open at a time; if the final configuration fails, reopen the configuration
// that already passed the black-frame admission test rather than failing the recording.
static bool configureFinalProperties(struct Encoder *e) {
  if (e->sourceStarted) return true;  // one codec and format for the recording's lifetime
  uint8_t wanted[16 * 4];
  buildHeader(e, wanted, 0);
  if (!memcmp(wanted, e->configuredHeader, sizeof wanted)) return true;

  closeAdmittedEncoder(e);
  CFRelease(e->format);
  e->format = NULL;

  struct Encoder candidate = *e;
  candidate.socket = -1;
  candidate.format = NULL;
  if (configure(&candidate)) {
    adoptConfiguration(e, &candidate);
    return true;
  }

  fprintf(stderr, "camera encoder: final properties rejected; restoring admitted defaults\n");
  candidate = *e;
  candidate.socket = -1;
  candidate.format = NULL;
  defaultCompressionProperties(&candidate);
  if (!configure(&candidate)) return false;
  adoptConfiguration(e, &candidate);
  defaultCompressionProperties(e);
  return true;
}

static int encode(CFTypeRef object, void *source, CVPixelBufferRef pixel, CMTime pts, CMTime duration,
                  CFDictionaryRef options, VTEncodeInfoFlags *flags) {
  struct Encoder *e = CMBaseObjectGetDerivedStorage(object);
  if (!e->propertiesChecked) {
    atomic_fetch_add_explicit(&configuring, 1, memory_order_relaxed);
    bool ready = e->format && configureFinalProperties(e);
    atomic_fetch_sub_explicit(&configuring, 1, memory_order_relaxed);
    if (!ready) return kVTVideoEncoderMalfunctionErr;
    e->propertiesChecked = true;
  }
  e->sourceStarted = true;
  bool sync = [((NSDictionary *)options)[(id)kVTEncodeFrameOptionKey_ForceKeyFrame] boolValue];
  // Don't stall upstream processing on a codec round trip. Bound the number
  // of outstanding replies and preserve submission order through flush.
  dispatch_semaphore_wait(e->slots, DISPATCH_TIME_FOREVER);
  OSStatus failure = atomic_load(&e->failure);
  if (!failure && !sendPixel(e, pixel, sync))
    failure = failSession(e, kVTVideoEncoderMalfunctionErr);
  if (failure) {
    dispatch_semaphore_signal(e->slots);
    return failure;
  }
  if (flags) *flags = kVTEncodeInfo_Asynchronous;
  dispatch_async(e->queue, ^{
    @autoreleasepool {
      CMSampleBufferRef sample = NULL;
      OSStatus status = atomic_load(&e->failure);
      if (!status) {
        status = receiveSample(e, pts, duration, &sample);
        if (status) status = failSession(e, status);
      }
      emit(e->session, source, status, kVTEncodeInfo_Asynchronous, sample);
      if (sample) CFRelease(sample);
      dispatch_semaphore_signal(e->slots);
    }
  });
  return 0;
}

static int complete(CFTypeRef object, CMTime until) {
  struct Encoder *e = CMBaseObjectGetDerivedStorage(object);
  dispatch_sync(e->queue, ^{});
  return atomic_load(&e->failure);
}

static int copySupportedPropertyDictionary(CFTypeRef self, CFTypeRef *out) {
  (void)self;
  if (!out) return -12780;
  static CFTypeRef supported;
  static dispatch_once_t once;
  dispatch_once(&once, ^{
    NSDictionary *empty = @{};
    supported = CFRetain((CFTypeRef) @{
      @"CompressionSessionOptions": empty,
      @"ExpectedFrameRate": empty,
      @"AverageBitRate": empty,
      @"MaxKeyFrameInterval": empty,
      @"MaxKeyFrameIntervalDuration": empty,
      @"AllowFrameReordering": empty,
      @"ProfileLevel": empty,
      @"H264EntropyMode": empty,
      @"ColorPrimaries": empty,
      @"TransferFunction": empty,
      @"YCbCrMatrix": empty,
      @"RealTime": empty,
    });
  });
  *out = CFRetain(supported);
  return 0;
}

static int create(OSType type, CFAllocatorRef allocator, CFTypeRef *out) {
  static const struct Base base = {.version = 1, .storage = sizeof(struct Encoder),
                                  .invalidate = invalidate, .finalize = finalize,
                                  .set = setProperty};
  static const struct {
    uintptr_t version;
    typeof(start) *begin;
    typeof(encode) *frame;
    typeof(complete) *finish;
    void *copy_supported;
    void *reserved[17];
  } methods = {2, start, encode, complete, (void *)copySupportedPropertyDictionary, {0}};
  static const struct Table table = {NULL, &base, &methods};
  int rc = CMDerivedObjectCreate(allocator, &table, encoderClass(), out);
  if (!rc) {
    struct Encoder *e = CMBaseObjectGetDerivedStorage(*out);
    e->socket = -1;
    atomic_init(&e->failure, 0);
  }
  return rc;
}

__attribute__((constructor)) static void registerEncoder(void) {
  OSStatus (*reg)(OSType, CFDictionaryRef, typeof(create) *) = dlsym(RTLD_DEFAULT, "VTRegisterVideoEncoderWithInfo");
  encoderClass = dlsym(RTLD_DEFAULT, "VTVideoEncoderGetClassID");
  setAttributes = dlsym(RTLD_DEFAULT, "VTEncoderSessionSetPixelBufferAttributes");
  emit = dlsym(RTLD_DEFAULT, "VTEncoderSessionEmitEncodedFrame");
  if (!reg || !encoderClass || !setAttributes || !emit) return;
  @autoreleasepool {
    NSDictionary *info = @{@"VTRating": @500, @"VTIsHardwareAccelerated": @YES};
    reg(kCMVideoCodecType_H264, (CFDictionaryRef)info, create);
  }
}
