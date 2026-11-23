package com.pocketagent.helper;

import java.nio.ByteBuffer;

/**
 * Turns one ImageReader plane into the bytes {@code Bitmap.copyPixelsFromBuffer} expects.
 *
 * The helper used to hand the plane's buffer straight to the bitmap. That is only correct while the plane is
 * tightly packed (row stride == width × pixel stride); on vivo the virtual display's RGBA plane comes back with
 * padding at the end of every row, so the copy shifted each row progressively and the picture arrived as diagonal
 * stripes — in the live window and in the H.264 stream, which is painted from the same bitmap.
 *
 * No Android types here on purpose: this is the part that can be wrong in a way a phone shows and a unit test
 * catches, so it is compiled for the JVM as well as into the helper dex.
 */
public final class FrameCopy {

    /** Bytes per pixel in the bitmap the helper draws into (ARGB_8888, RGBA in memory). */
    public static final int PIXEL_BYTES = 4;

    private FrameCopy() {
    }

    /**
     * Whether the plane's rows can be copied as one block.
     *
     * True only for a tightly packed 4-byte plane: every other shape has to be packed row by row (or expanded from
     * three bytes, which pads the alpha channel with 255).
     */
    public static boolean isTight(int width, int rowStride, int pixelStride) {
        return pixelStride == PIXEL_BYTES && rowStride == width * PIXEL_BYTES;
    }

    /** Bytes one packed frame occupies. */
    public static int packedSize(int width, int height) {
        return width * height * PIXEL_BYTES;
    }

    /**
     * Copies [source] into [out] row by row, dropping the padding after each row.
     *
     * [out] is the caller's reusable buffer (one per helper, never per frame): {@code width * height * 4} bytes,
     * in the same channel order the plane carries. A plane whose pixel stride is smaller than four is expanded, with
     * alpha set to opaque; a plane wider than four keeps the first four bytes of each pixel.
     *
     * The source's position is left where it was. Its limit is honoured: a reader that handed back a shorter buffer
     * than the plane claims yields the rows it actually carried and zeroes the rest, which shows as a black band
     * rather than as a corrupted picture.
     */
    public static void pack(
            ByteBuffer source,
            int width,
            int height,
            int rowStride,
            int pixelStride,
            byte[] out) {
        if (out.length < packedSize(width, height)) {
            throw new IllegalArgumentException("buffer too small: " + out.length);
        }
        ByteBuffer plane = source.duplicate();
        int base = plane.position();
        int limit = plane.limit();
        for (int y = 0; y < height; y++) {
            int rowStart = base + y * rowStride;
            int dst = y * width * PIXEL_BYTES;
            for (int x = 0; x < width; x++) {
                int p = rowStart + x * pixelStride;
                if (p + pixelStride > limit) {
                    // The plane ended early: leave the rest of this frame black, not shifted.
                    java.util.Arrays.fill(out, dst, out.length, (byte) 0);
                    return;
                }
                if (pixelStride == PIXEL_BYTES) {
                    out[dst] = plane.get(p);
                    out[dst + 1] = plane.get(p + 1);
                    out[dst + 2] = plane.get(p + 2);
                    out[dst + 3] = plane.get(p + 3);
                } else if (pixelStride == 3) {
                    out[dst] = plane.get(p);
                    out[dst + 1] = plane.get(p + 1);
                    out[dst + 2] = plane.get(p + 2);
                    out[dst + 3] = (byte) 0xFF;
                } else {
                    out[dst] = plane.get(p);
                    out[dst + 1] = plane.get(p + 1);
                    out[dst + 2] = plane.get(p + 2);
                    out[dst + 3] = pixelStride > 3 ? plane.get(p + 3) : (byte) 0xFF;
                }
                dst += PIXEL_BYTES;
            }
        }
    }
}
