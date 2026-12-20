# camera-upstream-3 exact-version verification: 6468efa8

## Build

- Exact local `camera-upstream-3` HEAD: `6468efa8c4fba448d6fd7cccb2d4e572d9549d53`.
- APK: `0.11.0-44-g6468efa8`, versionCode 1304, package `dev.idroid.panel.own`,
  SHA-256 `82e39f8d929223e768cc5ab85e766ee50fff77989fdcf50f15a35d56f81f3168`.
- Camera provider/encoder cross-built from the same tree and installed in the guest root:
  SHA-256 `d1afe9ee676c50f7e978a5ee10d805559871476c18e54cf5e89051c698f68a97`
  (`files/root/System/Library/MediaCapture/ISP.mediacapture`).
- `CameraOutputsTest` cross-built from the same tree (SHA-256 `4950a916…`).
- ikernel build (`ninja: no work to do`, unchanged from the parent commit) and exact-tree
  fwprep WSL tests passed (`ok idroid/tools/fwprep 0.395s`).
- Temporary fault-injection builds were made from this exact tree with uncommitted test-only
  hooks (`0.11.0-44-g6468efa8-dirty`); all source edits were reverted and the final installed
  APK/provider are the clean exact build above.

## A. Normal 1080p60 / 4K30 / Live Photo

Camera UI, Video mode, 1x zoom, on the clean exact build:

- `A-IMG_0129-1080p60.MOV`: 1920x1080 H.264, 749 frames / 13.375 s = **56.00 fps**.
  Encoder: `ready 1920x1080 30 fps 18662400` -> final `ready 1920x1080 60 fps 23328000`,
  `encoded 749 frames`.
- `A-IMG_0130-4K30.MOV`: 3840x2160 H.264, 399 frames / 13.395 s = **29.79 fps**.
  Encoder: `ready 3840x2160 30 fps 74649600` -> final `ready 3840x2160 30 fps 45006240`,
  `encoded 399 frames`.
- `A-IMG_0131-livephoto.JPG` + `A-IMG_0131D-livephoto.MOV`: still 4096x3072; movie
  1440x1080 H.264, 37 frames / 1.965 s, PCM 48 kHz mono plus Live Photo data tracks.
  Encoder: `ready 1440x1080 30 fps 13996800` -> final `ready 1440x1080 30 fps 8494560`,
  `encoded 37 frames`.

See `A-1080p60-logcat*.txt`, `A-4K30-logcat*.txt`, `A-livephoto-logcat*.txt`,
`A-1080p60-rec.png`, `A-4K30-rec.png`.

## B. Prefer ultra wide and actual-back fallback capability attribution

Temporary build; high-rate prefs were cleared for this run, `iphone_prefer_ultra_wide=true`
unless noted. Raw clients used normal back mode 5 with different shapes/rates:

- **Prefer ultra wide, confirm**: mode 5, 1920x1080, 60 fps, 169 frames / 3.007 s =
  56.21 fps. Log: `TEMP capabilityLens=ultra sourceId=0 zoom=0.6`. Prefs confirmed gained
  only `0#ultra@1920x1080`; no `#back` key (`B-preferwide-confirm-*`).
- **Prefer ultra wide, slow**: low-rate injection on mode 5, 1280x720, 51 frames /
  3.502 s; log `Camera2 delivered 24 frames in 1501 ms at 60 fps; retrying at 30`.
  `camera_high_rate_slow` gained only `0#ultra@1280x720` (`B-preferwide-slow-*`).
- **Prefer ultra wide, reject**: all-fail injection on mode 5, 1280x720; log
  `60 fps rejected for 0#ultra@1280x720; the next inventory omits it`. Slow was cleared,
  rejected gained only `0#ultra@1280x720`, and confirmed kept `0#ultra@1920x1080`
  (`B-preferwide-reject-*`).
- **Actual back fallback, confirm** (`no_wide` hook makes PREFER_WIDE fall back to back):
  mode 5, 1920x1080, 167 frames / 3.003 s = 55.62 fps. Log
  `TEMP capabilityLens=back sourceId=0 zoom=null`; confirmed gained `0#back@1920x1080`
  beside the ultra key (`B-fallback-confirm-*`).
- **Actual back fallback, slow/reject**: `no_wide,low_rate` mode 5, 1280x720 produced
  `slow 0#back@1280x720` only (`Camera2 delivered 24 frames in 1532 ms ... retrying at 30`);
  `no_wide,all_fail` produced `60 fps rejected for 0#back@1280x720`, clearing only back's
  slow and leaving both ultra keys unchanged (`B-fallback-slow-*`, `B-fallback-reject-*`).
- **Normal back (prefer off hook)**: mode 5, 1920x1080, low-rate added only
  `slow 0#back@1920x1080`; all-fail rejected only `0#back@1920x1080` and removed back's
  own slow/confirmed. Ultra confirmed `0#ultra@1920x1080` and ultra rejected
  `0#ultra@1280x720` remained unchanged (`B-back-slow-*`, `B-back-reject-*`).

Thus slow/reject/confirmed all follow the resolved Source lens (ultra or back), and normal
back history is not polluted by the shared logical camera's ultra-wide history.

## C. Paired still+video high-rate rejection retries video-only before recording rejection

Temporary build; fresh tele/front keys (`4#tele@*`, `1#front@*`), prefer-wide keys untouched:

- **Synchronous paired failure, video-only succeeds** (`paired_fail`): mode 9 tele,
  1920x1080. Logs:
  `TEMP configureSession fps=60 still=true fault=paired_fail` ->
  `paired Camera2 outputs rejected; trying video alone at 60 fps` ->
  `TEMP configureSession fps=60 still=false fault=paired_fail` ->
  `Camera2 4 preview 1920x1080 still 1920x1080 ... fps 60`.
  Client header was video-only (`preview 1920x1080 still 1920x1080`), 198 frames /
  3.510 s = **56.41 fps**. Confirmed gained `4#tele@1920x1080`; rejected gained no tele
  key; no `60 fps rejected for` line (`C-paired-success-*`).
- **Asynchronous paired failure, video-only succeeds** (`paired_async_fail`): mode 9,
  1280x720. `onConfigureFailed` saw `configFps=60 clientFps=60`, logged the paired retry,
  then configured video-only 60 (`preview 1280x720 still 1280x720 ... fps 60`); 200 frames /
  3.527 s = **56.71 fps**. Confirmed gained `4#tele@1280x720`; rejected unchanged
  (`C-paired-async-success-*`).
- **Paired and video-only both fail** (`paired_fail,video_fail`): mode 7 front, 1920x1080.
  Logs: paired failure -> video-only retry -> second 60 failure ->
  `60 fps rejected for 1#front@1920x1080; the next inventory omits it` ->
  `Camera2 rejected 60 fps; retrying at 30` -> 30 fps preview. Client stayed connected:
  96 frames / 3.521 s = 27.26 fps wall; rejected gained `1#front@1920x1080`
  (`C-paired-video-fail-*`).

The paired-output failure itself never recorded a rejection; only failure of the video-only
60 fps configuration did.

## D. Stale 60 fps configuration failure during 30 -> 60 -> 30

Temporary build, mode 9 tele 1920x1080, `stale60_fail` hook made the 60 fps configuration
fail asynchronously 500 ms after it was requested. Raw client `link-aba` sent:
```
header mode 9 preview 1920x1080 still 4080x3060
t=1.215 send 60 (frames so far 28)
t=1.351 send 30
frames 130 in 5.007 s = 25.97 fps
```
App log sequence (`D-stale60-logcat.txt`):
```
TEMP configureSession fps=30 still=true fault=stale60_fail
Camera2 4 preview 1920x1080 still 4080x3060 ... asked 1920x1080
TEMP applyFps requested=60 was=30 session=true
frame rate 60
TEMP configureSession fps=60 still=true fault=stale60_fail
TEMP applyFps requested=30 was=60 session=false
frame rate 30
TEMP onConfigureFailed configFps=60 clientFps=30
TEMP configureSession fps=30 still=true fault=stale60_fail
Camera2 4 preview 1920x1080 still 4080x3060 ... asked 1920x1080
stream ended
```
The obsolete 60 failure applied the latest 30 request, the preview stayed connected, the
client received 130 frames and closed normally at the end; there was no rejection or
disconnect during the transition (`D-stale60-client.txt`, `D-stale60-logcat.txt`).

## E. Pre-first-frame final encoder property replacement on a single codec

Temporary build + temporary encoder plugin:
- Android `VideoEncoderLink` enforced a single active hardware codec (a second concurrent
  codec throws `Hardware AVC unavailable`) and logged acquire/release/EOF ordering.
- Guest `closeAdmittedEncoder` wrote a marker with the `recv` result and elapsed milliseconds
  after draining toward EOF.
- Camera UI recorded three 1920x1080 30 fps clips (`IMG_0132..0134`). Each clip showed the
  admission codec (`ready 1920x1080 30 fps 18662400`) followed by final-property replacement:
```
TEMP encoder acquired active=1 codec=c2.qti.avc.encoder
ready 1920x1080 30 fps 18662400 ... encoded 0 frames
TEMP encoder released active=0
TEMP encoder EOF sent
TEMP encoder acquired active=1 codec=c2.qti.avc.encoder
ready 1920x1080 30 fps 15303168 ... level ... profile 3, entropy 2
encoded 116 frames
TEMP encoder released active=0
TEMP encoder EOF sent
```
Clips 2 and 3 had the same sequence with 124 frames each. **No `Hardware AVC unavailable`
occurred** and the single-codec counter never rejected an overlapping acquire. Guest markers
after each clip:
```
closeAdmittedEncoder: recv=0 errno=34 elapsed_ms=2.5
closeAdmittedEncoder: recv=0 errno=34 elapsed_ms=7.2
closeAdmittedEncoder: recv=0 errno=2 elapsed_ms=6.1
```
(`recv=0` is EOF; the reported `errno` is the residual value after `recv` returned 0.)
The three final MOVs are valid 1920x1080 H.264 at 116/3.898 s = 29.76 fps,
124/4.132 s = 30.01 fps, and 124/4.132 s = 30.01 fps (`E-IMG_0132..0134-reconfig.MOV`,
`E-marker-clip*.txt`, `E-recordings-logcat.txt`).

The clean exact build's normal A recordings also show the same admission -> final-property
`ready` pair and complete encoding without error.

## F. CameraOutputsTest on phone

Ran the exact provider test binary in an isolated guest with the exact built ikernel;
exit 0:
```
camera-provider stopped after 4 frames
camera-provider stopped after 1 frames
camera-provider stopped after 0 frames
camera-provider stopped after 0 frames
camera-provider stopped after 0 frames
camera-provider stopped after 3 frames
camera-provider stopped after 3 frames
camera timestamps: existing NV12 outputs, zero and nonzero source times, reopen: OK
```
See `F-CameraOutputsTest.txt`.

## Final phone state

- Clean exact APK `0.11.0-44-g6468efa8` (1304) installed; clean APK restored in
  `build/apk/idroid.apk`.
- Device provider SHA-256 matches `d1afe9ee…`; `files/ikernel.args` is 0 bytes.
- Temporary fault file, raw helpers (`link-rate`, `link-switch-once`, `link-aba`),
  `files/dev/ikernel`, `files/dev/run`, `files/root/usr/local/bin/CameraOutputsTest` and the
  guest encoder marker removed; `/data/local/tmp` helper copies removed.
- Final prefs restored to baseline: `camera_high_rate_slow` empty,
  `camera_high_rate_rejected` empty, `camera_high_rate_confirmed` has
  `0#back@1920x1080`, `0#ultra@1920x1080`, `1@1920x1080` (`final-panel.xml`).
- Final inventory offers 720p60 and 1080p60 on every lens (`final-inventory.json`).
- Camera stream ended; own app is foreground at iOS Home (`final-home.png`).
- Worktree clean except untracked `.idea/`, `.zcode/`; HEAD `6468efa8`; branch not pushed.
