# Camera2 capture on the D27 guest

Build the arm64e guest provider with `scripts/build-camera.sh` before
`scripts/build-apk.sh`. The APK carries the provider. Before booting a new or
existing firmware root, the app enumerates front and rear Camera2 YUV outputs.
fwprep configures the D27 capture profile from that root, installs the provider
and publishes its IOKit services. The app keeps the profile found on first setup alongside the
configured file so later upgrades can regenerate either lens. It selects JPEG
when the guest user has not previously chosen an encoding. A first camera request prompts for
Android camera access.

The bridge sends NV12 preview and still buffers over a local socket. If Camera2
rejects the paired streams, it uses preview frames for still capture. During a
socket write, the bridge keeps just the most recent waiting preview. Still
images are delivered in order. Every frame is packed as it is
taken into one of five frame buffers (four in flight at most), so a short
stall of the guest's pump costs no frame at 60 fps.

## 60 fps streams

The profile has 720p60 and 1080p60 device formats where the lens inventory offers
them (`video60Width`/`video60Height`). Conclusive Camera2 AE/high-speed ranges
and a 60 fps-capable frame duration, or a previously measured good stream, make
`video60Confirmed` true. Incomplete metadata can only authorize a provisional
trial: the Xiaomi 14 Pro reports 33.3 ms and 30 fps although its 1080p60 stream
works. Rejection or sustained underdelivery is persisted per camera id, lens
selection (back/front/ultra wide/telephoto) and actual negotiated size, so the
next inventory omits only that combination. `video60_720` and `video60_1080`
carry independent eligibility; the older maximum dimensions remain for legacy
inventories. High60 presets are omitted where
there is no offered 60 fps format. The stream tells the app what it asked for on
the camera socket: 0x02 with a little-endian 32-bit frame rate (at start and
whenever MinimumFrameRate or MaximumFrameRate is set), 0x04 with the width and
height of its video consumer's buffer pool (the viewfinder's where there is
none), and 0x03 with the counts of frames read, given to the capture graph and
left without a pixel buffer. CameraLink chooses a supported AE range ending at
the requested rate, preferring a fixed range, and rebuilds at 30 fps if Camera2
rejects a high-rate session. Its underdelivery measurement uses the current
configuration's capture callbacks and sensor timestamps, never socket-write
completion. A paired low-rate session recovers at 30 fps without changing
capability history and schedules a video-only measurement on a fresh connection.
A successful explicit trial remembers that this actual reader requires video
alone for high-rate capture; later high-rate connections use it directly, while
ordinary rates retain full-resolution stills and a successful paired 60 fps
session clears the requirement. A single video-only low-rate session only marks
the combination suspect; a repeat rejects it, while a later good session clears
that suspicion. A paired still/video refusal gets a video-only trial before it
can affect capability history; a refusal after dimensions were published queues
that trial for the next connection. Transient camera access or lifecycle
failures never change history. UHD requests use the ordinary rear source rather
than a lower-capability preferred ultra-wide ID, and an unsupported UHD
handshake is rejected instead of falling back to an upscaled preview. CameraLink
streams frames in the announced shape where the camera lists it for YUV, up to
3840x2160. With software 90/270-degree rotation, UHD is offered only when the
camera lists a real 2160x3840 YUV source, rather than cropping and enlarging a
landscape frame. A larger video consumer joining a running preview, or a smaller
replacement above 30 fps, makes the provider discard the old-size frame and
reconnect with new rate and shape handshakes; the latter avoids asking for UHD60
after selecting 1080p60. High-rate requests from a UHD reader are deferred in
either setter order until that replacement connection. A same-shape crossing
between 30 and high rates also reconnects so Android can apply the saved
still/video combination. Pending transitions survive repeated rate setters and
empty intermediate output snapshots; UHD waits for a compatible smaller pool
instead of reopening at 60 fps, and only a replacement handshake or stop clears
the pending rate. Publication revalidates the complete output set and rate after
open, and a failed conditional restart retries when the missing properties
return. A larger pool installed before a compatible rate discards frames rather
than upscaling the old source. A still-only snapshot is not a continuous source
and keeps publication pending until preview/video returns. Already received
kind-1 responses are delivered to their valid still handler even during these
transitions, and outstanding shutter requests are replayed after the replacement
handshake. CameraLink queues shutters that arrive before its Camera2 session is
configured and submits them from onConfigured. Additional smaller data outputs
and 30 fps shrinkage continue to share the current source. The telephoto stream takes camera socket
mode 9.

Above 30 fps CameraLink asks for the frames unsharpened (`EDGE_MODE` off):
at 60 fps the HAL sharpens the noise of a single frame into bright rims,
where its 30 fps frames are denoised over several frames first. Once the
stream's first capture result reports the mode off, its frames carry bit 7
in their kind byte and the provider sharpens their luma itself (`sharpen.h`,
0.4 ms for a 1080p frame): 64 in 256ths, which measures like the 30 fps
frames do. Stills keep the camera's own sharpening. The camera's noise
reduction modes make no difference at 60 fps on a Snapdragon 8 Gen 3, where
its vendor sharpening strength does. `IDROID_CAMERA_SHARPEN` in the guest's
environment sets the amount, 0 to 256, to try one on a phone.

The guest viewfinder skips closely spaced late frames at the preview sink,
downstream of the recording branch. It converts NV12 to BGRA with vImage for
BT.601 and BT.709 and falls back to VideoToolbox for other matrices or if
conversion fails. Check preview latency during and after recording, then
inspect the saved frame timestamps separately.

On a foreground device, close the guest Camera and run
`python3 spikes/camera/test-stream.py --package dev.idroid.panel` to exercise
the two Android streams and reopen the first available lens.

## Hardware AVC recording

For H.264 camera recordings the ISP registers a local VideoToolbox encoder.
It opens camera socket mode 8 through `/dev/idroid-camera-encoder`. At start
the guest sends the full 64-byte big-endian handshake. Android must configure
and start a codec, encode a black test frame without lookahead, and return its
SPS and PPS before the guest accepts the hardware session; if this admission
fails, VideoToolbox can select the original software encoder. VideoToolbox sets
the final compression properties (`ExpectedFrameRate`, `AverageBitRate`,
`ProfileLevel`, `ColorPrimaries`, `YCbCrMatrix` and so on) after start returns.
Before the first source frame the guest reconfigures the codec if those
properties changed; if the final configuration is rejected, it reopens the
already admitted default configuration instead of failing the recording. The
handshake is magic `IENC` (`0x49454e43`), version 2, width, height, frame rate,
average bitrate, keyframe interval in whole milliseconds (the tighter of the
frame-count and duration limits), codec (1 = H.264), AVC profile, level (0 =
encoder's choice), entropy mode, color primaries, transfer function, YCbCr
matrix, color range (0 = limited, 1 = full) and flags (bit 0 = allow frame
reordering, bit 1 = the legacy capability probe). Android replies to the full
handshake with the SPS and PPS sizes and bytes. Thus a 60 fps session configures
a 60 fps, 23.328 Mbit/s encoder instead of a fixed 30 fps one. Color standards
are coded
1 BT.709, 2 BT.601-625, 3 BT.601-525 (ITU-R BT.601-4), 4 BT.2020, 5 P3/SMPTE
240M; transfer 1 SDR video, 2 sRGB, 3 linear, 4 PQ, 5 HLG; profiles 1 Baseline,
2 Main, 3 High, 4 Constrained Baseline, 5 Constrained High; entropy 1 CAVLC,
2 CABAC. Android selects a hardware AVC encoder on API 29 or later by its
advertised format, dimensions, frame rate and NV12 support. A requested profile
is mandatory: unsupported candidates are skipped and a format fallback never
drops it. If no encoder qualifies, the guest restores its admitted default. Its SPS and PPS configure the guest format, and the first real frame
requests a new keyframe. An error after recording starts is reported to the
session so the movie does not mix two encoders' parameter sets.

The encoder accepts up to six outstanding frames so the first replies can
arrive while the capture graph drains. During hardware setup and the next
three continuous frames, the capture pool can grow from six to eighteen
buffers on demand. This gives the synchronous codec probe another 400 ms
at 30 fps before the provider starts dropping input. The guest supplies the
sample timestamps and drains the queue before completing the recording.
The bridge pairs replies with frames in submission order. A failed transfer
or invalid reply ends the session and reports the error for the remaining
frames and the final drain. Pausing the activity keeps the session open.
Closing the camera link disconnects all encoder sessions.

Run `python3 spikes/camera/test-encoder.py --package dev.idroid.panel` with
the app in front to test two hardware sessions, keyframes and chroma order
without opening either lens. The first session pauses for longer than the
socket handshake timeout before sending the final frame.
