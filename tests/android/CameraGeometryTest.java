// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

public final class CameraGeometryTest {
    private static void check(int wantedWidth, int wantedHeight, int rotation, int[][] sizes,
                              int expected) {
        int got = CameraGeometry.sourceIndex(wantedWidth, wantedHeight, rotation, sizes);
        if (got != expected)
            throw new AssertionError(wantedWidth + "x" + wantedHeight + " rotation " + rotation
                    + ": source index " + got + ", want " + expected);
    }

    public static void main(String[] args) {
        int[][] landscape = {{3840, 2160}, {1920, 1080}, {1280, 720}};
        // A landscape-only camera: 720p60 must not fall back to the 1080p display preview.
        check(1280, 720, 90, landscape, 2);
        check(1280, 720, 270, landscape, 2);
        check(1920, 1080, 90, landscape, 1);
        // UHD keeps the stricter contract: landscape UHD is not a valid turned source.
        check(3840, 2160, 90, landscape, -1);

        int[][] turned = {{720, 1280}, {1080, 1920}, {2160, 3840},
                {1280, 720}, {1920, 1080}, {3840, 2160}};
        // Prefer an actual turned source, and key its capability history by those dimensions.
        check(1280, 720, 90, turned, 0);
        check(1920, 1080, 270, turned, 1);
        check(3840, 2160, 90, turned, 2);
        check(1280, 720, 0, turned, 3);
        check(1920, 1080, 180, turned, 4);
        check(640, 480, 90, landscape, -1);
    }
}
