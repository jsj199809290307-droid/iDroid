// SPDX-License-Identifier: GPL-3.0-or-later
// On macOS: clang tests/host/CameraOutputsTest.m -framework Foundation -framework CoreMedia
//   -framework CoreVideo -framework Accelerate -o /tmp/camera-outputs && /tmp/camera-outputs
#include <fcntl.h>
// Intercept only the included provider's open; the implementation below calls the real one.
#define open camera_test_open
int camera_test_open(const char *path, int flags);
#import "../../guest/camera/provider.m"
#undef open
#include <assert.h>

// Stand in for the private object factory. The pump and pixel pools are real.
static struct StreamState state;
void *CMBaseObjectGetDerivedStorage(CFTypeRef stream) { return &state; }
const void *FigCaptureDeviceGetClassID(void) { abort(); }
const void *FigCaptureStreamGetClassID(void) { abort(); }
int CMDerivedObjectCreate(CFAllocatorRef a, const void *b, const void *c, CFTypeRef *d) { abort(); }
bool cameraEncoderStarting(void) { return false; }

static pthread_mutex_t open_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t open_cv = PTHREAD_COND_INITIALIZER;
static bool block_open, open_entered, allow_open_return;
static int injected_open = -1;
static CFTypeRef conditional_stream;
static int conditional_result;

int camera_test_open(const char *path, int flags) {
  if (injected_open >= 0) {
    int fd = injected_open;
    injected_open = -1;
    return fd;
  }
  if (block_open) {
    pthread_mutex_lock(&open_lock);
    open_entered = true;
    pthread_cond_broadcast(&open_cv);
    while (!allow_open_return)
      pthread_cond_wait(&open_cv, &open_lock);
    pthread_mutex_unlock(&open_lock);
  }
  return open(path, flags);
}

static void *conditional_open(void *unused) {
  conditional_result = start_stream_at(conditional_stream, 0, true);
  return NULL;
}

static NSDictionary *configuration(int width, int height) {
  NSDictionary *attrs = @{(id)kCVPixelBufferWidthKey: @(width),
                          (id)kCVPixelBufferHeightKey: @(height),
                          (id)kCVPixelBufferPixelFormatTypeKey: @(kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange)};
  CVPixelBufferPoolRef pool = NULL;
  assert(!CVPixelBufferPoolCreate(NULL, NULL, (CFDictionaryRef)attrs, &pool));
  NSDictionary *config = @{@"BufferPool": (id)pool};
  CVPixelBufferPoolRelease(pool);
  return config;
}

static void test_dynamic_outputs(void) {
  @autoreleasepool {
    CFTypeRef stream = CFSTR("test");
    pthread_mutex_init(&state.lock, NULL);
    pthread_cond_init(&state.done, NULL);
    state.lockInit = true;
    __block int previews = 0, frames = 0, photos = 0;
    __block CMTime previewTime = kCMTimeInvalid;
    NSDictionary *previewOnly = @{@"PrimaryScaler": @YES, @"StillImage": @YES, @"Extra": @NO};
    NSDictionary *both = @{@"PrimaryScaler": @YES, @"StillImage": @YES, @"Extra": @YES};
    FrameHandler preview = ^(CVPixelBufferRef image, CMTime pts) {
      assert(CVPixelBufferGetWidth(image) == 1440);
      previewTime = pts;
      if (++previews == 1)
        set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)both);
    };
    FrameHandler data = ^(CVPixelBufferRef image, CMTime pts) {
      assert(CVPixelBufferGetWidth(image) == 640 && CVPixelBufferGetHeight(image) == 480);
      assert(CMTIME_IS_VALID(pts) && CMTimeCompare(pts, previewTime) == 0);
      assert(!CVPixelBufferLockBaseAddress(image, kCVPixelBufferLock_ReadOnly));
      assert(*(uint8_t *)CVPixelBufferGetBaseAddressOfPlane(image, 0) == 42);
      CVPixelBufferUnlockBaseAddress(image, kCVPixelBufferLock_ReadOnly);
      if (++frames == 2)
        set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)previewOnly);
    };
    FrameHandler photo = ^(CVPixelBufferRef image, CMTime pts) { photos++; };
    NSDictionary *handlers = @{@"PrimaryScaler": @{@"PixelBufferHandler": [[preview copy] autorelease]},
                               @"Extra": @{@"PixelBufferHandler": [[data copy] autorelease]},
                               @"StillImage": @{@"PixelBufferHandler": [[photo copy] autorelease]}};
    NSDictionary *configs = @{@"PrimaryScaler": configuration(1440, 1080),
                              @"Extra": configuration(640, 480), @"StillImage": configuration(16, 16)};
    set(stream, CFSTR("VideoOutputHandlers"), (CFTypeRef)handlers);
    set(stream, CFSTR("VideoOutputConfigurations"), (CFTypeRef)configs);
    set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)previewOnly);

    FILE *input = tmpfile();
    assert(input);
    struct FrameSize sizes[] = {{1440, 1080}, {16, 16}};
    assert(fwrite(sizes, sizeof sizes, 1, input) == 1);
    uint8_t *pixels = malloc(1440 * 1080 * 3 / 2);
    memset(pixels, 42, 1440 * 1080 * 3 / 2);
    for (int i = 0; i < 5; ++i) {
      uint8_t tag = i == 2;
      int64_t ts = 1000000000LL + i * 33333333LL;
      assert(fwrite(&tag, 1, 1, input) == 1);
      assert(fwrite(&ts, sizeof ts, 1, input) == 1);
      assert(fwrite(pixels, sizes[tag].width * sizes[tag].height * 3 / 2, 1, input) == 1);
    }
    free(pixels);
    rewind(input);
    state.control = dup(fileno(input)) + 1;
    state.pumping = true;
    pump(CFRetain(stream), dup(fileno(input)), state.session, CFSTR("PortTypeFront"));
    fclose(input);
    assert(previews == 4 && frames == 2 && photos == 1);
    stream_dispose(stream);
  }
}

static void test_largest_output_shape(void) {
  @autoreleasepool {
    NSDictionary *preview = @{@"BufferPool": configuration(1920, 1080)[@"BufferPool"],
                              @"StillImage": @NO};
    NSDictionary *small = @{@"BufferPool": configuration(640, 480)[@"BufferPool"],
                            @"StillImage": @NO};
    NSDictionary *uhd = @{@"BufferPool": configuration(3840, 2160)[@"BufferPool"],
                          @"StillImage": @NO};
    for (NSArray *outputs in @[@[preview, small], @[small, preview]]) {
      uint32_t w = 0, h = 0;
      output_shape(outputs, &w, &h);
      assert(w == 1920 && h == 1080);  // a small data output must not shrink the source
    }
    for (NSArray *outputs in @[@[small, uhd, preview], @[preview, small, uhd]]) {
      uint32_t w = 0, h = 0;
      output_shape(outputs, &w, &h);
      assert(w == 3840 && h == 2160);  // a small consumer must not hide a new UHD pool
    }
  }
}

static void init_stream(void);
static FILE *small_frames(bool zeroTimestamps);

static void test_larger_output_restarts(void) {
  @autoreleasepool {
    memset(&state, 0, sizeof(state));
    init_stream();
    CFTypeRef stream = CFSTR("larger-output");
    state.device = "/dev/null";  // the reopened pump reaches EOF without more source frames
    state.port = CFRetain(CFSTR("PortTypeFront"));
    __block int previews = 0, enlarged = 0;
    NSDictionary *previewOnly = @{@"PrimaryScaler": @YES, @"Extra": @NO};
    NSDictionary *both = @{@"PrimaryScaler": @YES, @"Extra": @YES};
    FrameHandler preview = ^(CVPixelBufferRef image, CMTime pts) {
      assert(CVPixelBufferGetWidth(image) == 1440 && CVPixelBufferGetHeight(image) == 1080);
      if (++previews == 1)
        set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)both);
    };
    FrameHandler data = ^(CVPixelBufferRef image, CMTime pts) {
      // An old 1440x1080 source frame must never be scaled into this new larger pool.
      enlarged++;
    };
    NSDictionary *handlers = @{@"PrimaryScaler": @{@"PixelBufferHandler": [[preview copy] autorelease]},
                               @"Extra": @{@"PixelBufferHandler": [[data copy] autorelease]}};
    NSDictionary *configs = @{@"PrimaryScaler": configuration(1440, 1080),
                              @"Extra": configuration(1920, 1080)};
    set(stream, CFSTR("VideoOutputHandlers"), (CFTypeRef)handlers);
    set(stream, CFSTR("VideoOutputConfigurations"), (CFTypeRef)configs);
    set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)previewOnly);

    FILE *input = tmpfile();
    assert(input);
    struct FrameSize sizes[] = {{1440, 1080}, {1440, 1080}};
    assert(fwrite(sizes, sizeof sizes, 1, input) == 1);
    size_t length = 1440 * 1080 * 3 / 2;
    uint8_t *pixels = malloc(length);
    memset(pixels, 42, length);
    for (int i = 0; i < 2; ++i) {
      uint8_t tag = 0;
      int64_t ts = 1000000000LL + i * 33333333LL;
      assert(fwrite(&tag, 1, 1, input) == 1);
      assert(fwrite(&ts, sizeof ts, 1, input) == 1);
      assert(fwrite(pixels, length, 1, input) == 1);
    }
    free(pixels);
    rewind(input);
    state.control = dup(fileno(input)) + 1;
    state.pumping = true;
    pump(CFRetain(stream), dup(fileno(input)), state.session, CFSTR("PortTypeFront"));
    fclose(input);
    pthread_mutex_lock(&state.lock);
    while (state.pumping)
      pthread_cond_wait(&state.done, &state.lock);
    pthread_mutex_unlock(&state.lock);
    assert(previews == 1 && enlarged == 0);
    assert(state.shapeWidth == 1920 && state.shapeHeight == 1080);
    stream_dispose(stream);
  }
}

static void test_still_delivery_during_resize(void) {
  @autoreleasepool {
    memset(&state, 0, sizeof(state));
    init_stream();
    CFTypeRef stream = CFSTR("still-during-resize");
    state.device = "still-resize-socket";
    state.port = CFRetain(CFSTR("PortTypeFront"));
    state.shapeWidth = 1440;
    state.shapeHeight = 1080;
    state.pendingStills = 2;  // one response arrives below; the other must be replayed
    __block int previews = 0, enlarged = 0, photos = 0;
    FrameHandler preview = ^(CVPixelBufferRef image, CMTime pts) {
      assert(CVPixelBufferGetWidth(image) == 1440);
      if (++previews == 1)
        set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)@{
            @"PrimaryScaler": @YES, @"Extra": @YES, @"StillImage": @YES});
    };
    FrameHandler data = ^(CVPixelBufferRef image, CMTime pts) { enlarged++; };
    FrameHandler photo = ^(CVPixelBufferRef image, CMTime pts) {
      assert(CVPixelBufferGetWidth(image) == 16 && CVPixelBufferGetHeight(image) == 16);
      photos++;
    };
    set(stream, CFSTR("VideoOutputHandlers"), (CFTypeRef)@{
        @"PrimaryScaler": @{@"PixelBufferHandler": [[preview copy] autorelease]},
        @"Extra": @{@"PixelBufferHandler": [[data copy] autorelease]},
        @"StillImage": @{@"PixelBufferHandler": [[photo copy] autorelease]}});
    set(stream, CFSTR("VideoOutputConfigurations"), (CFTypeRef)@{
        @"PrimaryScaler": configuration(1440, 1080), @"Extra": configuration(1920, 1080),
        @"StillImage": configuration(16, 16)});
    set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)@{
        @"PrimaryScaler": @YES, @"Extra": @NO, @"StillImage": @YES});

    int reopened[2];
    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, reopened));
    struct FrameSize reopenedSizes[] = {{1920, 1080}, {16, 16}};
    assert(write(reopened[1], reopenedSizes, sizeof(reopenedSizes)) == sizeof(reopenedSizes));
    assert(!shutdown(reopened[1], SHUT_WR));
    injected_open = reopened[0];

    FILE *input = tmpfile();
    assert(input);
    struct FrameSize sizes[] = {{1440, 1080}, {16, 16}};
    assert(fwrite(sizes, sizeof sizes, 1, input) == 1);
    uint8_t *pixels = malloc(1440 * 1080 * 3 / 2);
    memset(pixels, 42, 1440 * 1080 * 3 / 2);
    for (int kind = 0; kind < 2; ++kind) {
      uint8_t tag = (uint8_t)kind;
      int64_t ts = 1000000000LL + kind * 33333333LL;
      assert(fwrite(&tag, 1, 1, input) == 1);
      assert(fwrite(&ts, sizeof ts, 1, input) == 1);
      assert(fwrite(pixels, sizes[kind].width * sizes[kind].height * 3 / 2, 1, input) == 1);
    }
    free(pixels);
    rewind(input);
    state.control = dup(fileno(input)) + 1;
    state.pumping = true;
    pump(CFRetain(stream), dup(fileno(input)), state.session, CFSTR("PortTypeFront"));
    fclose(input);
    pthread_mutex_lock(&state.lock);
    while (state.pumping || state.shapeWidth != 1920)
      pthread_cond_wait(&state.done, &state.lock);
    pthread_mutex_unlock(&state.lock);
    assert(previews == 1 && enlarged == 0 && photos == 1);
    assert(state.pendingStills == 1 && state.shapeWidth == 1920);

    uint8_t handshake[15];
    assert(read_all(reopened[1], handshake, sizeof(handshake)));
    close(reopened[1]);
    uint32_t width, height;
    memcpy(&width, handshake + 6, 4);
    memcpy(&height, handshake + 10, 4);
    assert(handshake[0] == 2 && handshake[5] == 4);
    assert(width == 1920 && height == 1080);
    assert(handshake[14] == 1);  // replay the still request that had no response
    stream_dispose(stream);
  }
}

static void test_smaller_high_rate_output_restarts(bool rateFirst, bool splitSetters) {
  assert(!splitSetters || rateFirst);
  @autoreleasepool {
    memset(&state, 0, sizeof(state));
    init_stream();
    CFTypeRef stream = CFSTR("smaller-high-rate-output");
    state.device = "resize-socket";
    state.port = CFRetain(CFSTR("PortTypeFront"));
    state.shapeWidth = 3840;
    state.shapeHeight = 2160;
    __block int previews = 0;
    NSDictionary *uhdConfigs = @{@"PrimaryScaler": configuration(3840, 2160)};
    NSDictionary *hdConfigs = @{@"PrimaryScaler": configuration(1920, 1080)};
    FrameHandler preview = ^(CVPixelBufferRef image, CMTime pts) {
      assert(CVPixelBufferGetWidth(image) == 3840 && CVPixelBufferGetHeight(image) == 2160);
      if (++previews == 1) {
        // Replace UHD30 with 1080p60. Neither setter order may send 60 fps to the
        // outgoing UHD socket. In split mode the pump gets one UHD frame between setters.
        if (rateFirst) set(stream, CFSTR("MaximumFrameRate"), (CFTypeRef)@60);
        else set(stream, CFSTR("VideoOutputConfigurations"), (CFTypeRef)hdConfigs);
        if (!splitSetters) {
          if (rateFirst) set(stream, CFSTR("VideoOutputConfigurations"), (CFTypeRef)hdConfigs);
          else set(stream, CFSTR("MaximumFrameRate"), (CFTypeRef)@60);
        }
      } else if (previews == 2 && splitSetters) {
        set(stream, CFSTR("VideoOutputConfigurations"), (CFTypeRef)hdConfigs);
      }
    };
    set(stream, CFSTR("VideoOutputHandlers"), (CFTypeRef)@{
        @"PrimaryScaler": @{@"PixelBufferHandler": [[preview copy] autorelease]}});
    set(stream, CFSTR("VideoOutputConfigurations"), (CFTypeRef)uhdConfigs);
    set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)@{@"PrimaryScaler": @YES});
    set(stream, CFSTR("MaximumFrameRate"), (CFTypeRef)@30);

    int sockets[2];
    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, sockets));
    struct FrameSize reopenedSizes[] = {{1920, 1080}, {1920, 1080}};
    assert(write(sockets[1], reopenedSizes, sizeof(reopenedSizes)) == sizeof(reopenedSizes));
    assert(!shutdown(sockets[1], SHUT_WR));
    injected_open = sockets[0];

    FILE *input = tmpfile();
    assert(input);
    struct FrameSize sizes[] = {{3840, 2160}, {3840, 2160}};
    assert(fwrite(sizes, sizeof sizes, 1, input) == 1);
    size_t length = 3840 * 2160 * 3 / 2;
    uint8_t *pixels = malloc(length);
    memset(pixels, 42, length);
    int frameCount = splitSetters ? 3 : 2;
    for (int i = 0; i < frameCount; ++i) {
      uint8_t tag = 0;
      int64_t ts = 1000000000LL + i * 33333333LL;
      assert(fwrite(&tag, 1, 1, input) == 1);
      assert(fwrite(&ts, sizeof ts, 1, input) == 1);
      assert(fwrite(pixels, length, 1, input) == 1);
    }
    free(pixels);
    rewind(input);
    int outgoing[2];
    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, outgoing));
    state.control = dup(outgoing[0]) + 1;
    close(outgoing[0]);
    state.pumping = true;
    pump(CFRetain(stream), dup(fileno(input)), state.session, CFSTR("PortTypeFront"));
    fclose(input);
    pthread_mutex_lock(&state.lock);
    while (state.pumping || state.shapeWidth != 1920)
      pthread_cond_wait(&state.done, &state.lock);
    pthread_mutex_unlock(&state.lock);
    assert(previews == (splitSetters ? 2 : 1));  // no old UHD frame enters the 1080p pool
    assert(state.shapeWidth == 1920 && state.shapeHeight == 1080);

    uint8_t handshake[14];
    assert(read_all(sockets[1], handshake, sizeof(handshake)));
    close(sockets[1]);
    uint32_t fps, width, height;
    memcpy(&fps, handshake + 1, 4);
    memcpy(&width, handshake + 6, 4);
    memcpy(&height, handshake + 10, 4);
    assert(handshake[0] == 2 && fps == 60);
    assert(handshake[5] == 4 && width == 1920 && height == 1080);

    // The outgoing socket may carry final statistics, but never a UHD60 request.
    uint8_t oldMessages[64];
    size_t used = 0;
    ssize_t got;
    while ((got = read(outgoing[1], oldMessages + used, sizeof(oldMessages) - used)) > 0)
      used += got;
    close(outgoing[1]);
    for (size_t off = 0; off < used;) {
      size_t length = oldMessages[off] == 2 ? 5 : oldMessages[off] == 3 ? 13 :
                      oldMessages[off] == 4 ? 9 : 0;
      assert(length && off + length <= used);
      if (oldMessages[off] == 2) {
        uint32_t outgoingFps;
        memcpy(&outgoingFps, oldMessages + off + 1, 4);
        assert(outgoingFps != 60);
      }
      off += length;
    }
    stream_dispose(stream);
  }
}

static void test_larger_output_before_first_frame(void) {
  @autoreleasepool {
    memset(&state, 0, sizeof(state));
    init_stream();
    CFTypeRef stream = CFSTR("larger-before-first-frame");
    state.device = "/dev/null";
    state.port = CFRetain(CFSTR("PortTypeFront"));
    __block int previews = 0, enlarged = 0;
    FrameHandler preview = ^(CVPixelBufferRef image, CMTime pts) { previews++; };
    FrameHandler data = ^(CVPixelBufferRef image, CMTime pts) { enlarged++; };
    set(stream, CFSTR("VideoOutputHandlers"), (CFTypeRef)@{
        @"PrimaryScaler": @{@"PixelBufferHandler": [[preview copy] autorelease]},
        @"Extra": @{@"PixelBufferHandler": [[data copy] autorelease]}});
    set(stream, CFSTR("VideoOutputConfigurations"), (CFTypeRef)@{
        @"PrimaryScaler": configuration(1440, 1080), @"Extra": configuration(1920, 1080)});
    set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)@{@"PrimaryScaler": @YES, @"Extra": @NO});
    // The initial handshake announced 1440x1080. Fig enables the larger recording pool
    // while Android is still opening the camera, before the pump's first output snapshot.
    state.shapeWidth = 1440;
    state.shapeHeight = 1080;
    set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)@{@"PrimaryScaler": @YES, @"Extra": @YES});

    FILE *input = tmpfile();
    assert(input);
    struct FrameSize sizes[] = {{1440, 1080}, {1440, 1080}};
    assert(fwrite(sizes, sizeof sizes, 1, input) == 1);
    size_t length = 1440 * 1080 * 3 / 2;
    uint8_t *pixels = malloc(length);
    memset(pixels, 42, length);
    uint8_t tag = 0;
    int64_t ts = 1000000000LL;
    assert(fwrite(&tag, 1, 1, input) == 1);
    assert(fwrite(&ts, sizeof ts, 1, input) == 1);
    assert(fwrite(pixels, length, 1, input) == 1);
    free(pixels);
    rewind(input);
    state.control = dup(fileno(input)) + 1;
    state.pumping = true;
    pump(CFRetain(stream), dup(fileno(input)), state.session, CFSTR("PortTypeFront"));
    fclose(input);
    pthread_mutex_lock(&state.lock);
    while (state.pumping)
      pthread_cond_wait(&state.done, &state.lock);
    pthread_mutex_unlock(&state.lock);
    assert(previews == 0 && enlarged == 0);
    assert(state.shapeWidth == 1920 && state.shapeHeight == 1080);
    stream_dispose(stream);
  }
}

static void test_stopped_resize_does_not_reopen(void) {
  @autoreleasepool {
    memset(&state, 0, sizeof(state));
    init_stream();
    CFTypeRef stream = CFSTR("stopped-resize");
    state.device = "/dev/null";
    state.port = CFRetain(CFSTR("PortTypeFront"));
    state.session = 42;  // stop_stream advanced it after the old pump's cleanup
    int err = start_stream_at(stream, 41, true);
    assert(err == 0);  // cancellation is not a stream failure
    assert(state.session == 42 && state.control == 0 && state.shapeWidth == 0);
    stream_dispose(stream);
  }
}

static void test_incomplete_restart_retries_on_properties(void) {
  @autoreleasepool {
    memset(&state, 0, sizeof(state));
    init_stream();
    CFTypeRef stream = CFSTR("incomplete-restart-retry");
    state.device = "/dev/null";
    state.port = CFRetain(CFSTR("PortTypeFront"));
    state.session = 7;
    state.restartPending = true;
    int err = start_stream_at(stream, 7, true);
    assert(err != 0 && state.restartPending);

    // Each incomplete setter keeps the retry pending. The last one publishes a
    // complete configuration and starts a fresh pump, which reaches EOF on /dev/null.
    set(stream, CFSTR("VideoOutputHandlers"), (CFTypeRef)@{
        @"PrimaryScaler": @{@"PixelBufferHandler": ^(CVPixelBufferRef image, CMTime pts) {
          assert(false);
        }}});
    set(stream, CFSTR("VideoOutputConfigurations"), (CFTypeRef)@{
        @"PrimaryScaler": configuration(16, 16)});
    set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)@{@"PrimaryScaler": @YES});
    pthread_mutex_lock(&state.lock);
    while (state.pumping)
      pthread_cond_wait(&state.done, &state.lock);
    pthread_mutex_unlock(&state.lock);
    assert(state.session == 8 && state.control == 0 && !state.restartPending);
    assert(state.shapeWidth == 16 && state.shapeHeight == 16);
    stream_dispose(stream);
  }
}

static void test_still_only_restart_waits_for_continuous(void) {
  @autoreleasepool {
    memset(&state, 0, sizeof(state));
    init_stream();
    CFTypeRef stream = CFSTR("still-only-restart");
    state.device = "/dev/null";
    state.port = CFRetain(CFSTR("PortTypeFront"));
    state.session = 7;
    set(stream, CFSTR("VideoOutputHandlers"), (CFTypeRef)@{
        @"PrimaryScaler": @{@"PixelBufferHandler": ^(CVPixelBufferRef image, CMTime pts) {
          assert(false);
        }},
        @"StillImage": @{@"PixelBufferHandler": ^(CVPixelBufferRef image, CMTime pts) {
          assert(false);
        }}});
    set(stream, CFSTR("VideoOutputConfigurations"), (CFTypeRef)@{
        @"PrimaryScaler": configuration(3840, 2160),
        @"StillImage": configuration(4096, 3072)});
    set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)@{
        @"PrimaryScaler": @NO, @"StillImage": @YES});

    int err = start_stream_at(stream, 7, true);
    assert(err != 0 && state.restartPending);  // a 12 MP still pool is not a video source
    set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)@{
        @"PrimaryScaler": @YES, @"StillImage": @YES});
    pthread_mutex_lock(&state.lock);
    while (state.pumping)
      pthread_cond_wait(&state.done, &state.lock);
    pthread_mutex_unlock(&state.lock);
    assert(state.session == 8 && state.control == 0 && !state.restartPending);
    assert(state.shapeWidth == 3840 && state.shapeHeight == 2160);
    stream_dispose(stream);
  }
}

static void test_incompatible_larger_output_discards(void) {
  @autoreleasepool {
    memset(&state, 0, sizeof(state));
    init_stream();
    CFTypeRef stream = CFSTR("incompatible-larger-output");
    state.port = CFRetain(CFSTR("PortTypeFront"));
    state.shapeWidth = 1920;
    state.shapeHeight = 1080;
    set(stream, CFSTR("VideoOutputHandlers"), (CFTypeRef)@{
        @"PrimaryScaler": @{@"PixelBufferHandler": ^(CVPixelBufferRef image, CMTime pts) {
          assert(false);  // a 1080p60 frame must not be enlarged into the UHD pool
        }}});
    set(stream, CFSTR("VideoOutputConfigurations"), (CFTypeRef)@{
        @"PrimaryScaler": configuration(3840, 2160)});
    set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)@{@"PrimaryScaler": @YES});
    set(stream, CFSTR("MaximumFrameRate"), (CFTypeRef)@60);

    FILE *input = small_frames(false);
    rewind(input);
    state.control = dup(fileno(input)) + 1;
    state.pumping = true;
    pump(CFRetain(stream), dup(fileno(input)), state.session, CFSTR("PortTypeFront"));
    fclose(input);
    assert(state.rateBoundary);  // keep waiting for the UHD30 rate instead of emitting frames
    stream_dispose(stream);
    assert(!state.rateBoundary);
  }
}

static void test_stop_after_open_before_publication(void) {
  @autoreleasepool {
    memset(&state, 0, sizeof(state));
    init_stream();
    CFTypeRef stream = CFSTR("stop-after-open");
    state.device = "/dev/null";
    state.port = CFRetain(CFSTR("PortTypeFront"));
    set(stream, CFSTR("VideoOutputHandlers"), (CFTypeRef)@{
        @"PrimaryScaler": @{@"PixelBufferHandler": ^(CVPixelBufferRef image, CMTime pts) {}}});
    set(stream, CFSTR("VideoOutputConfigurations"), (CFTypeRef)@{
        @"PrimaryScaler": configuration(16, 16)});
    set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)@{@"PrimaryScaler": @YES});

    block_open = true;
    open_entered = allow_open_return = false;
    conditional_stream = stream;
    conditional_result = 0;
    pthread_t worker;
    assert(!pthread_create(&worker, NULL, conditional_open, NULL));
    pthread_mutex_lock(&open_lock);
    while (!open_entered)
      pthread_cond_wait(&open_cv, &open_lock);
    pthread_mutex_unlock(&open_lock);
    // The provider has an Android socket but has not published it. Stop advances the session.
    stop_stream(stream);
    pthread_mutex_lock(&open_lock);
    allow_open_return = true;
    pthread_cond_broadcast(&open_cv);
    pthread_mutex_unlock(&open_lock);
    pthread_join(worker, NULL);
    block_open = false;
    assert(conditional_result != 0);
    assert(state.session == 1 && state.control == 0 && !state.pumping);
    stream_dispose(stream);
  }
}

static void init_stream(void) {
  assert(!state.lockInit && !state.properties);
  pthread_mutex_init(&state.lock, NULL);
  pthread_cond_init(&state.done, NULL);
  state.lockInit = true;
}

static FILE *small_frames(bool zeroTimestamps) {
  FILE *input = tmpfile();
  assert(input);
  struct FrameSize sizes[] = {{16, 16}, {16, 16}};
  assert(fwrite(sizes, sizeof sizes, 1, input) == 1);
  uint8_t pixels[16 * 16 * 3 / 2];
  memset(pixels, 42, sizeof pixels);
  for (int i = 0; i < 3; ++i) {
    uint8_t tag = 0;
    int64_t ts = zeroTimestamps ? (i < 2 ? 0 : 1000000000000LL)
                                : 1000000000LL + i * 33333333LL;
    assert(fwrite(&tag, 1, 1, input) == 1);
    assert(fwrite(&ts, sizeof ts, 1, input) == 1);
    assert(fwrite(pixels, sizeof pixels, 1, input) == 1);
  }
  return input;
}

static void run_small_frames(CFTypeRef stream, bool zeroTimestamps) {
  FILE *input = small_frames(zeroTimestamps);
  rewind(input);
  state.control = dup(fileno(input)) + 1;
  state.pumping = true;
  pump(CFRetain(stream), dup(fileno(input)), state.session, CFSTR("PortTypeFront"));
  fclose(input);
}

static void test_rate_boundary_restarts(void) {
  @autoreleasepool {
    memset(&state, 0, sizeof(state));
    init_stream();
    CFTypeRef stream = CFSTR("same-shape-rate-boundary");
    state.device = "rate-boundary-socket";
    state.port = CFRetain(CFSTR("PortTypeFront"));
    state.shapeWidth = state.shapeHeight = 16;
    __block int previews = 0;
    FrameHandler preview = ^(CVPixelBufferRef image, CMTime pts) {
      assert(CVPixelBufferGetWidth(image) == 16 && CVPixelBufferGetHeight(image) == 16);
      if (++previews == 1) {
        set(stream, CFSTR("MaximumFrameRate"), (CFTypeRef)@60);
        set(stream, CFSTR("MinimumFrameRate"), (CFTypeRef)@60);  // repeated setter stays deferred
      }
    };
    set(stream, CFSTR("VideoOutputHandlers"), (CFTypeRef)@{
        @"PrimaryScaler": @{@"PixelBufferHandler": [[preview copy] autorelease]}});
    set(stream, CFSTR("VideoOutputConfigurations"), (CFTypeRef)@{
        @"PrimaryScaler": configuration(16, 16)});
    set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)@{@"PrimaryScaler": @YES});
    set(stream, CFSTR("MaximumFrameRate"), (CFTypeRef)@30);

    int reopened[2];
    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, reopened));
    struct FrameSize reopenedSizes[] = {{16, 16}, {16, 16}};
    assert(write(reopened[1], reopenedSizes, sizeof(reopenedSizes)) == sizeof(reopenedSizes));
    assert(!shutdown(reopened[1], SHUT_WR));
    injected_open = reopened[0];

    FILE *input = small_frames(false);
    rewind(input);
    int outgoing[2];
    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, outgoing));
    state.control = dup(outgoing[0]) + 1;
    close(outgoing[0]);
    state.pumping = true;
    pump(CFRetain(stream), dup(fileno(input)), state.session, CFSTR("PortTypeFront"));
    fclose(input);
    pthread_mutex_lock(&state.lock);
    while (state.pumping || state.session == 0)
      pthread_cond_wait(&state.done, &state.lock);
    pthread_mutex_unlock(&state.lock);
    assert(previews == 1);  // same dimensions do not suppress the rate-boundary restart

    uint8_t handshake[14];
    assert(read_all(reopened[1], handshake, sizeof(handshake)));
    close(reopened[1]);
    uint32_t fps, width, height;
    memcpy(&fps, handshake + 1, 4);
    memcpy(&width, handshake + 6, 4);
    memcpy(&height, handshake + 10, 4);
    assert(handshake[0] == 2 && fps == 60);
    assert(handshake[5] == 4 && width == 16 && height == 16);

    uint8_t oldMessages[64];
    size_t used = 0;
    ssize_t got;
    while ((got = read(outgoing[1], oldMessages + used, sizeof(oldMessages) - used)) > 0)
      used += got;
    close(outgoing[1]);
    for (size_t off = 0; off < used;) {
      size_t length = oldMessages[off] == 2 ? 5 : oldMessages[off] == 3 ? 13 :
                      oldMessages[off] == 4 ? 9 : 0;
      assert(length && off + length <= used);
      if (oldMessages[off] == 2) {
        uint32_t outgoingFps;
        memcpy(&outgoingFps, oldMessages + off + 1, 4);
        assert(outgoingFps != 60);
      }
      off += length;
    }
    stream_dispose(stream);
  }
}

static void test_incomplete_output_keeps_rate_boundary(void) {
  @autoreleasepool {
    memset(&state, 0, sizeof(state));
    init_stream();
    CFTypeRef stream = CFSTR("incomplete-rate-boundary");
    state.port = CFRetain(CFSTR("PortTypeFront"));
    state.shapeWidth = state.shapeHeight = 16;
    state.rateBoundary = true;
    set(stream, CFSTR("VideoOutputHandlers"), (CFTypeRef)@{
        @"PrimaryScaler": @{@"PixelBufferHandler": ^(CVPixelBufferRef image, CMTime pts) {
          assert(false);  // an output without a pool cannot receive frames
        }}});
    set(stream, CFSTR("VideoOutputConfigurations"), (CFTypeRef)@{});
    set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)@{@"PrimaryScaler": @YES});
    set(stream, CFSTR("MaximumFrameRate"), (CFTypeRef)@60);

    FILE *input = small_frames(false);
    rewind(input);
    state.control = dup(fileno(input)) + 1;
    state.pumping = true;
    pump(CFRetain(stream), dup(fileno(input)), state.session, CFSTR("PortTypeFront"));
    fclose(input);
    assert(state.rateBoundary);  // an empty intermediate snapshot must not lose the deferred rate
    stream_dispose(stream);
    assert(!state.rateBoundary);  // stop cancels a transition that never reached a replacement
  }
}

static void test_zero_timestamps(void) {
  init_stream();
  CFTypeRef stream = CFSTR("zero-timestamps");
  __block CMTime frameTime = kCMTimeInvalid;
  __block int previews = 0, extra = 0;
  CMTime before = CMClockGetTime(CMClockGetHostTimeClock());
  FrameHandler preview = ^(CVPixelBufferRef pixel, CMTime pts) {
    assert(CMTIME_IS_VALID(pts));
    frameTime = pts;
    previews++;
  };
  FrameHandler data = ^(CVPixelBufferRef pixel, CMTime pts) {
    assert(CMTimeCompare(pts, frameTime) == 0);
    extra++;
  };
  set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)@{@"PrimaryScaler": @YES, @"Extra": @YES});
  set(stream, CFSTR("VideoOutputHandlers"), (CFTypeRef)@{
      @"PrimaryScaler": @{@"PixelBufferHandler": [[preview copy] autorelease]},
      @"Extra": @{@"PixelBufferHandler": [[data copy] autorelease]}});
  set(stream, CFSTR("VideoOutputConfigurations"), (CFTypeRef)@{
      @"PrimaryScaler": configuration(16, 16), @"Extra": configuration(16, 16)});
  run_small_frames(stream, true);
  CMTime after = CMClockGetTime(CMClockGetHostTimeClock());
  assert(previews == 3 && extra == 3);
  // The first nonzero camera timestamp reanchors; it is not an absolute offset from zero.
  assert(CMTimeCompare(frameTime, before) >= 0 && CMTimeCompare(frameTime, after) <= 0);
  stream_dispose(stream);
}

int main(void) {
  @autoreleasepool {
    test_dynamic_outputs();
    test_largest_output_shape();
    test_larger_output_restarts();
    test_still_delivery_during_resize();
    test_smaller_high_rate_output_restarts(false, false);
    test_smaller_high_rate_output_restarts(true, false);
    test_smaller_high_rate_output_restarts(true, true);
    test_larger_output_before_first_frame();
    test_stopped_resize_does_not_reopen();
    test_incomplete_restart_retries_on_properties();
    test_still_only_restart_waits_for_continuous();
    test_incompatible_larger_output_discards();
    test_stop_after_open_before_publication();
    test_rate_boundary_restarts();
    test_incomplete_output_keeps_rate_boundary();
    test_zero_timestamps();
    test_zero_timestamps();  // A fresh stream starts its own source-frame clock.
    puts("camera timestamps: existing NV12 outputs, zero and nonzero source times, reopen: OK");
  }
}
