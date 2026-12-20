// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** Geometry-only Camera2 source selection, kept separate from Android for host tests. */
final class CameraGeometry {
    private static final long UHD_PIXELS = 3840L * 2160L;

    private CameraGeometry() {}

    /**
     * Return the source row for a guest's landscape request, or -1 for the caller's fallback.
     * Below UHD, a software quarter-turn may use the unrotated source when the turned one is
     * absent. UHD deliberately has no such fallback: its landscape crop would be enlarged.
     */
    static int sourceIndex(int wantedWidth, int wantedHeight, int rotation, int[][] sizes) {
        if (sizes == null || wantedWidth <= 0 || wantedHeight <= 0
                || ((wantedWidth | wantedHeight) & 1) != 0) return -1;
        long area = (long) wantedWidth * wantedHeight;
        if (area > UHD_PIXELS) return -1;
        boolean quarterTurn = rotation == 90 || rotation == 270;
        int streamWidth = quarterTurn ? wantedHeight : wantedWidth;
        int streamHeight = quarterTurn ? wantedWidth : wantedHeight;
        for (int i = 0; i < sizes.length; i++) {
            if (sizes[i] != null && sizes[i].length >= 2
                    && sizes[i][0] == streamWidth && sizes[i][1] == streamHeight) return i;
        }
        if (quarterTurn && area < UHD_PIXELS) {
            for (int i = 0; i < sizes.length; i++) {
                if (sizes[i] != null && sizes[i].length >= 2
                        && sizes[i][0] == wantedWidth && sizes[i][1] == wantedHeight) return i;
            }
        }
        return -1;
    }
}
