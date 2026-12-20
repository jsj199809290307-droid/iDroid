// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.net.LocalSocket;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.Semaphore;

/** Camera socket mode 8. One NV12 frame in, one AVC access unit out, all integers big-endian. */
final class VideoEncoderLink {
    private static final String TAG = "iDroidEncoder";
    private static final String MIME = MediaFormat.MIMETYPE_VIDEO_AVC;
    private static final int NV12 = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar;
    private static final int HANDSHAKE_MAGIC = 0x49454e43; // "IENC"
    private static final int HANDSHAKE_VERSION = 2;
    private static final int CODEC_AVC = 1;
    private static final int PROBE_FLAG = 2;
    private static final int LEGACY_FRAME_RATE = 30;
    private final MediaCodec codec;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private final Config config;
    private final int width, height, fps, stride, slice;
    private final byte[] pixels;
    private byte[] encoded = new byte[65536];
    private final Semaphore queued = new Semaphore(0);

    /** Handshake from the guest's VideoToolbox encoder plugin. */
    private static final class Config {
        int width, height, fps, bitrate, keyIntervalMs, codec, profile, level, entropy;
        int primaries, transfer, matrix, range, flags;
    }

    static void serve(LocalSocket socket) throws IOException {
        if (Build.VERSION.SDK_INT < 29) return;
        DataInputStream in = new DataInputStream(new LocalSocketInput(socket.getInputStream()));
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        Config config = readConfig(in);
        if (config == null) return;
        MediaFormat format = mediaFormat(config);
        if ((config.flags & PROBE_FLAG) != 0) {
            out.writeBoolean(hasHardwareCodec(format));
            return;
        }
        MediaCodec codec = null;
        try {
            for (MediaCodecInfo entry : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (!entry.isEncoder() || entry.isAlias() || !entry.isHardwareAccelerated() || entry.isSoftwareOnly())
                    continue;
                if (!Arrays.asList(entry.getSupportedTypes()).contains(MIME)) continue;
                MediaCodecInfo.CodecCapabilities caps = entry.getCapabilitiesForType(MIME);
                if (!hasNv12(caps)) continue;
                int profile = avcProfile(config.profile);
                if (profile != 0 && !supportsProfile(caps, profile)) continue;
                MediaFormat candidate = new MediaFormat(format);
                int bitrateMode = bitrateMode(caps);
                if (bitrateMode != 0) candidate.setInteger(MediaFormat.KEY_BITRATE_MODE, bitrateMode);
                MediaFormat chosen = candidate;
                if (!caps.isFormatSupported(chosen)) {
                    // Drop only optional bitrate-mode tuning. The requested profile remains
                    // in the base format, so an unsupported configuration is never accepted.
                    chosen = new MediaFormat(format);
                    if (!caps.isFormatSupported(chosen)) continue;
                }
                try {
                    codec = MediaCodec.createByCodecName(entry.getName());
                    codec.configure(chosen, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    codec.start();
                } catch (RuntimeException e) {
                    Log.w(TAG, "Cannot configure " + entry.getName(), e);
                    if (codec != null) codec.release();
                    codec = null;
                    continue;
                }
                new VideoEncoderLink(codec, config).record(socket, in, out);
                return;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Hardware AVC unavailable", e);
        } finally {
            if (codec != null) codec.release();
            // EOF is a bounded release acknowledgement for a guest replacing its admitted
            // codec: record() has joined its writer, and the codec is released before this.
            try { socket.shutdownOutput(); } catch (IOException ignored) {}
        }
    }

    private static Config readConfig(DataInputStream in) throws IOException {
        int first = in.readInt();
        Config config = new Config();
        if (first == HANDSHAKE_MAGIC) {
            int version = in.readInt();
            if (version != 1 && version != HANDSHAKE_VERSION)
                throw new IOException("Unsupported AVC handshake version " + version);
            config.width = in.readInt();
            config.height = in.readInt();
            config.fps = in.readInt();
            config.bitrate = in.readInt();
            int keyInterval = in.readInt();
            config.keyIntervalMs = version == 2 ? keyInterval : keyInterval * 1000;
            config.codec = in.readInt();
            config.profile = in.readInt();
            config.level = in.readInt();
            config.entropy = in.readInt();
            config.primaries = in.readInt();
            config.transfer = in.readInt();
            config.matrix = in.readInt();
            config.range = in.readInt();
            config.flags = in.readInt();
        } else {
            // An older provider sends just width and height.
            config.width = first;
            config.height = in.readInt();
            config.fps = LEGACY_FRAME_RATE;
            config.bitrate = config.width * config.height * 9;
            config.keyIntervalMs = 1000;
            config.codec = CODEC_AVC;
        }
        if (config.width <= 0 || config.height <= 0 || config.width > 4096 || config.height > 4096
                || ((config.width | config.height) & 1) != 0) return null;
        if (config.codec != CODEC_AVC) return null;
        if (config.fps < 1 || config.fps > 240) config.fps = LEGACY_FRAME_RATE;
        if (config.bitrate <= 0) config.bitrate = config.width * config.height * 9;
        if (config.keyIntervalMs < 1 || config.keyIntervalMs > 10000) config.keyIntervalMs = 1000;
        if (config.range != 1) config.range = 0;
        return config;
    }

    private static boolean hasHardwareCodec(MediaFormat format) {
        for (MediaCodecInfo entry : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!entry.isEncoder() || entry.isAlias() || !entry.isHardwareAccelerated() || entry.isSoftwareOnly())
                continue;
            if (!Arrays.asList(entry.getSupportedTypes()).contains(MIME)) continue;
            MediaCodecInfo.CodecCapabilities caps = entry.getCapabilitiesForType(MIME);
            if (!hasNv12(caps)) continue;
            if (format.containsKey(MediaFormat.KEY_PROFILE)
                    && !supportsProfile(caps, format.getInteger(MediaFormat.KEY_PROFILE))) continue;
            if (caps.isFormatSupported(format)) return true;
        }
        return false;
    }

    private static MediaFormat mediaFormat(Config config) {
        MediaFormat format = MediaFormat.createVideoFormat(MIME, config.width, config.height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, NV12);
        int profile = avcProfile(config.profile);
        if (profile != 0) format.setInteger(MediaFormat.KEY_PROFILE, profile);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, config.fps);
        format.setInteger(MediaFormat.KEY_BIT_RATE, config.bitrate);
        format.setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, config.keyIntervalMs / 1000.0f);
        format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        format.setInteger(MediaFormat.KEY_LATENCY, 0);
        format.setInteger(MediaFormat.KEY_PRIORITY, 0);
        format.setInteger(MediaFormat.KEY_COLOR_STANDARD, colorStandard(config));
        format.setInteger(MediaFormat.KEY_COLOR_RANGE,
                config.range == 1 ? MediaFormat.COLOR_RANGE_FULL : MediaFormat.COLOR_RANGE_LIMITED);
        format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, colorTransfer(config.transfer));
        return format;
    }

    // Color codes shared with guest/camera/encoder.m: 1 BT.709, 2 BT.601-625 (PAL),
    // 3 BT.601-525 (NTSC / ITU-R BT.601-4), 4 BT.2020. Unknown keeps the old BT.601 default.
    private static int colorStandard(Config config) {
        int code = config.matrix != 0 ? config.matrix : config.primaries;
        switch (code) {
            case 1: return MediaFormat.COLOR_STANDARD_BT709;
            case 2: return MediaFormat.COLOR_STANDARD_BT601_PAL;
            case 3: return MediaFormat.COLOR_STANDARD_BT601_NTSC;
            case 4: return MediaFormat.COLOR_STANDARD_BT2020;
            default: return MediaFormat.COLOR_STANDARD_BT601_NTSC;
        }
    }

    // Transfer codes: 1 SDR video (BT.709/170M/240M), 2 sRGB, 3 linear, 4 PQ/ST 2084, 5 HLG.
    private static int colorTransfer(int code) {
        switch (code) {
            case 3: return MediaFormat.COLOR_TRANSFER_LINEAR;
            case 4: return MediaFormat.COLOR_TRANSFER_ST2084;
            case 5: return MediaFormat.COLOR_TRANSFER_HLG;
            default: return MediaFormat.COLOR_TRANSFER_SDR_VIDEO;
        }
    }

    private static int avcProfile(int code) {
        switch (code) {
            case 1: return MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline;
            case 2: return MediaCodecInfo.CodecProfileLevel.AVCProfileMain;
            case 3: return MediaCodecInfo.CodecProfileLevel.AVCProfileHigh;
            case 4: return MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedBaseline;
            case 5: return MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedHigh;
            default: return 0;
        }
    }

    private static boolean supportsProfile(MediaCodecInfo.CodecCapabilities caps, int profile) {
        for (MediaCodecInfo.CodecProfileLevel level : caps.profileLevels) {
            if (level.profile == profile) return true;
            if (profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
                    && level.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedHigh) return true;
            if (profile == MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedHigh
                    && level.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh) return true;
        }
        return false;
    }

    private static int bitrateMode(MediaCodecInfo.CodecCapabilities caps) {
        MediaCodecInfo.EncoderCapabilities encoder = caps.getEncoderCapabilities();
        if (encoder == null) return 0;
        if (encoder.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR))
            return MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR;
        if (encoder.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR))
            return MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR;
        return 0;
    }

    private static boolean hasNv12(MediaCodecInfo.CodecCapabilities caps) {
        for (int format : caps.colorFormats)
            if (format == NV12) return true;
        return false;
    }

    private VideoEncoderLink(MediaCodec codec, Config config) throws IOException {
        this.codec = codec;
        this.config = config;
        width = config.width;
        height = config.height;
        fps = config.fps;
        MediaFormat layout = codec.getInputFormat();
        stride = layout.getInteger(MediaFormat.KEY_STRIDE, width);
        int rows = layout.getInteger(MediaFormat.KEY_SLICE_HEIGHT, height);
        slice = rows == 0 ? height : rows;
        if (stride < width || slice < height) throw new IOException("Invalid NV12 layout");
        pixels = new byte[width * height * 3 / 2];
    }

    private void record(LocalSocket socket, DataInputStream in, DataOutputStream out) throws IOException {
        // Admit only a codec that actually returns a frame without looking ahead.
        // The guest can still select its software encoder until it receives SPS/PPS.
        Arrays.fill(pixels, 0, width * height, (byte) 16);
        Arrays.fill(pixels, width * height, pixels.length, (byte) 128);
        submit(0);
        receive(0);
        MediaFormat output = codec.getOutputFormat();
        byte[] sps = parameterSet(output, "csd-0", 7);
        byte[] pps = parameterSet(output, "csd-1", 8);
        out.writeInt(sps.length);
        out.writeInt(pps.length);
        out.write(sps);
        out.write(pps);
        // CameraLink bounds the handshake. A paused session can be idle for longer.
        socket.setSoTimeout(0);
        Log.i(TAG, codec.getName() + " ready " + width + "x" + height + " " + fps + " fps "
                + config.bitrate + " bit/s " + (config.keyIntervalMs / 1000.0) + "s key, color "
                + config.primaries + "/" + config.transfer + "/" + config.matrix + "/" + config.range
                + ", profile " + config.profile + ", entropy " + config.entropy);
        // Let the next input reach MediaCodec while the previous frame is encoding.
        Thread writer = new Thread(() -> drain(socket, out), "camera-avc");
        writer.start();
        try {
            int frames = 0;
            int request;
            while ((request = in.read()) >= 0) {
                if (frames == 0 || request != 0) {
                    Bundle sync = new Bundle();
                    sync.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                    codec.setParameters(sync);
                }
                in.readFully(pixels);
                submit((long) ++frames * 1000000L / fps);
                queued.release();
            }
        } finally {
            // The guest waits for every reply before closing the stream.
            writer.interrupt();
            try { writer.join(); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    private void drain(LocalSocket socket, DataOutputStream out) {
        int frames = 0;
        try {
            while (true) {
                queued.acquire();
                receive((long) ++frames * 1000000L / fps);
                boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                if (frames == 1 && !key) throw new IOException("AVC stream needs an IDR");
                out.writeInt(key ? info.size : -info.size);
                out.write(encoded, 0, info.size);
            }
        } catch (InterruptedException done) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "AVC output failed", e);
            try { socket.shutdownInput(); } catch (IOException ignored) {}
        } finally {
            Log.i(TAG, codec.getName() + " encoded " + frames + " frames");
        }
    }

    private void submit(long pts) throws IOException {
        int index = codec.dequeueInputBuffer(5000000);
        if (index < 0) throw new IOException("AVC input stalled");
        ByteBuffer buffer = codec.getInputBuffer(index);
        if (stride == width && slice == height) {
            buffer.put(pixels);
        } else {
            for (int y = 0; y < height * 3 / 2; y++) {
                buffer.position((y < height ? y : slice + y - height) * stride);
                buffer.put(pixels, y * width, width);
            }
        }
        codec.queueInputBuffer(index, 0, buffer.position(), pts, 0);
    }

    private void receive(long pts) throws IOException {
        for (;;) {
            int index = codec.dequeueOutputBuffer(info, 5000000);
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) throw new IOException("AVC output stalled");
            if (index < 0) continue;
            try {
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) continue;
                if (info.size <= 0 || info.presentationTimeUs != pts) throw new IOException("Delayed AVC output");
                if (info.size > encoded.length) encoded = new byte[info.size];
                codec.getOutputBuffer(index).get(encoded, 0, info.size);
                return;
            } finally {
                codec.releaseOutputBuffer(index, false);
            }
        }
    }

    private static byte[] parameterSet(MediaFormat format, String name, int type) throws IOException {
        ByteBuffer data = format.getByteBuffer(name);
        if (data == null || data.remaining() <= 4 || data.order(ByteOrder.BIG_ENDIAN).getInt() != 1 || (data.get(data.position()) & 31) != type)
            throw new IOException("Invalid AVC " + name);
        byte[] bytes = new byte[data.remaining()];
        data.get(bytes);
        return bytes;
    }
}
