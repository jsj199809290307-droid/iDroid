// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.camera2.*;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.hardware.display.DisplayManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.view.Display;
import android.util.DisplayMetrics;
import android.util.Range;
import android.util.Size;
import android.util.SizeF;
import android.media.Image;
import android.media.ImageReader;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.util.Log;
import android.view.Surface;
import java.io.Closeable;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.json.JSONException;
import dev.idroid.panel.CameraSelection.Request;

/** Foreground Android endpoint for the guest capture service's camera streams. */
final class CameraLink implements Closeable {
    static final String ENABLED = "iphone_camera_enabled";
    static final String HAS_WIDE = "camera_has_ultra_wide";
    static final String PREFER_WIDE = "iphone_prefer_ultra_wide";
    private static final String HIGH_RATE_REJECTED = "camera_high_rate_rejected";
    private static final String HIGH_RATE_CONFIRMED = "camera_high_rate_confirmed";
    private static final String HIGH_RATE_SLOW = "camera_high_rate_slow";
    private static final String HIGH_RATE_VIDEO_ONLY = "camera_high_rate_video_only";
    static final int REQUEST = 71;
    private final Activity activity;
    private final HandlerThread thread = new HandlerThread("camera-frames");
    private final Handler handler;
    private final HandlerThread socketThread = new HandlerThread("camera-socket");
    private final Handler sender;
    private static final class Client {
        final LocalSocket socket;
        final boolean front;
        /** The back camera at its widest zoom ratio, the guest's "Back Ultra Wide Camera". */
        final boolean wide;
        /** The back camera at its telephoto zoom ratio, the guest's "Back Telephoto Camera". */
        final boolean tele;
        // Camera handler only. Each shutter byte needs its own frame on a preview-only stream.
        int pendingPreviewShots;
        /** Shutter messages received before this client's Camera2 session was configured. */
        int deferredStills;
        boolean asked; // UI thread only, once per guest connection
        // The guest reads the frame sizes once, at the start of its connection: what it was
        // told, as the streams deliver them (before rotation), for every camera opened after.
        String sentCameraId;
        Size sentPreview, sentStill;
        /** Frame rate the guest's capture stream asked for; Android's default range is 30. */
        volatile int fps = 30;
        /** The shape of the guest's first video output, when it announced one. */
        Size wanted;
        /** The negotiated dimensions actually exercised by a high-rate session. */
        Size rateSize;
        /** The lens the resolved Source really selected (a preference may choose ultra). */
        String capabilityLens;
        // Camera handler only: the high-rate measurement belongs to one configured session.
        int rateGeneration, rateConfig, rateWindowFrames;
        long rateWindowStart;
        boolean rateDowngrading, rateConfirmed;
        /** This connection is the explicit video-only trial owed after a paired failure. */
        boolean videoOnlyRateTrial;
        /** The camera confirmed that it applies no edge enhancement to the stream's frames: they
         *  carry bit 7 of the kind byte and the guest sharpens them itself. Camera handler writes
         *  it after the stream's first capture result; the image listener reads it. */
        volatile boolean unsharpened;
        Client(LocalSocket socket, boolean front, boolean wide, boolean tele) {
            this.socket = socket;
            this.front = front;
            this.wide = wide;
            this.tele = tele;
        }
    }

    private final File path;
    private LocalSocket bound;
    private LocalServerSocket listener;
    private volatile Client current;
    private long nextClientOrder, currentClientOrder;
    private final List<LocalSocket> encoders = new ArrayList<>();
    private volatile boolean closed;
    private volatile boolean paused;
    private boolean requestingPermission; // UI thread only
    /** Android's camera went from under an open stream: open it again on the next resume. */
    private volatile boolean lost;
    private Client activeClient;
    /** Actual reader keys whose paired stream underdelivered; camera handler only. A fresh
     *  connection owes these keys a video-only measurement before capability history changes. */
    private final java.util.Set<String> videoOnlyRateTrials = new java.util.HashSet<>();
    /** Camera handler only. Counts the opens and releases: a callback of an earlier one is stale. */
    private int generation;
    /** Timed retries, and hardware errors, since the last frame or resume. */
    private volatile int retries, errors;
    private static final int LIMIT = 5;
    private final Runnable retry = this::recover;
    private final TorchLink.CameraTorch torch = this::setTorch;
    private boolean torchOn; // Camera handler only
    private final CameraManager.AvailabilityCallback availability = new CameraManager.AvailabilityCallback() {
        // Any camera: with no concurrent cameras, letting another one go frees ours too.
        @Override public void onCameraAvailable(String id) { recover(); }
        @Override public void onCameraAccessPrioritiesChanged() { recover(); }
    };
    private CameraDevice camera;
    private CameraCharacteristics sourceInfo;
    private ImageReader reader;
    private ImageReader stillReader;
    private CameraCaptureSession session;
    private CameraCaptureSession.CaptureCallback activeCaptureCallback;
    private Integer cameraRotation;
    /** CONTROL_ZOOM_RATIO for every request of the open camera, or null for none. */
    private Float zoomRatio;
    /** The name the guest's ultrawide lens has in the capabilities and the D27 profile. */
    static final String ULTRA_WIDE = "Back Ultra Wide Camera";
    /** The name the guest's telephoto lens has in the capabilities and the D27 profile. */
    static final String TELEPHOTO = "Back Telephoto Camera";
    private int copyRotation;

    CameraLink(Activity activity) throws IOException {
        this.activity = activity;
        path = new File(Kernel.home(activity), "camera.sock");  // beside the root: where ikernel looks
        path.delete();
        bound = new LocalSocket(LocalSocket.SOCKET_STREAM);
        bound.bind(new LocalSocketAddress(path.toString(), LocalSocketAddress.Namespace.FILESYSTEM));
        listener = new LocalServerSocket(bound.getFileDescriptor());
        thread.start();
        handler = new Handler(thread.getLooper());
        CameraManager manager = activity.getSystemService(CameraManager.class);
        if (manager != null) manager.registerAvailabilityCallback(availability, handler);
        socketThread.start();
        sender = new Handler(socketThread.getLooper());
        new Thread(this::serve, "camera-link").start();
    }

    private void serve() {
        while (!closed) {
            try {
                LocalSocket peer = listener.accept();
                if (closed) {
                    try { peer.close(); } catch (IOException ignored) {}
                    break;
                }
                // Assign acceptance order here, in the single accept loop: independently
                // scheduled workers must not negotiate a newer peer into the older slot.
                long order;
                synchronized (this) { order = ++nextClientOrder; }
                new Thread(() -> handleClient(peer, order), "camera-peer").start();
            } catch (IOException e) {
                if (!closed) Log.w("iDroidCamera", "Capture listener closed", e);
            }
        }
    }

    private void handleClient(LocalSocket peer, long order) {
        Client client = null;
        try (LocalSocket socket = peer) {
            if (socket.getPeerCredentials().getUid() != android.os.Process.myUid()) return;
            // A UHD frame is 12.4 MB; with the default 224 KB buffer the sender blocks and wakes
            // the guest some sixty times per frame, which stretches the copy past a frame interval.
            socket.setSendBufferSize(4 * 1024 * 1024);
            socket.setReceiveBufferSize(4 * 1024 * 1024);
            socket.setSoTimeout(5000);
            InputStream in = new LocalSocketInput(socket.getInputStream());
            int mode = in.read();
            if (mode == 8) {
                synchronized (this) {
                    if (closed) return;
                    encoders.add(socket);
                }
                try { VideoEncoderLink.serve(socket); }
                finally {
                    synchronized (this) { encoders.remove(socket); }
                }
                return;
            }
            // 9: the back camera at its telephoto zoom ratio, the telephoto stream.
            if (mode != 5 && mode != 6 && mode != 7 && mode != 9) return;
            // The guest announces the stream's frame rate and output shape right after opening
            // the device. An older provider sends nothing here: wait briefly and keep Android's
            // defaults.
            int initialFps = 0;
            boolean still = false;
            Size wanted = null;
            Control control = new Control();
            socket.setSoTimeout(0);
            for (long wait = 1000; waitBytes(socket, wait); wait = 100) {
                readControl(in, control);
                if (control.kind == Control.RATE) initialFps = control.fps;
                else if (control.kind == Control.SHAPE) wanted = new Size(control.width, control.height);
                else if (control.kind == Control.STILL) {
                    still = true;
                    break;
                }
            }
            client = new Client(socket, mode == 7, mode == 6, mode == 9);
            if (initialFps > 0) client.fps = initialFps;
            client.wanted = wanted;
            Client previous;
            synchronized (this) {
                if (closed || order < currentClientOrder) return;
                previous = current;
                current = client;
                currentClientOrder = order;
            }
            if (previous != null) {
                // The replacement may leave before open() releases the old camera.
                handler.post(() -> releaseCameraIf(previous));
                disconnect(previous.socket);
            }
            Client active = client;
            activity.runOnUiThread(() -> startWhenAllowed(active));
            if (still) handler.post(() -> captureStill(active));
            for (;;) {
                try {
                    readControl(in, control);
                } catch (EOFException e) {
                    break;
                }
                // The shape is announced once per connection. A larger recording output makes
                // the provider reconnect with a new shape rather than upscale the old stream.
                if (control.kind == Control.STILL) handler.post(() -> captureStill(active));
                else if (control.kind == Control.RATE) {
                    final int fps = control.fps;
                    handler.post(() -> applyFps(active, fps));
                } else if (control.kind == Control.COUNTS) {
                    Log.i("iDroidCamera", "provider: " + control.read + " frames in, " + control.emitted
                            + " given to the capture graph, no buffer for " + control.noBuffer);
                }
            }
        } catch (IOException e) {
            if (!closed) Log.w("iDroidCamera", "Capture connection closed", e);
        } finally {
            if (client != null) {
                Client finishing = client;
                boolean wasCurrent;
                synchronized (this) {
                    wasCurrent = (current == finishing);
                    if (wasCurrent) current = null;
                }
                if (wasCurrent) Log.i("iDroidCamera", "stream ended" + (paused ? " while away" : ""));
                if (wasCurrent) handler.post(() -> releaseCameraIf(finishing));
            }
        }
    }

    // Wait for control bytes, but also for hangup/error. available() == 0 cannot distinguish
    // a live older provider with no control message from a canceled resize's closed peer; poll
    // does, and readControl then gets EOF before this peer can replace the current camera.
    private static boolean waitBytes(LocalSocket socket, long wait) throws IOException {
        StructPollfd p = new StructPollfd();
        p.fd = socket.getFileDescriptor();
        p.events = (short) (OsConstants.POLLIN | OsConstants.POLLHUP | OsConstants.POLLERR);
        StructPollfd[] fds = {p};
        long until = SystemClock.elapsedRealtime() + wait;
        for (;;) {
            long left = until - SystemClock.elapsedRealtime();
            if (left <= 0) return false;
            try {
                if (Os.poll(fds, (int) Math.min(left, 100L)) != 0) return true;
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.EINTR) throw new IOException(e);
            }
        }
    }

    /** One guest control message: 1 asks for a still, 2 names a frame rate, 3 counts frames,
     *  4 names the shape of its first output. */
    private static final class Control {
        static final int STILL = 1, RATE = 2, COUNTS = 3, SHAPE = 4;
        int kind, fps, read, emitted, noBuffer, width, height;
    }

    // Fills one message from the guest: a command byte, then little-endian 32-bit words: for 2
    // a frame rate; for 3 three counts (frames read, given to the capture graph, and with no
    // buffer for them); for 4 a width and a height.
    private static void readControl(InputStream in, Control control) throws IOException {
        int command = in.read();
        if (command < 0) throw new EOFException();
        control.kind = command;
        if (command == Control.STILL) return;
        int words = command == Control.RATE ? 1 : command == Control.SHAPE ? 2 : command == Control.COUNTS ? 3 : 0;
        if (words == 0) throw new IOException("Bad camera control " + command);
        byte[] bytes = new byte[words * 4];
        int got = 0;
        while (got < bytes.length) {
            int n = in.read(bytes, got, bytes.length - got);
            if (n < 0) throw new EOFException();
            got += n;
        }
        int[] value = new int[words];
        for (int i = 0; i < words; i++)
            value[i] = (bytes[4 * i] & 255) | (bytes[4 * i + 1] & 255) << 8 | (bytes[4 * i + 2] & 255) << 16
                    | (bytes[4 * i + 3] & 255) << 24;
        if (command == Control.RATE) {
            if (value[0] < 1 || value[0] > 240) throw new IOException("Bad camera frame rate " + value[0]);
            control.fps = value[0];
        } else if (command == Control.SHAPE) {
            if (value[0] < 2 || value[1] < 2 || value[0] > 8192 || value[1] > 8192)
                throw new IOException("Bad camera frame shape " + value[0] + "x" + value[1]);
            control.width = value[0];
            control.height = value[1];
        } else {
            control.read = value[0];
            control.emitted = value[1];
            control.noBuffer = value[2];
        }
    }

    private String highRateSource(Client client) {
        String id = camera != null ? camera.getId() : client.sentCameraId;
        if (id == null) return null;
        String lens = client.capabilityLens;
        if (lens == null)
            lens = client.front ? "front" : client.wide ? "ultra" : client.tele ? "tele" : "back";
        return id + "#" + lens;
    }

    private void recordHighRateRejection(Client client, int fps) {
        // A raw 120 fps probe says nothing about the 60 fps formats this profile advertises.
        if (fps != 60) return;
        rejectHighRate(activity, highRateSource(client), client.rateSize);
    }

    /** Camera handler only. Only a configuration-specific refusal updates capability history. */
    private boolean retryAt30(Client client, int fps, boolean refusal) {
        if (fps <= 30 || current != client || activeClient != client || closed || paused) return false;
        if (refusal) recordHighRateRejection(client, fps);
        Log.w("iDroidCamera", "Camera2 rejected " + fps + " fps; retrying at 30");
        if (session != null) {
            session.close();
            session = null;
        }
        client.fps = 30;
        try {
            configureSession(client);
            return true;
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            Log.w("iDroidCamera", "Cannot restore 30 fps", e);
            return false;
        }
    }

    private void invalidateRateMeasurement(Client client) {
        // Invalidate immediately, not only when the replacement finishes configuring: an
        // outstanding callback from the previous rate must not enter the new measurement.
        client.rateConfig++;
        client.rateWindowFrames = 0;
        client.rateWindowStart = 0;
        client.rateDowngrading = false;
        client.rateConfirmed = false;
    }

    /** Camera handler thread. Android fixes the frame-rate range when a session is configured. */
    private void applyFps(Client client, int fps) {
        if (current != client || activeClient != client) return;
        if (client.fps == fps) return;
        invalidateRateMeasurement(client);
        client.fps = fps;
        Log.i("iDroidCamera", "frame rate " + fps);
        if (session == null || paused || closed) return;
        try {
            session.close();
            session = null;
            configureSession(client);
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            Log.w("iDroidCamera", "Cannot change frame rate", e);
            if (!retryConfigurationFailure(client, fps, e)) lose();
        }
    }

    private void startWhenAllowed(Client client) {
        if (closed || paused || current != client || requestingPermission) return;
        if (granted()) handler.post(() -> open(client));
        else if (!client.asked) {
            client.asked = requestingPermission = true;
            activity.requestPermissions(new String[]{Manifest.permission.CAMERA}, REQUEST);
        }
    }

    private boolean granted() {
        return activity.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    void permissionResult(boolean allowed) {
        requestingPermission = false;
        Client client = current;
        if (closed || client == null) return;
        client.asked = true;
        if (allowed) handler.post(() -> open(client));
        // A denial must not cut the guest socket. The user can grant access in Android
        // settings and return to the same preview without relaunching Camera.
        else if (!paused) android.widget.Toast.makeText(activity, R.string.camera_permission_off,
                android.widget.Toast.LENGTH_LONG).show();
    }

    private void open(Client client) {
        if (closed || paused || current != client || !granted()) return;
        releaseCamera();
        lost = false;
        handler.removeCallbacks(retry);
        final int opened = generation;
        activeClient = client;
        Log.i("iDroidCamera", "open client front=" + client.front + " wide=" + client.wide + " tele=" + client.tele);
        CameraManager manager = activity.getSystemService(CameraManager.class);
        if (manager == null) { disconnect(client.socket); return; }
        try {
            Source picked = null;
            if (client.tele) {
                // The telephoto is opened by its physical camera id directly where that works
                // (the logical camera that contains it is not exposed to third-party apps on
                // Xiaomi). Only the lens the inventory advertised: no fallback to another id,
                // so the stream is always what the inventory promised.
                List<String> teleCandidates = teleAdvertised != null ? teleAdvertised : telephotoCandidates(manager);
                Log.i("iDroidCamera", "tele open candidates=" + teleCandidates);
                if (teleCandidates.isEmpty()) { disconnect(client.socket); return; }
                String telephotoId = teleCandidates.get(0);
                CameraCharacteristics info = manager.getCameraCharacteristics(telephotoId);
                Size[] sizes = yuvSizes(info);
                Size still = sizes == null ? null : stillSize(activity, info, sizes);
                if (still != null)
                    picked = new Source(telephotoId, info, sizes, still, telephotoCropZoom(manager, info));
            } else {
                boolean preferWide = !client.front && Device.current(activity) == Device.PHONE
                        && activity.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(PREFER_WIDE, false);
                Request request = client.front ? Request.FRONT : client.wide ? Request.WIDE
                        : preferWide ? Request.PREFER_WIDE : Request.BACK;
                // Back Camera's UHD inventory belongs to the ordinary rear source. Never
                // let the ultra-wide preference silently substitute a lower-resolution ID.
                if (request == Request.PREFER_WIDE && isUhd(client.wanted)) request = Request.BACK;
                picked = sources(activity, manager, request, client.sentCameraId).selected();
            }
            final Source source = picked;
            if (source != null) {
                CameraCharacteristics info = source.info;
                Integer mount = info.get(CameraCharacteristics.SENSOR_ORIENTATION);
                int degrees = mount == null ? 0 : (mount + 270) % 360;
                Integer rotation = scalerRotation(info, degrees);
                int softwareRotation = rotation != null && rotation != CaptureRequest.SCALER_ROTATE_AND_CROP_NONE
                        ? 0 : degrees;
                try {
                    manager.openCamera(source.id, new CameraDevice.StateCallback() {
                        @Override public void onOpened(CameraDevice device) {
                            if (opened != generation || current != client || closed || paused) {
                                device.close();
                                return;
                            }
                            Log.i("iDroidCamera", "opened camera " + device.getId() + " current=" + (current == client));
                            camera = device;
                            sourceInfo = source.info;
                            client.capabilityLens = client.front ? "front" : client.tele ? "tele"
                                    : source.zoom != null && source.zoom < 0.95f ? "ultra" : "back";
                            cameraRotation = rotation;
                            zoomRatio = source.zoom;
                            copyRotation = softwareRotation;
                            startPreview(client, source);
                        }
                        @Override public void onDisconnected(CameraDevice device) {
                            if (opened != generation) { device.close(); return; }
                            Log.w("iDroidCamera", "camera disconnected " + device.getId());
                            if (camera == device) releaseCamera();
                            else device.close();
                            Log.w("iDroidCamera", "Android took the camera away");
                            lose();  // the guest stays: iOS does not reconnect a cut stream
                        }
                        @Override public void onError(CameraDevice device, int error) {
                            if (opened != generation) { device.close(); return; }
                            Log.w("iDroidCamera", "camera error " + device.getId() + " error=" + error);
                            if (camera == device) releaseCamera();
                            else device.close();
                            if (error == ERROR_CAMERA_DEVICE || error == ERROR_CAMERA_SERVICE) errors++;
                            lose();
                        }
                    }, handler);
                    return;
                } catch (IllegalArgumentException e) {
                    // A physical-only id that Camera2 does not let third-party apps open
                    // directly: the guest is told the lens is gone, and the app stays up.
                    Log.w("iDroidCamera", "camera " + source.id + " cannot be opened directly", e);
                }
            }
        } catch (CameraAccessException | SecurityException | IllegalArgumentException e) {
            Log.w("iDroidCamera", "Cannot open requested camera", e);
            if (e instanceof CameraAccessException) {  // in use elsewhere, for now
                lose();
                return;
            }
        }
        disconnect(client.socket);
    }

    private static Size[] yuvSizes(CameraCharacteristics info) {
        StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        return map == null ? null : map.getOutputSizes(ImageFormat.YUV_420_888);
    }

    private static Size previewSize(Context context, Size[] sizes) {
        int w = 0, h = 0;
        DisplayManager dm = context.getSystemService(DisplayManager.class);
        Display display = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
        if (display != null) {
            Display.Mode mode = display.getMode();
            w = mode.getPhysicalWidth();
            h = mode.getPhysicalHeight();
        }
        if (w <= 0 || h <= 0) {
            DisplayMetrics metrics = context.getResources().getDisplayMetrics();
            w = metrics.widthPixels;
            h = metrics.heightPixels;
        }
        if (w <= 0 || h <= 0) {
            w = 1920;
            h = 1080;
        }
        // Camera2 PREVIEW is bounded by the display and 1080p when paired with maximum YUV.
        return selectSize(sizes, Math.min(1920, Math.max(w, h)),
                          Math.min(1080, Math.min(w, h)));
    }

    private static boolean isUhd(Size size) {
        return size != null && (long) size.getWidth() * size.getHeight() >= 3840L * 2160L;
    }

    // Resolve the actual Camera2 reader for a guest's requested recording shape. Inventory
    // eligibility and high-rate history use this same source, so a display fallback can never
    // make a rejection name a different resolution from the advertised mode.
    private static Size sourceSize(Size wanted, int rotation, Size[] sizes) {
        if (wanted == null || sizes == null) return null;
        int[][] dimensions = new int[sizes.length][2];
        for (int i = 0; i < sizes.length; i++) {
            dimensions[i][0] = sizes[i].getWidth();
            dimensions[i][1] = sizes[i].getHeight();
        }
        int index = CameraGeometry.sourceIndex(wanted.getWidth(), wanted.getHeight(), rotation, dimensions);
        return index < 0 ? null : sizes[index];
    }

    private static Size frameSize(Size wanted, int rotation, Size[] sizes, Size fallback) {
        Size source = sourceSize(wanted, rotation, sizes);
        if (source == null && isUhd(wanted)) return null;
        return source != null ? source : fallback;
    }

    private static int softwareRotation(CameraCharacteristics info) {
        Integer mount = info.get(CameraCharacteristics.SENSOR_ORIENTATION);
        int degrees = mount == null ? 0 : (mount + 270) % 360;
        Integer rotation = scalerRotation(info, degrees);
        return rotation != null && rotation != CaptureRequest.SCALER_ROTATE_AND_CROP_NONE ? 0 : degrees;
    }

    private static Size recordingSourceSize(CameraCharacteristics info, Size[] sizes, Size wanted) {
        return sourceSize(wanted, softwareRotation(info), sizes);
    }

    // The size of the continuous (repeating) stream, as opposed to the still burst's: the
    // profile's video formats are advertised from it, never from the still size. Check the
    // standard recording sizes directly, independently of the display and of the viewfinder's
    // crop heuristic. Eligibility checks the actual reader selected by frameSize: UHD therefore
    // needs a real turned source after a software quarter-turn, never a landscape crop enlarged
    // back into the recording pool. UHD is left out on memory-constrained phones. The preview
    // size remains the conservative fallback for a camera with none of the standard sizes.
    private static Size videoSize(Context context, CameraCharacteristics info, Size[] sizes) {
        Size[] standard = {new Size(3840, 2160), new Size(1920, 1080), new Size(1280, 720)};
        boolean constrained = constrainedMemory(context);
        for (Size size : standard) {
            if (constrained && size.equals(standard[0])) continue;
            Size reader = recordingSourceSize(info, sizes, size);
            if (reader != null && recordingSizeAt(info, sizes, reader, 34000000L)) return size;
        }
        return previewSize(context, sizes);
    }

    // The largest standard YUV size to offer for 60 fps on this camera. Conclusive metadata or
    // a previously measured good stream makes a confirmed choice. Incomplete metadata can only
    // make a provisional trial: the Xiaomi 14 Pro lists 33.3 ms and 30 fps ranges although its
    // 1080p60 stream works. A rejection or measured underdelivery is persisted per camera id and
    // actual reader size, so that combination is not offered by the next inventory preparation.
    private static boolean video60Eligible(Context context, String id, CameraCharacteristics info,
                                           Size[] sizes, Size size) {
        Size reader = recordingSourceSize(info, sizes, size);
        return reader != null && recordingSizeAt(info, sizes, reader, 34000000L)
                && !highRateSetContains(context, HIGH_RATE_REJECTED, id, reader);
    }

    private static Size video60Size(Context context, String id, CameraCharacteristics info, Size[] sizes) {
        for (Size size : new Size[]{new Size(1920, 1080), new Size(1280, 720)})
            if (video60Eligible(context, id, info, sizes, size)) return size;
        return null;
    }

    private static String highRateKey(String id, Size size) {
        return id + "@" + size.getWidth() + "x" + size.getHeight();
    }

    private static boolean highRateSetContains(Context context, String preference, String id, Size size) {
        SharedPreferences prefs = context.getSharedPreferences("panel", Context.MODE_PRIVATE);
        return prefs.getStringSet(preference, java.util.Collections.emptySet()).contains(highRateKey(id, size));
    }

    private static boolean highRateConfirmed(Context context, String id, CameraCharacteristics info, Size size) {
        if (size == null) return false;
        if (highRateSetContains(context, HIGH_RATE_CONFIRMED, id, size)) return true;
        Range<Integer> ae = selectFpsRange(info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES), 60);
        StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Range<Integer> highSpeed = selectFpsRange(map == null ? null : map.getHighSpeedVideoFpsRanges(), 60);
        return (ae != null || highSpeed != null) && recordingSizeAt(info, sizeArray(size), size, 17000000L);
    }

    private static Size[] sizeArray(Size size) {
        return new Size[]{size};
    }

    private static void rejectHighRate(Context context, String id, Size size) {
        if (id == null || size == null) return;
        String key = highRateKey(id, size);
        SharedPreferences prefs = context.getSharedPreferences("panel", Context.MODE_PRIVATE);
        java.util.Set<String> rejected = new java.util.HashSet<>(
                prefs.getStringSet(HIGH_RATE_REJECTED, java.util.Collections.emptySet()));
        if (!rejected.add(key)) return;
        java.util.Set<String> confirmed = new java.util.HashSet<>(
                prefs.getStringSet(HIGH_RATE_CONFIRMED, java.util.Collections.emptySet()));
        confirmed.remove(key);
        java.util.Set<String> slow = new java.util.HashSet<>(
                prefs.getStringSet(HIGH_RATE_SLOW, java.util.Collections.emptySet()));
        slow.remove(key);
        prefs.edit().putStringSet(HIGH_RATE_REJECTED, rejected).putStringSet(HIGH_RATE_CONFIRMED, confirmed)
                .putStringSet(HIGH_RATE_SLOW, slow).apply();
        Log.w("iDroidCamera", "60 fps rejected for " + key + "; the next inventory omits it");
    }

    private static void confirmHighRate(Context context, String id, Size size) {
        if (id == null || size == null || highRateSetContains(context, HIGH_RATE_REJECTED, id, size)) return;
        SharedPreferences prefs = context.getSharedPreferences("panel", Context.MODE_PRIVATE);
        java.util.Set<String> confirmed = new java.util.HashSet<>(
                prefs.getStringSet(HIGH_RATE_CONFIRMED, java.util.Collections.emptySet()));
        java.util.Set<String> slow = new java.util.HashSet<>(
                prefs.getStringSet(HIGH_RATE_SLOW, java.util.Collections.emptySet()));
        boolean hadSlow = slow.remove(highRateKey(id, size));
        if (confirmed.add(highRateKey(id, size)) || hadSlow)
            prefs.edit().putStringSet(HIGH_RATE_CONFIRMED, confirmed).putStringSet(HIGH_RATE_SLOW, slow).apply();
    }

    private static void requireVideoOnly(Context context, String id, Size size) {
        if (id == null || size == null) return;
        SharedPreferences prefs = context.getSharedPreferences("panel", Context.MODE_PRIVATE);
        java.util.Set<String> required = new java.util.HashSet<>(
                prefs.getStringSet(HIGH_RATE_VIDEO_ONLY, java.util.Collections.emptySet()));
        if (required.add(highRateKey(id, size))) {
            prefs.edit().putStringSet(HIGH_RATE_VIDEO_ONLY, required).apply();
            Log.i("iDroidCamera", "60 fps requires video alone for " + highRateKey(id, size));
        }
    }

    private static void clearVideoOnlyRequirement(Context context, String id, Size size) {
        if (id == null || size == null) return;
        SharedPreferences prefs = context.getSharedPreferences("panel", Context.MODE_PRIVATE);
        java.util.Set<String> required = new java.util.HashSet<>(
                prefs.getStringSet(HIGH_RATE_VIDEO_ONLY, java.util.Collections.emptySet()));
        if (required.remove(highRateKey(id, size)))
            prefs.edit().putStringSet(HIGH_RATE_VIDEO_ONLY, required).apply();
    }

    // A low-rate window is only a performance fallback, not proof that the mode is impossible.
    // A full-resolution still output can limit a paired session although video alone sustains
    // 60 fps: recover immediately, but owe the actual reader a video-only trial on a fresh
    // connection. Only video-only sessions update persistent suspicion/rejection history.
    private void noteHighRateUnderdelivery(Client client, int fps) {
        if (fps != 60) return;
        String id = highRateSource(client);
        if (id == null || client.rateSize == null) return;
        if (pairedFailureNotVideoProof(client)) {
            videoOnlyRateTrials.add(highRateKey(id, client.rateSize));
            Log.w("iDroidCamera", "paired Camera2 outputs underdelivered; "
                    + "video alone will be measured on the next connection");
            return;
        }
        SharedPreferences prefs = activity.getSharedPreferences("panel", Context.MODE_PRIVATE);
        if (highRateSetContains(activity, HIGH_RATE_SLOW, id, client.rateSize)) {
            rejectHighRate(activity, id, client.rateSize);
            return;
        }
        java.util.Set<String> slow = new java.util.HashSet<>(
                prefs.getStringSet(HIGH_RATE_SLOW, java.util.Collections.emptySet()));
        slow.add(highRateKey(id, client.rateSize));
        prefs.edit().putStringSet(HIGH_RATE_SLOW, slow).apply();
    }

    private static Range<Integer> supportedFpsRange(CameraCharacteristics info, int fps) {
        Range<Integer> best = selectFpsRange(info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES), fps);
        // High-speed video is advertised separately where the phone exposes it. Where neither
        // list contains the requested rate, try the fixed range and let configureSession's
        // 30 fps fallback handle a rejection; metadata on the Xiaomi 14 Pro stops at 30 fps.
        StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Range<Integer> highSpeed = selectFpsRange(map == null ? null : map.getHighSpeedVideoFpsRanges(), fps);
        if (highSpeed != null && (best == null || highSpeed.getLower() > best.getLower())) best = highSpeed;
        return best != null ? best : new Range<>(fps, fps);
    }

    private static Range<Integer> selectFpsRange(Range<Integer>[] ranges, int fps) {
        Range<Integer> best = null;
        if (ranges == null) return null;
        for (Range<Integer> range : ranges) {
            if (range == null || range.getUpper() != fps || range.getLower() > fps) continue;
            if (range.getLower() == fps) return range;
            if (best == null || range.getLower() > best.getLower()) best = range;
        }
        return best;
    }

    private static boolean recordingSizeAt(CameraCharacteristics info, Size[] sizes, Size wanted,
                                           long maxFrameDurationNs) {
        StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map == null || sizes == null) return false;
        for (Size size : sizes) {
            if (!size.equals(wanted)) continue;
            long min = map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, size);
            if (min > 0 && min <= maxFrameDurationNs) return true;
        }
        return false;
    }

    private static void putStreamSizes(Context context, JSONObject lens, String id,
                                       CameraCharacteristics info, Size[] sizes) throws JSONException {
        Size video = videoSize(context, info, sizes);
        if (video != null) lens.put("videoWidth", video.getWidth()).put("videoHeight", video.getHeight());
        Size sixty = video60Size(context, id, info, sizes);
        if (sixty != null) {
            lens.put("video60Width", sixty.getWidth()).put("video60Height", sixty.getHeight());
            Size reader = recordingSourceSize(info, sizes, sixty);
            lens.put("video60Confirmed", highRateConfirmed(context, id, info, reader));
        }
        // Independent eligibility, not a maximum that would recreate a rejected smaller mode.
        lens.put("video60_720", video60Eligible(context, id, info, sizes, new Size(1280, 720)));
        lens.put("video60_1080", video60Eligible(context, id, info, sizes, new Size(1920, 1080)));
    }

    private static boolean constrainedMemory(Context context) {
        ActivityManager am = context.getSystemService(ActivityManager.class);
        if (am == null) return false;
        ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(info);
        // 8 GB phones expose ~7.3–7.8 GiB totalMem; 12 GB+ phones expose >10.5 GiB.
        return info.totalMem > 0 && info.totalMem <= 9L * 1024 * 1024 * 1024;
    }

    private static Size stillSize(Context context, CameraCharacteristics info, Size[] sizes) {
        // On 8 GB devices, pairing a 12 MP YUV_420_888 burst stream with preview causes
        // Android's camera HAL (DMA-BUF/ISP rings), ImageReader, and guest pixel-buffer
        // pools to spike hundreds of megabytes and trigger Android LMK seconds after
        // opening Camera. Reuse the preview stream for stills on 8 GB phones, falling
        // back to the smallest valid YUV size if no preview size fits the display.
        if (constrainedMemory(context)) {
            Size preview = previewSize(context, sizes);
            if (preview != null) return preview;
            return selectSmallestSize(sizes, 4096, 3072);
        }
        int[] caps = info.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (caps != null) {
            for (int cap : caps)
                if (cap == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE)
                    return selectSize(sizes, 4096, 3072);
        }
        return previewSize(context, sizes);
    }

    static Size selectSmallestSize(Size[] sizes, int maxLongSide, int maxShortSide) {
        Size best = null;
        long bestArea = Long.MAX_VALUE;
        for (Size size : sizes) {
            int w = size.getWidth(), h = size.getHeight();
            long longSide = Math.max(w, h), shortSide = Math.min(w, h);
            if (((w | h) & 1) != 0 || longSide > maxLongSide || shortSide > maxShortSide) continue;
            long area = (long) w * h;
            if (area < bestArea) {
                best = size;
                bestArea = area;
            }
        }
        return best;
    }

    // Prefer pixels that survive the guest sensor's 4:3 crop within the stream's budget.
    static Size selectSize(Size[] sizes, int maxLongSide, int maxShortSide) {
        Size best = null;
        long bestUsable = 0, bestArea = Long.MAX_VALUE;
        for (Size size : sizes) {
            int w = size.getWidth(), h = size.getHeight();
            long area = (long) w * h;
            long longSide = Math.max(w, h), shortSide = Math.min(w, h);
            if (((w | h) & 1) != 0 || longSide > maxLongSide || shortSide > maxShortSide) continue;
            long usable = Math.min(longSide, shortSide * 4 / 3) * Math.min(shortSide, longSide * 3 / 4);
            if (usable > bestUsable || (usable == bestUsable && area < bestArea)) {
                best = size;
                bestUsable = usable;
                bestArea = area;
            }
        }
        return best;
    }

    /**
     * The lowest CONTROL_ZOOM_RATIO of a camera whose range goes below 1x (a logical camera that
     * switches to its ultrawide lens there, as the S24 Ultra's back camera does at 0.6x), or null.
     */
    /** Diagonal of a sensor, millimetres. */
    private static double sensorDiagonal(SizeF sensor) {
        return Math.hypot(sensor.getWidth(), sensor.getHeight());
    }

    /** The first back camera with a focal length and sensor size: the wide reference (1x). */
    private static CameraCharacteristics wideReference(CameraManager manager) throws CameraAccessException {
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics c;
            try {
                c = manager.getCameraCharacteristics(id);
            } catch (IllegalArgumentException e) {
                continue; // the camera disappeared after getCameraIdList()
            }
            Integer facing = c.get(CameraCharacteristics.LENS_FACING);
            if (facing == null || facing != CameraCharacteristics.LENS_FACING_BACK) continue;
            float[] f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            SizeF s = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
            if (f != null && f.length > 0 && f[0] > 0 && s != null && s.getWidth() > 0 && s.getHeight() > 0)
                return c;
        }
        return null;
    }

    /**
     * How many times narrower the telephoto lens's field of view is than the wide camera's, as
     * optics give it: focal length over sensor diagonal for each, or 0 where not readable.
     */
    private static double telephotoOpticalZoom(CameraManager manager, CameraCharacteristics tele)
            throws CameraAccessException {
        float[] tf = tele.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        SizeF ts = tele.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (tf == null || tf.length == 0 || tf[0] <= 0 || ts == null || ts.getWidth() <= 0 || ts.getHeight() <= 0)
            return 0;
        CameraCharacteristics wide = wideReference(manager);
        if (wide == null) return 0;
        float[] wf = wide.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        SizeF ws = wide.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (wf == null || wf.length == 0 || wf[0] <= 0 || ws == null || ws.getWidth() <= 0 || ws.getHeight() <= 0)
            return 0;
        return (tf[0] / sensorDiagonal(ts)) / (wf[0] / sensorDiagonal(ws));
    }

    /** The vendor's 35mm-equivalent focal length (a private tag, e.g. com.xiaomi.sensor.info.focalLength35mm). */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Float focalLength35mm(CameraCharacteristics info) {
        for (CameraCharacteristics.Key<?> key : info.getKeys()) {
            String name;
            try {
                name = key.getName();
            } catch (RuntimeException e) {
                continue;
            }
            if (name == null || !name.endsWith("sensor.info.focalLength35mm")) continue;
            try {
                Object v = info.get((CameraCharacteristics.Key) key);
                if (v instanceof float[] && ((float[]) v).length > 0) return ((float[]) v)[0];
                if (v instanceof Float) return (Float) v;
            } catch (RuntimeException e) {
                // not readable: keep looking
            }
        }
        // Vendor tags are not always listed by getKeys(); ask for the known 35mm-equivalent
        // key by name. Why this fallback exists: on the Xiaomi 14 Pro the standard metadata
        // (focal length over sensor diagonal, against the wide's) puts the telephoto at
        // 2.835x, while Xiaomi's private 35 mm-equivalent tags report 75 mm against the
        // wide's 23 mm — the 3.2x step Xiaomi's own camera shows. The guest's zoom step
        // follows that vendor figure and the stream is cropped to match (telephotoCropZoom);
        // without the tag the step and the image would disagree.
        for (String name : new String[] {"com.xiaomi.sensor.info.focalLength35mm"}) {
            try {
                CameraCharacteristics.Key<float[]> key = new CameraCharacteristics.Key<>(name, float[].class);
                float[] v = info.get(key);
                if (v != null && v.length > 0 && v[0] > 0) return v[0];
            } catch (RuntimeException e) {
                // not this vendor's tag: next
            }
        }
        return null;
    }

    /**
     * The zoom step the Camera app shows for the telephoto, relative to the wide camera: the
     * vendor's 35mm-equivalent ratio where it reports one (rounded down to 0.1, as the vendor's
     * own camera shows it), else the optical zoom. The tele step can then be a crop of the
     * lens's native image (see {@link #telephotoCropZoom}).
     */
    private static double telephotoDisplayZoom(CameraManager manager, CameraCharacteristics tele)
            throws CameraAccessException {
        double optical = telephotoOpticalZoom(manager, tele);
        double base = optical;
        Float tf35 = focalLength35mm(tele);
        CameraCharacteristics wide = wideReference(manager);
        Float wf35 = wide != null ? focalLength35mm(wide) : null;
        if (tf35 != null && wf35 != null && tf35 > 0 && wf35 > 0) base = tf35.doubleValue() / wf35.doubleValue();
        else if (optical <= 0) return 0;
        return Math.floor(base * 10 + 1e-4) / 10;
    }

    /**
     * The zoom ratio for the telephoto so its image covers the display step above: the ratio of
     * that step to the lens's native optical zoom, or null where the lens already covers it.
     */
    private static Float telephotoCropZoom(CameraManager manager, CameraCharacteristics tele)
            throws CameraAccessException {
        double optical = telephotoOpticalZoom(manager, tele);
        double display = telephotoDisplayZoom(manager, tele);
        if (optical <= 0 || display <= 0) return null;
        float crop = (float) (display / optical);
        return crop > 1.001f && crop <= 10f ? crop : null;
    }

    static Float widestZoom(CameraCharacteristics info) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null;
        android.util.Range<Float> range = info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        if (range == null || range.getLower() == null || range.getLower() >= 0.95f) return null;
        return range.getLower();
    }

    private static final class Source {
        final String id;
        final CameraCharacteristics info;
        final Size[] sizes;
        final Size still;
        final Float zoom;

        Source(String id, CameraCharacteristics info, Size[] sizes, Size still, Float zoom) {
            this.id = id;
            this.info = info;
            this.sizes = sizes;
            this.still = still;
            this.zoom = zoom;
        }
    }

    // Use the same selection for fwprep's inventory and the live stream. At open, stop
    // on the requested lens. Keep the first rear source as fallback for a stale preference.
    private static CameraSelection<Source> sources(Context context, CameraManager manager,
            Request request, String fixedId) throws CameraAccessException {
        CameraSelection<Source> cameras = new CameraSelection<>(request);
        for (String id : manager.getCameraIdList()) {
            // A resumed connection cannot renegotiate sizes if a preference changed while away.
            if (fixedId != null && !fixedId.equals(id)) continue;
            CameraCharacteristics info;
            try {
                info = manager.getCameraCharacteristics(id);
            } catch (IllegalArgumentException e) {
                // This ID disappeared after getCameraIdList(). Keep any rear fallback
                // and check the remaining IDs for the requested lens.
                continue;
            }
            Integer facing = info.get(CameraCharacteristics.LENS_FACING);
            if (facing == null || (facing != CameraCharacteristics.LENS_FACING_FRONT &&
                                  facing != CameraCharacteristics.LENS_FACING_BACK)) continue;
            boolean front = facing == CameraCharacteristics.LENS_FACING_FRONT;
            Float zoom = !front && request != Request.BACK && request != Request.FRONT ? widestZoom(info) : null;
            if (!cameras.needs(front, zoom != null)) continue;
            Size[] sizes = yuvSizes(info);
            if (sizes == null) continue;
            Size still = stillSize(context, info, sizes);
            if (still == null) continue;
            cameras.add(new Source(id, info, sizes, still, zoom), front, zoom != null);
            if (cameras.complete()) break;
        }
        return cameras;
    }

    static JSONObject capabilities(Context context) throws CameraAccessException, JSONException {
        return capabilities(context, false);
    }

    /**
     * The lenses the guest's D27 profile is prepared for: the first front and back cameras, the
     * back camera at its widest zoom ratio as "Back Ultra Wide Camera" where one has that ratio
     * below 1x, and the telephoto physical camera where the phone has one and a direct open
     * proved it.
     */
    static JSONObject capabilities(Context context, boolean noUltraWide) throws CameraAccessException, JSONException {
        CameraManager manager = context.getSystemService(CameraManager.class);
        JSONObject lenses = new JSONObject();
        if (manager == null) return lenses;
        if (teleAdvertised == null) {
            // The last verified lens survives restarts and an inconclusive rediscovery.
            String saved = context.getSharedPreferences("panel", Context.MODE_PRIVATE).getString("telephoto_ids", "");
            String rejected = context.getSharedPreferences("panel", Context.MODE_PRIVATE).getString("telephoto_rejected", "");
            if (!rejected.isEmpty()) teleRejected.addAll(java.util.Arrays.asList(rejected.split(",")));
            if (!saved.isEmpty()) {
                // A saved id can be stale (another build, a ROM change, an id reassigned
                // to a wide lens): only what is still a telephoto is kept.
                java.util.List<String> valid = new java.util.ArrayList<>();
                for (String id : saved.split(",")) {
                    if (teleRejected.contains(id)) continue; // a definite refusal is final
                    try {
                        CameraCharacteristics c = manager.getCameraCharacteristics(id);
                        Integer f = c.get(CameraCharacteristics.LENS_FACING);
                        if (f != null && f == CameraCharacteristics.LENS_FACING_BACK && yuvSizes(c) != null
                                && telephotoOpticalZoom(manager, c) > 1.4)
                            valid.add(id);
                    } catch (CameraAccessException | IllegalArgumentException e) {
                        // stale: dropped
                    }
                }
                if (!valid.isEmpty()) teleVerifiedSaved = valid;
            }
        }
        CameraSelection<Source> cameras = sources(context, manager, Request.INVENTORY, null);
        if (cameras.front != null) lenses.put("Front Camera", lens(context, cameras.front, false));
        if (cameras.back != null) lenses.put("Back Camera", lens(context, cameras.back, true));
        if (!noUltraWide && cameras.wide != null) {
            CameraCharacteristics info = cameras.wide.info;
            Size still = cameras.wide.still;
            float[] focal = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            Float zoom = cameras.wide.zoom;
            // The logical camera's stream at its widest zoom: its size, and a focal length
            // scaled by the ratio. Aperture, pixel size and focus are the ultra wide sensor's
            // own where Camera2 names it (the widest of the physical cameras), else left out
            // rather than taken from the wide lens.
            JSONObject wide = new JSONObject();
            wide.put("width", still.getWidth()).put("height", still.getHeight());
            putStreamSizes(context, wide, cameras.wide.id + "#ultra", info, cameras.wide.sizes);
            if (focal != null && focal.length > 0) wide.put("FocalLength", focal[0] * zoom);
            wide.put("DisplayZoom", zoom);
            CameraCharacteristics ultra = widestPhysical(manager, info);
            if (ultra != null) {
                float[] uApertures = ultra.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
                SizeF uPhysical = ultra.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
                Size uPixels = ultra.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
                Float uFocus = ultra.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
                if (uPhysical != null && uPixels != null && uPixels.getWidth() > 0)
                    wide.put("PixelSize", 1000.0 * uPhysical.getWidth() / uPixels.getWidth());
                if (uApertures != null && uApertures.length > 0) wide.put("LensFNumber", uApertures[0]);
                if (uFocus != null) wide.put("hasAutoFocus", uFocus > 0);
            }
            lenses.put(ULTRA_WIDE, wide);
        }
        JSONObject telephoto = telephotoLens(context, manager);
        if (telephoto != null) lenses.put(TELEPHOTO, telephoto);
        if (teleVerifiedSaved != null) {
            context.getSharedPreferences("panel", Context.MODE_PRIVATE).edit()
                    .putString("telephoto_ids", String.join(",", teleVerifiedSaved))
                    .putString("telephoto_rejected", String.join(",", teleRejected)).apply();
        }
        return lenses;
    }

    private static JSONObject lens(Context context, Source source, boolean back) throws JSONException {
        CameraCharacteristics info = source.info;
        Size still = source.still;
        JSONObject lens = new JSONObject();
        lens.put("width", still.getWidth()).put("height", still.getHeight());
        putStreamSizes(context, lens, source.id + (back ? "#back" : "#front"), info, source.sizes);
        float[] focal = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        float[] apertures = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
        SizeF physical = info.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        Size pixels = info.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
        if (physical != null && pixels != null && pixels.getWidth() > 0)
            lens.put("PixelSize", 1000.0 * physical.getWidth() / pixels.getWidth());
        if (focal != null && focal.length > 0) lens.put("FocalLength", focal[0]);
        if (apertures != null && apertures.length > 0) lens.put("LensFNumber", apertures[0]);
        Float focus = info.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        if (focus != null) lens.put("hasAutoFocus", focus > 0);
        if (back) lens.put("DisplayZoom", 1.0);
        return lens;
    }

    /**
     * The phone's telephoto candidates, narrowest field of view first, each verified by a
     * direct open. Every enumerated back camera is a candidate (it can be opened directly),
     * plus every logical camera's physical ids on API 28+ (a physical-only id may still open
     * directly, as on Xiaomi, where the logical camera containing the telephoto is not exposed
     * to third-party apps; where it cannot, the next candidate is tried). Ranking uses the
     * sensor-normalized optical zoom, never a raw millimetre cutoff: the same focal length
     * means different fields of view on different sensor sizes.
     */
    private static List<String> telephotoCandidates(CameraManager manager) throws CameraAccessException {
        java.util.Set<String> candidates = new java.util.LinkedHashSet<>();
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics info;
            try {
                info = manager.getCameraCharacteristics(id);
            } catch (IllegalArgumentException e) {
                continue; // the camera disappeared after getCameraIdList()
            }
            Integer facing = info.get(CameraCharacteristics.LENS_FACING);
            if (facing == null || facing != CameraCharacteristics.LENS_FACING_BACK) continue;
            candidates.add(id);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
                candidates.addAll(info.getPhysicalCameraIds());
        }
        // On Xiaomi the logical camera holding the telephoto is not exposed to third-party
        // apps, and getPhysicalCameraIds can be empty there too: probe the small numeric
        // ids as well. A candidate that is not readable or not a telephoto drops out below.
        for (int i = 0; i <= 9; i++) candidates.add(String.valueOf(i));
        List<String> ranked = new ArrayList<>();
        java.util.Map<String, Double> zooms = new java.util.HashMap<>();
        for (String id : candidates) {
            try {
                CameraCharacteristics c = manager.getCameraCharacteristics(id);
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                if (facing == null || facing != CameraCharacteristics.LENS_FACING_BACK) continue;
                if (yuvSizes(c) == null) continue;
                double zoom = telephotoOpticalZoom(manager, c);
                if (zoom > 1.4 && !teleRejected.contains(id)) {
                    zooms.put(id, zoom);
                    ranked.add(id);
                }
            } catch (CameraAccessException | IllegalArgumentException e) {
                // not readable: not this one
            }
        }
        ranked.sort((a, b) -> Double.compare(zooms.get(b), zooms.get(a)));
        // A physical-only id may be readable yet impossible to open directly. The inventory
        // advertises only sources a direct open proved (or enumerated cameras, always
        // openable); a probe that cannot answer (no permission yet, a busy camera, a timeout)
        // keeps the candidate for opening later without advertising it, so contention never
        // costs the lens for good.
        java.util.Set<String> enumerated = new java.util.HashSet<>(java.util.Arrays.asList(manager.getCameraIdList()));
        List<String> verified = new ArrayList<>();
        for (String id : ranked) {
            if (teleRejected.contains(id)) continue;
            if (enumerated.contains(id)) {
                verified.add(id);
                continue;
            }
            Boolean usable = probeOpenable(manager, id);
            if (usable == Boolean.FALSE) {
                teleRejected.add(id);
                if (teleVerifiedSaved != null)
                    teleVerifiedSaved = new ArrayList<>(teleVerifiedSaved);
                if (teleAdvertised != null)
                    teleAdvertised = new ArrayList<>(teleAdvertised);
                if (teleVerifiedSaved != null) teleVerifiedSaved.remove(id);
                if (teleAdvertised != null) teleAdvertised.remove(id);
                Log.i("iDroidCamera", "telephoto candidate " + id + " cannot be opened directly; left out");
                continue;
            }
            if (usable == Boolean.TRUE) verified.add(id);
        }
        // Only verified ids are advertised or persisted. Permission still pending means the
        // lens is not in this boot's inventory; a later discovery verifies it. Temporary
        // contention keeps the last verified list. A definite refusal is remembered, so a
        // rejected id never comes back.
        if (!verified.isEmpty() || teleVerifiedSaved == null) teleVerifiedSaved = verified;
        teleAdvertised = verified;
        if (teleAdvertised.isEmpty()) teleAdvertised = teleVerifiedSaved;
        return teleAdvertised;
    }

    /** The candidates the last discovery verified by a direct open; opening the guest's
     * camera uses this list without probing again (probing would contend with the guest). */
    private static volatile List<String> teleAdvertised;
    /** Only the verified subset is persisted, never a tentative one. */
    private static volatile List<String> teleVerifiedSaved;
    private static final java.util.Set<String> teleRejected = new java.util.HashSet<>();

    /** Whether Camera2 lets this app open the camera directly, or null where it cannot be
     * told (no permission yet, a busy camera, a timed-out probe). */
    private static Boolean probeOpenable(CameraManager manager, String id) {
        final CountDownLatch done = new CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicBoolean opened = new java.util.concurrent.atomic.AtomicBoolean(false);
        final CameraDevice[] openedDevice = new CameraDevice[1];
        try {
            manager.openCamera(id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice device) {
                    openedDevice[0] = device;
                    opened.set(true);
                    device.close();
                    done.countDown();
                }
                @Override public void onDisconnected(CameraDevice device) { device.close(); done.countDown(); }
                @Override public void onError(CameraDevice device, int error) {
                    openedDevice[0] = device;
                    device.close();
                    done.countDown();
                }
            }, probeHandler());
            if (!done.await(2, TimeUnit.SECONDS)) return null;
            if (opened.get()) return true;
            // Any Camera2 error is temporary (in use, disabled, a service restart):
            // none of them proves the id cannot open, so none is a rejection.
            return null;
        } catch (IllegalArgumentException e) {
            return false; // the platform itself refuses a direct open: definitive
        } catch (SecurityException e) {
            return null; // no camera permission yet: not a refusal
        } catch (CameraAccessException e) {
            return null; // busy or otherwise undecided: try again at the next discovery
        } catch (InterruptedException e) {
            return null;
        } finally {
            if (openedDevice[0] != null) openedDevice[0].close(); // a late open must not leak
        }
    }

    /** One looper for every probe, for the process's lifetime: a timed-out probe never
     * shuts down the thread a late open's callback still needs. */
    private static HandlerThread probeThread;

    private static synchronized Handler probeHandler() {
        if (probeThread == null) {
            probeThread = new HandlerThread("iDroidCameraProbe");
            probeThread.start();
        }
        return new Handler(probeThread.getLooper());
    }

    private static String telephotoPhysicalId(CameraManager manager) throws CameraAccessException {
        List<String> candidates = telephotoCandidates(manager);
        return candidates.isEmpty() ? null : candidates.get(0);
    }

    /**
     * The "Back Telephoto Camera" lens from the telephoto physical camera's own characteristics,
     * or null where the phone has none. Opened by physical id, no zoom ratio is involved.
     */
    private static JSONObject telephotoLens(Context context, CameraManager manager)
            throws CameraAccessException, JSONException {
        String id = telephotoPhysicalId(manager);
        Log.i("iDroidCamera", "telephotoLens physical id=" + id);
        if (id == null) return null;
        CameraCharacteristics info;
        try {
            info = manager.getCameraCharacteristics(id);
        } catch (IllegalArgumentException e) {
            return null; // the telephoto disappeared after discovery
        }
        Size[] sizes = yuvSizes(info);
        if (sizes == null) return null;
        Size still = stillSize(context, info, sizes);
        if (still == null) return null;
        JSONObject lens = new JSONObject();
        lens.put("width", still.getWidth()).put("height", still.getHeight());
        putStreamSizes(context, lens, id + "#tele", info, sizes);
        float[] focal = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        float[] apertures = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
        SizeF physical = info.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        Size pixels = info.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
        Float focus = info.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        if (focal != null && focal.length > 0) lens.put("FocalLength", focal[0]);
        if (apertures != null && apertures.length > 0) lens.put("LensFNumber", apertures[0]);
        if (physical != null && pixels != null && pixels.getWidth() > 0)
            lens.put("PixelSize", 1000.0 * physical.getWidth() / pixels.getWidth());
        if (focus != null) lens.put("hasAutoFocus", focus > 0);
        double display = telephotoDisplayZoom(manager, info);
        if (display > 0) lens.put("DisplayZoom", display);
        double optical = telephotoOpticalZoom(manager, info);
        if (optical > 0) lens.put("OpticalZoom", optical);
        return lens;
    }

    /**
     * The physical camera behind a logical one with the shortest focal length, shorter than the
     * logical camera's own: its ultra wide sensor. Null where Camera2 names none (API < 28, a
     * camera that is not logical, or no physical camera wider than the logical one).
     */
    private static CameraCharacteristics widestPhysical(CameraManager manager, CameraCharacteristics logical) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null;
        float[] own = logical.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        float best = own != null && own.length > 0 ? own[0] : Float.MAX_VALUE;
        CameraCharacteristics widest = null;
        for (String id : logical.getPhysicalCameraIds()) {
            try {
                CameraCharacteristics c = manager.getCameraCharacteristics(id);
                float[] f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                if (f != null && f.length > 0 && f[0] < best) {
                    best = f[0];
                    widest = c;
                }
            } catch (CameraAccessException | IllegalArgumentException e) {
                // not readable: not this one
            }
        }
        return widest;
    }

    private static Integer scalerRotation(CameraCharacteristics info, int degrees) {
        if (degrees == 0 || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null;
        int[] modes = info.get(CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES);
        if (modes == null) return null;
        int wanted = degrees == 90 ? CaptureRequest.SCALER_ROTATE_AND_CROP_90
                : degrees == 180 ? CaptureRequest.SCALER_ROTATE_AND_CROP_180 : CaptureRequest.SCALER_ROTATE_AND_CROP_270;
        for (int mode : modes) if (mode == wanted) return mode;
        return CaptureRequest.SCALER_ROTATE_AND_CROP_NONE;
    }

    private CaptureRequest request(int template, Surface target, int fps) throws CameraAccessException {
        CaptureRequest.Builder builder = camera.createCaptureRequest(template);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cameraRotation != null)
            builder.set(CaptureRequest.SCALER_ROTATE_AND_CROP, cameraRotation);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && zoomRatio != null)
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio);
        if (fps > 30) {
            Range<Integer> range = supportedFpsRange(sourceInfo, fps);
            if (range != null) builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range);
        }
        // Above 30 fps the HAL sharpens a single frame's noise into bright rims (at 30 fps it
        // sharpens a picture denoised over several frames): ask for the frame unsharpened and
        // let the guest add a mild sharpening. A still keeps the camera's own.
        if (fps > 30 && template != CameraDevice.TEMPLATE_STILL_CAPTURE)
            builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF);
        if (torchOn) builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH);
        builder.addTarget(target);
        return builder.build();
    }

    private void startPreview(Client client, Source source) {
        try {
            OutputStream out = client.socket.getOutputStream();
            // A display mode that changed meanwhile would choose other sizes than the guest has.
            Size still = client.sentStill != null ? client.sentStill : source.still;
            Size preview = client.sentPreview != null ? client.sentPreview
                    : frameSize(client.wanted, copyRotation, source.sizes, previewSize(activity, source.sizes));
            if (preview == null && isUhd(client.wanted))
                throw new IllegalArgumentException("No native UHD source for the selected camera");
            if (preview == null) preview = still;
            client.videoOnlyRateTrial = false;
            boolean videoOnly = false;
            if (client.sentPreview == null && client.fps > 30) {
                String id = highRateSource(client);
                if (id != null) {
                    String key = highRateKey(id, preview);
                    client.videoOnlyRateTrial = videoOnlyRateTrials.remove(key);
                    videoOnly = client.videoOnlyRateTrial
                            || highRateSetContains(activity, HIGH_RATE_VIDEO_ONLY, id, preview);
                }
            }
            reader = makeReader(client, out, preview, 0);
            client.rateSize = new Size(reader.getWidth(), reader.getHeight());
            if (client.videoOnlyRateTrial)
                Log.w("iDroidCamera", "trying video alone after a paired stream underdelivered");
            else if (videoOnly)
                Log.i("iDroidCamera", "using video alone for confirmed high-rate capture");
            if (!still.equals(preview) && !videoOnly)
                stillReader = makeReader(client, out, still, 1);
            try { configureSession(client); }
            catch (IllegalArgumentException e) {
                // A synchronous high-rate rejection gets the same 30 fps retry as a later
                // rate change; only an ordinary paired-stream failure drops the still reader.
                if (!retryConfigurationFailure(client, client.fps, e)) {
                    if (stillReader != null) retryPreviewOnly(client);
                    else lose();
                }
            }
        } catch (IOException | CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            Log.w("iDroidCamera", "Preview configuration failed", e);
            // The camera went while it was being set up, or the guest's end failed.
            if (e instanceof CameraAccessException || e instanceof IllegalStateException) lose();
            else disconnect(client.socket);
        }
    }

    // Called by this high-rate configuration's capture callback, with the camera's sensor
    // timestamp. It deliberately measures camera delivery, not socket-write completion: a
    // downstream stall or a failed write must not become a persistent capability verdict.
    private void noteHighRateFrame(Client client, int opened, int config, int fps, long timestamp) {
        if (current != client || activeClient != client || fps <= 30 || client.fps != fps
                || client.rateGeneration != opened || client.rateConfig != config) return;
        if (timestamp <= 0) timestamp = SystemClock.elapsedRealtimeNanos();
        if (client.rateWindowStart == 0) client.rateWindowStart = timestamp;
        client.rateWindowFrames++;
        long windowNs = timestamp - client.rateWindowStart;
        if (client.rateDowngrading || windowNs < 1500000000L) return;
        long frames = client.rateWindowFrames;
        long windowMs = windowNs / 1000000L;
        if (frames * 4000000000L < (long) fps * 3 * windowNs) {
            client.rateDowngrading = true;
            Log.w("iDroidCamera", "Camera2 delivered " + frames + " frames in " + windowMs
                    + " ms at " + fps + " fps; retrying at 30");
            noteHighRateUnderdelivery(client, fps);
            applyFps(client, 30);
            return;
        }
        if (!client.rateConfirmed) {
            client.rateConfirmed = true;
            String id = highRateSource(client);
            if (id != null) {
                confirmHighRate(activity, id, client.rateSize);
                if (client.rateSize != null) {
                    videoOnlyRateTrials.remove(highRateKey(id, client.rateSize));
                    if (pairedFailureNotVideoProof(client))
                        clearVideoOnlyRequirement(activity, id, client.rateSize);
                    else if (client.videoOnlyRateTrial)
                        requireVideoOnly(activity, id, client.rateSize);
                }
            }
        }
        client.rateWindowFrames = 0;
        client.rateWindowStart = timestamp;
    }

    private void configureSession(Client client) throws CameraAccessException {
        List<Surface> targets = new ArrayList<>();
        targets.add(reader.getSurface());
        if (stillReader != null) targets.add(stillReader.getSurface());
        final int fps = client.fps;
        final Range<Integer> rateRange = fps > 30 ? supportedFpsRange(sourceInfo, fps) : null;
        if (fps > 30 && rateRange == null) {
            // The guest or an old profile can still ask for a rate this camera cannot do.
            if (!retryAt30(client, fps, true))
                throw new IllegalArgumentException("No supported AE range for " + fps + " fps");
            return;
        }
        CaptureRequest preview = request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface(), fps);
        final int opened = generation;
        CameraCaptureSession.StateCallback callback = new CameraCaptureSession.StateCallback() {
            @Override public void onConfigured(CameraCaptureSession configured) {
                if (opened != generation || current != client || closed || paused) {
                    configured.close();
                    return;
                }
                session = configured;
                if (client.fps != fps) {
                    try {
                        session.close();
                        session = null;
                        configureSession(client);
                    } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) { lose(); }
                    return;
                }
                if (fps > 30) {
                    invalidateRateMeasurement(client);
                    client.rateGeneration = opened;
                }
                try {
                    ImageReader still = stillReader != null ? stillReader : reader;
                    boolean swap = copyRotation == 90 || copyRotation == 270;
                    ByteBuffer dimensions = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
                    for (ImageReader src : new ImageReader[]{reader, still})
                        dimensions.putInt(swap ? src.getHeight() : src.getWidth()).putInt(swap ? src.getWidth() : src.getHeight());
                    if (client.sentPreview == null) {
                        client.socket.getOutputStream().write(dimensions.array());
                        client.sentCameraId = camera.getId();
                        client.sentPreview = new Size(reader.getWidth(), reader.getHeight());
                        client.sentStill = new Size(still.getWidth(), still.getHeight());
                    }
                    Log.i("iDroidCamera", "Camera2 " + camera.getId() + " preview " + reader.getWidth() + "x" +
                          reader.getHeight() + " still " + still.getWidth() + "x" + still.getHeight() + " copy rotation " + copyRotation
                          + (zoomRatio == null ? "" : " zoom " + zoomRatio) + (fps > 30 ? " fps " + fps : "")
                          + (client.wanted == null ? "" : " asked " + client.wanted.getWidth() + "x" + client.wanted.getHeight()));
                    // Frames are flagged unsharpened once the camera says it switched its edge
                    // enhancement off: what the first capture result of this stream reports.
                    client.unsharpened = false;
                    final int rateToken = client.rateConfig;
                    CameraCaptureSession.CaptureCallback sharpening = fps > 30
                            ? new CameraCaptureSession.CaptureCallback() {
                        boolean answered; // camera handler only
                        @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest request,
                                                                TotalCaptureResult result) {
                            if (!answered) {
                                answered = true;
                                Integer edge = result.get(CaptureResult.EDGE_MODE);
                                boolean off = edge != null && edge == CaptureResult.EDGE_MODE_OFF;
                                if (off) client.unsharpened = true;
                                Log.i("iDroidCamera", "camera sharpening " + (off ? "off" : "left on (" + edge + ")")
                                        + " at " + fps + " fps");
                            }
                            Long timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP);
                            noteHighRateFrame(client, opened, rateToken, fps,
                                    timestamp != null ? timestamp : SystemClock.elapsedRealtimeNanos());
                        }
                    } : null;
                    activeCaptureCallback = sharpening;
                    configured.setRepeatingRequest(preview, activeCaptureCallback, handler);
                    drainStillRequests(client);
                    TorchLink.cameraStreaming(camera.getId(), torch);
                } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
                    if (!retryConfigurationFailure(client, fps, e)) lose();
                }
                catch (IOException e) { disconnect(client.socket); }
            }
            @Override public void onConfigureFailed(CameraCaptureSession failed) {
                if (opened != generation || current != client || closed || paused) return;
                if (client.fps != fps) {
                    // A newer rate superseded the failed configuration. Apply that latest rate
                    // without recording or falling back for the obsolete request.
                    try { configureSession(client); }
                    catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
                        if (!retryConfigurationFailure(client, client.fps, e)) lose();
                    }
                    return;
                }
                if (fps > 30 && client.fps == fps) {
                    if (!retryRejectedConfiguration(client, fps)) lose();
                    return;
                }
                try { retryPreviewOnly(client); }
                catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) { disconnect(client.socket); }
            }
        };
        // The frame-rate range is a session parameter on this HAL; the same keys go in the
        // request itself too, since a template request's own defaults would override them.
        if (fps > 30 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            List<OutputConfiguration> outputs = new ArrayList<>();
            for (Surface surface : targets) outputs.add(new OutputConfiguration(surface));
            SessionConfiguration configuration = new SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR, outputs, command -> handler.post(command), callback);
            CaptureRequest.Builder parameters = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            parameters.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, rateRange);
            configuration.setSessionParameters(parameters.build());
            camera.createCaptureSession(configuration);
        } else {
            camera.createCaptureSession(targets, callback, handler);
        }
    }

    // An established preview with a separate still reader cannot prove video-only high-rate
    // failure in place. Such a failure recovers at 30 without changing capability history.
    private boolean pairedFailureNotVideoProof(Client client) {
        return stillReader != null && client.sentPreview != null;
    }

    private enum RetryOutcome {
        NOT_ATTEMPTED, SUBMITTED, REJECTED, TRANSIENT
    }

    // Only a configuration-specific refusal may update capability history. Camera access and
    // lifecycle failures are transient, including when they happen after the still reader closed.
    private boolean retryConfigurationFailure(Client client, int fps, Exception failure) {
        if (!(failure instanceof IllegalArgumentException)) return false;
        return retryRejectedConfiguration(client, fps);
    }

    private boolean retryRejectedConfiguration(Client client, int fps) {
        RetryOutcome outcome = retryHighRatePreviewOnly(client, fps);
        if (outcome == RetryOutcome.SUBMITTED) return true;
        if (outcome == RetryOutcome.TRANSIENT) return false;
        if (outcome == RetryOutcome.NOT_ATTEMPTED && fps > 30 && client.fps == fps
                && pairedFailureNotVideoProof(client)) {
            String id = highRateSource(client);
            if (id != null && client.rateSize != null) {
                videoOnlyRateTrials.add(highRateKey(id, client.rateSize));
                Log.w("iDroidCamera", "paired high-rate request rejected; "
                        + "video alone will be tried on the next connection");
            }
        }
        boolean refusal = outcome == RetryOutcome.REJECTED || !pairedFailureNotVideoProof(client);
        return retryAt30(client, fps, refusal);
    }

    // A paired still/video rejection says nothing about video-only high-rate support. Before
    // dimensions are published, retry with the video reader alone at the requested rate; only
    // a rejection of that configuration itself may be recorded as a rate rejection.
    private RetryOutcome retryHighRatePreviewOnly(Client client, int fps) {
        if (fps <= 30 || client.fps != fps || stillReader == null || client.sentPreview != null)
            return RetryOutcome.NOT_ATTEMPTED;
        Log.w("iDroidCamera", "paired Camera2 outputs rejected; trying video alone at " + fps + " fps");
        try {
            retryPreviewOnly(client);
            return RetryOutcome.SUBMITTED;
        } catch (IllegalArgumentException e) {
            return RetryOutcome.REJECTED;
        } catch (CameraAccessException | IllegalStateException e) {
            return RetryOutcome.TRANSIENT;
        }
    }

    private void retryPreviewOnly(Client client) throws CameraAccessException {
        // A guest told of a larger still stream cannot take stills from the preview's.
        if (stillReader == null || (client.sentStill != null && !client.sentStill.equals(client.sentPreview))) {
            disconnect(client.socket);
            return;
        }
        stillReader.close();
        stillReader = null;
        configureSession(client);
    }

    private ImageReader makeReader(Client client, OutputStream out, Size size, int tag) {
        int width = size.getWidth(), height = size.getHeight(), rotation = copyRotation;
        int payload = 1 + Long.BYTES;
        CameraYuv yuv = new CameraYuv(width, height, rotation);
        // Still capture keeps one frame in flight, so 2 buffers suffice for the still reader;
        // 4 for the preview reader's queue.
        int maxImages = tag == 1 ? 2 : 4;
        // A frame is packed while the last ones are still on their way to the guest, so each
        // needs a buffer of its own: preview keeps five (four in flight at most, about 67 ms
        // at 60 fps), which rides out the guest's short stalls without dropping. UHD frames
        // are four times larger, so they keep four (133 ms at 30 fps) to bound Java heap use.
        int slots = tag == 1 ? 1 : (long) width * height > 1920L * 1080 ? 4 : 5;
        byte[][] frames = new byte[slots][];
        ByteBuffer[] headers = new ByteBuffer[slots];
        for (int i = 0; i < slots; i++) {
            frames[i] = new byte[payload + width * height * 3 / 2];
            frames[i][0] = (byte) tag;
            headers[i] = ByteBuffer.wrap(frames[i]).order(ByteOrder.LITTLE_ENDIAN);
        }
        ImageReader images = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, maxImages);
        images.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            private int free = (1 << slots) - 1;  // buffers neither in flight nor being packed
            // What became of the frames, and what the two steps of one took. Camera handler only.
            private int taken, dropped;
            private long packNs, packMax, writeNs, writeMax, reported = SystemClock.elapsedRealtime();

            @Override public void onImageAvailable(ImageReader source) {
                if (current != client || (source != reader && source != stillReader)) return;
                int slot = Integer.numberOfTrailingZeros(free);
                if (tag == 1 && slot >= slots) return;
                try (Image image = tag == 1 ? source.acquireNextImage() : source.acquireLatestImage()) {
                    // Always drain preview buffers, even while every buffer is with the sender.
                    if (image == null || slot >= slots) {
                        if (image != null && tag == 0) dropped++;
                        return;
                    }
                    retries = errors = 0;
                    free &= ~(1 << slot);
                    long start = SystemClock.elapsedRealtimeNanos();
                    headers[slot].putLong(1, image.getTimestamp());
                    Image.Plane[] planes = image.getPlanes();
                    Image.Plane y = planes[0], u = planes[1], v = planes[2];
                    yuv.copy(frames[slot], payload,
                            y.getBuffer(), y.getRowStride(), y.getPixelStride(),
                            u.getBuffer(), u.getRowStride(), u.getPixelStride(),
                            v.getBuffer(), v.getRowStride(), v.getPixelStride());
                    if (tag == 0) {
                        frames[slot][0] = 0;
                        if (client.pendingPreviewShots > 0) {
                            frames[slot][0] = 1;
                            client.pendingPreviewShots--;
                        }
                        // Bit 7: the camera left this frame unsharpened, for the guest to sharpen.
                        if (client.unsharpened) frames[slot][0] |= 0x80;
                    }
                    taken++;
                    long took = SystemClock.elapsedRealtimeNanos() - start;
                    packNs += took;
                    if (took > packMax) packMax = took;
                }
                byte[] frame = frames[slot];
                sender.post(() -> {
                    long start = SystemClock.elapsedRealtimeNanos();
                    try { out.write(frame); }
                    catch (IOException e) { disconnect(client.socket); }
                    long took = SystemClock.elapsedRealtimeNanos() - start;
                    handler.post(() -> {
                        free |= 1 << slot;
                        writeNs += took;
                        if (took > writeMax) writeMax = took;
                        if (tag == 1) onImageAvailable(source);
                        report();
                    });
                });
            }

            // Every second of a 60 fps stream, and any other second with a frame the guest never
            // got: how the frames went and which step was slow. Camera handler only.
            private void report() {
                long now = SystemClock.elapsedRealtime();
                boolean watched = tag == 0 && client.fps > 30;
                if ((!watched && dropped == 0) || now - reported < 1000) return;
                Log.i("iDroidCamera", "frames " + (taken + dropped) + ", dropped " + dropped
                        + ": packed in " + (taken > 0 ? packNs / taken / 1000 : 0) + " us (max " + packMax / 1000
                        + "), written in " + (taken > 0 ? writeNs / taken / 1000 : 0) + " us (max " + writeMax / 1000 + ")");
                taken = dropped = 0;
                packNs = packMax = writeNs = writeMax = 0;
                reported = now;
            }
        }, handler);
        return images;
    }

    private void captureStill(Client client) {
        if (current != client) return;
        client.deferredStills++;
        drainStillRequests(client);
    }

    private void drainStillRequests(Client client) {
        if (current != client || activeClient != client || session == null) return;
        while (client.deferredStills > 0) {
            client.deferredStills--;
            if (stillReader == null) {
                client.pendingPreviewShots++;
                continue;
            }
            try {
                CaptureRequest shot = request(CameraDevice.TEMPLATE_STILL_CAPTURE, stillReader.getSurface(), client.fps);
                session.capture(shot, new CameraCaptureSession.CaptureCallback() {
                    @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest req,
                                                          CaptureFailure failure) {
                        if (!paused && !lost) disconnect(client.socket);
                    }
                }, handler);
            } catch (CameraAccessException | IllegalStateException e) {
                lose();
                return;
            }
        }
    }

    private void setTorch(boolean on) {
        handler.post(() -> {
            if (session == null) return;
            if (torchOn != on) {
                torchOn = on;
                try {
                    session.setRepeatingRequest(
                            request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface(),
                                    activeClient != null ? activeClient.fps : 30),
                            // Replacing the request for the torch must not drop this
                            // configuration's capture callbacks and rate monitoring.
                            activeCaptureCallback, handler);
                } catch (CameraAccessException | IllegalStateException e) {
                    releaseCamera();  // or the reopening would undo a later request
                    lose();
                    return;
                }
            }
            TorchLink.cameraTorchSet(torch, torchOn);
        });
    }

    /** Camera handler only. The camera is gone or was not to be had: ask again shortly, and
     *  whenever Android says it is free. */
    private void lose() {
        lost = true;
        handler.removeCallbacks(retry);
        if (retries < LIMIT) handler.postDelayed(retry, 500L << retries++);
    }

    private void recover() {
        Client client = current;
        if (lost && !paused && !closed && client != null && errors < LIMIT) open(client);
    }

    private void releaseCameraIf(Client owner) {
        if (activeClient == owner) releaseCamera();
    }

    private void releaseCamera() {
        generation++;
        activeClient = null;
        torchOn = false;
        TorchLink.cameraClosed(torch);
        if (session != null) { session.close(); session = null; }
        activeCaptureCallback = null;
        if (camera != null) { camera.close(); camera = null; }
        sourceInfo = null;
        if (reader != null) { reader.close(); reader = null; }
        if (stillReader != null) { stillReader.close(); stillReader = null; }
    }

    private static void disconnect(LocalSocket peer) {
        try { peer.shutdownInput(); } catch (IOException ignored) {}
        try { peer.shutdownOutput(); } catch (IOException ignored) {}
    }

    /** The activity is out of sight: let Android's camera go, but keep the guest's connection.
     *  iOS does not reconnect a stream that is cut, and its preview stayed frozen. */
    void pause() {
        paused = true;
        Log.i("iDroidCamera", "paused, " + (current != null ? "iOS connected" : "no stream"));
        releaseNow();
    }

    void resume() {
        if (!paused && !lost) return;
        paused = false;
        lost = false;
        retries = errors = 0;
        Client client = current;
        Log.i("iDroidCamera", "resumed, " + (client != null ? "iOS connected" : "no stream"));
        if (client != null) startWhenAllowed(client);
    }

    private void releaseNow() {
        if (Thread.currentThread() == thread) {
            releaseCamera();
        } else {
            CountDownLatch released = new CountDownLatch(1);
            if (handler.post(() -> {
                try { releaseCamera(); }
                finally { released.countDown(); }
            })) {
                try { released.await(1, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        }
    }

    @Override public void close() {
        Client peer;
        synchronized (this) {
            closed = true;
            peer = current;
            current = null;
            for (LocalSocket encoder : encoders) disconnect(encoder);
        }
        if (peer != null) disconnect(peer.socket);
        try { listener.close(); } catch (IOException ignored) {}
        try { bound.close(); } catch (IOException ignored) {}
        path.delete();
        CameraManager manager = activity.getSystemService(CameraManager.class);
        if (manager != null) manager.unregisterAvailabilityCallback(availability);
        releaseNow();
        thread.quitSafely();
        socketThread.quitSafely();
    }
}
