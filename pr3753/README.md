# camera-upstream-3 exact-revision device evidence (final head 47da29c1)

## Revision and build

- Local `camera-upstream-3` HEAD: `47da29c1ef2b4eaef38363de68df239455ffaa67`.
  - `47da29c1` camera: fall back to 30 fps when a high-rate session delivers less.
  - `a6416d13` camera: try 60 fps despite incomplete Camera2 metadata.
  - `7f4b1606` camera: verify recording capabilities and renegotiate outputs.
  - `51e10c6a` camera: fix review round one's build and lifecycle issues.
  - `cb058a86` app: disable Core Animation's GPU path filler.
- Final APK: `0.11.0-36-g47da29c1`, versionCode 1296, package `dev.idroid.panel.own`.
- Device: Xiaomi 14 Pro, arm64. `RECORD_AUDIO` granted. `files/ikernel.args` is empty.
- GPU/guest base components came from upstream beta `0.11.0-30-ge74136f` (the target's exact base), not from `camera-telephoto`.
- Camera provider was cross-built from this target tree: 116656 bytes, SHA-256 `c45fdfd026018863c03dea0deb25e0f67f6db908da89fbfc32bf864f0acfd295`; the same hash is on the device.
- fwprep full WSL suite passes; ikernel and GPU host/library build; provider/encoder/`CameraOutputsTest` cross-build.
- **Important:** `7f4b1606` alone failed the 1080p60 check. It removed `video60Width`/`video60Height` and `High60`, so selecting 60 recorded at 30 fps. `a6416d13` restored 60 fps; `47da29c1` added measured fallback for silently downgraded high-rate sessions.
- Screenshots in this directory were captured on `a6416d13`; the final `47da29c1` changes only high-rate fallback/bookkeeping, not the camera UI.

## Verified on the phone

- **1080p60**: `IMG_0108.MOV` 601 frames / 10.660 s = **56.29 fps** at 35°C, H.264 + AAC; second thermal sample `IMG_0109.MOV` = 53.16 fps. Inventory/profile restored `video60Width/Height=1920x1080` and `High60`.
- **4K30**: `IMG_0111.MOV` (warm) = 321 frames / 11.030 s = **29.01 fps**; cold `IMG_0110.MOV` = 23.07 fps with warm-up drops.
- **1080p30**: `IMG_0112.MOV` 273 frames / 9.097 s = **29.90 fps**.
- **Silent high-rate fallback**: raw 120 fps request accepted by Camera2 but delivered ~30 fps; `47da29c1` detected it and rebuilt at 30 fps:
  `Camera2 delivered 37 frames in 1542 ms at 120 fps; retrying at 30` → `frame rate 30` → new `Camera2 0 preview 1440x1080 ...` session. See `camera-fallback-120-link.txt` and `camera-fallback-120-logcat.txt`.
- **Encoder admission / rejection / software fallback**:
  - Normal hardware recordings log the default configuration admitted first, then the final VT properties applied before source frames.
  - 8192×4320 request returns `Hardware encoder unavailable` (`encoder-forced-rejection.log`).
  - Temporary local A/B build suppressing the Android hardware bridge produced `IMG_0115.MOV` (1920×1080, H.264, 207 frames / 6.895 s = 30.02 fps, AAC) with **zero `iDroidEncoder` log lines**, confirming VideoToolbox software fallback. The temporary edit was reverted and is not committed (`software-fallback-recording.txt`).
- **Live Photo**: `IMG_0114.JPG` (4080×3060) + `IMG_0114D.MOV` (41 frames, 2.232 s, PCM 48 kHz mono plus Live Photo data tracks).
- **Dynamic output**: `CameraOutputsTest` ran on the phone in an isolated guest and ended with `camera timestamps: existing NV12 outputs, zero and nonzero source times, reopen: OK` (`CameraOutputsTest-device.txt`).
- **PPS discrepancy resolved as a test-channel artifact**: the independent `test-encoder.py` reads `50 68…` only because `adb shell` converts the SPS byte `0a` to `0d 0a` in the binary stream. Android's actual CSD is `000000016764...0d0a1350` / `0000000168ee06f2c0`, and real MOV parameter sets are valid (`68 ee 06 f2 c0`). See `pps-debug-logcat.txt`; no encoder code change was needed.

## Not proven / remaining

- **Flicker was not reproduced on this base.** The temporary path-filler-on build and the normal path-filler-disabled build both kept the selection dot visible in every measured frame. `flicker-pathfiller-comparison.mp4` is a labeled on/off recording, **not** a demonstrated before/after fix. No such claim should be made in the PR.

## PR files

- `photo-0.6x.png`, `photo-3.2x.png`, `photo-lens-platter.png`, `photo-zoom-dial.png`, `video-zoom-dial.png`
- `format-1080p30.png`, `format-1080p60.png`, `format-4k30.png` (4K/60 exclusivity visible)
- `CameraOutputsTest-device.txt`
- `recording-measurements.tsv`
- `camera2-metadata.txt`
- `camera-fallback-120-link.txt`, `camera-fallback-120-logcat.txt`
- `encoder-forced-rejection.log`, `encoder-synthetic-test.log`, `pps-debug-logcat.txt`
- `software-fallback-recording.txt`
- `pathfiller-on-menu.mp4`, `pathfiller-off-menu.mp4`, `flicker-pathfiller-comparison.mp4`

Final phone state: clean `47da29c1` APK installed, original empty `ikernel.args` restored, phone left out of the camera test UI. Nothing pushed to the fork or backup.
