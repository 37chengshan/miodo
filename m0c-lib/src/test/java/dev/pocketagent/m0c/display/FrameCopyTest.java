package dev.pocketagent.m0c.display;

import com.pocketagent.helper.FrameCopy;

import org.junit.Test;

import java.nio.ByteBuffer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * The helper's frame copy, on the JVM.
 *
 * The bug this exists for: the helper handed an ImageReader plane straight to {@code copyPixelsFromBuffer} without
 * reading {@code getRowStride()}. On vivo that plane has padding at the end of every row, so each row was shifted a
 * little further than the last and the picture arrived as diagonal stripes — in the live window and in the H.264
 * stream, which is painted from the same bitmap. The same frame is what the OCR/vision fallback captures.
 */
public class FrameCopyTest {

    /** A 2×2 RGBA frame: rows [red, green] / [red, white], tightly packed. */
    private static byte[] tight2x2() {
        return new byte[] {
            (byte) 0xFF, 0, 0, (byte) 0xFF,   // row 0, pixel 0: red
            0, (byte) 0xFF, 0, (byte) 0xFF,   // row 0, pixel 1: green
            (byte) 0xFF, 0, 0, (byte) 0xFF,   // row 1, pixel 0: red
            (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, // row 1, pixel 1: white
        };
    }

    @Test
    public void aTightPlaneIsCopiedWhole() {
        assertTrue(FrameCopy.isTight(2, 8, 4));
        byte[] out = new byte[FrameCopy.packedSize(2, 2)];
        FrameCopy.pack(ByteBuffer.wrap(tight2x2()), 2, 2, 8, 4, out);
        assertArrayEquals(tight2x2(), out);
    }

    /**
     * The vivo shape: every row ends with padding the bitmap must not see.
     *
     * Eight bytes of row + four bytes of padding = stride 12 on a two-pixel-wide frame. Copying the raw buffer
     * shifts row 1 by the padding, which is exactly the diagonal stripe.
     */
    @Test
    public void paddingAfterEachRowIsDropped() {
        assertFalse(FrameCopy.isTight(2, 12, 4));
        byte[] plane = new byte[] {
            (byte) 0xFF, 0, 0, (byte) 0xFF, 0, (byte) 0xFF, 0, (byte) 0xFF,
            9, 9, 9, 9, // padding the platform owns
            (byte) 0xFF, 0, 0, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF,
            7, 7, 7, 7, // padding
        };
        byte[] out = new byte[FrameCopy.packedSize(2, 2)];
        FrameCopy.pack(ByteBuffer.wrap(plane), 2, 2, 12, 4, out);
        assertArrayEquals("only the pixels, none of the padding", tight2x2(), out);
    }

    /** A plane that starts at a non-zero position (the reader may hand one back) is read from there. */
    @Test
    public void theBufferPositionIsRespected() {
        byte[] tight = tight2x2();
        byte[] withPrefix = new byte[tight.length + 5];
        System.arraycopy(tight, 0, withPrefix, 5, tight.length);
        ByteBuffer buffer = ByteBuffer.wrap(withPrefix);
        buffer.position(5);
        byte[] out = new byte[FrameCopy.packedSize(2, 2)];
        FrameCopy.pack(buffer, 2, 2, 8, 4, out);
        assertArrayEquals(tight, out);
        assertEquals("the caller's position is untouched", 5, buffer.position());
    }

    /** A three-byte plane (RGB without alpha) becomes opaque ARGB rather than translucent garbage. */
    @Test
    public void aThreeBytePlaneGetsOpaqueAlpha() {
        byte[] rgb = new byte[] { (byte) 0x10, (byte) 0x20, (byte) 0x30 };
        byte[] out = new byte[FrameCopy.packedSize(1, 1)];
        FrameCopy.pack(ByteBuffer.wrap(rgb), 1, 1, 3, 3, out);
        assertArrayEquals(new byte[] { (byte) 0x10, (byte) 0x20, (byte) 0x30, (byte) 0xFF }, out);
    }

    /**
     * A short plane yields the rows it carried and black after them.
     *
     * A truncated read must not smear the last real row across the frame, which is what an index past the limit
     * would do if the copy clamped instead of stopping.
     */
    @Test
    public void aShortPlaneZerosTheRest() {
        byte[] onlyFirstRow = new byte[] { (byte) 0xFF, 0, 0, (byte) 0xFF, 0, (byte) 0xFF, 0, (byte) 0xFF };
        byte[] out = new byte[FrameCopy.packedSize(2, 2)];
        FrameCopy.pack(ByteBuffer.wrap(onlyFirstRow), 2, 2, 8, 4, out);
        byte[] expected = new byte[FrameCopy.packedSize(2, 2)];
        System.arraycopy(onlyFirstRow, 0, expected, 0, onlyFirstRow.length);
        assertArrayEquals(expected, out);
    }

    /** The buffer is a caller-owned reusable allocation; a small one is a programming error, not a quiet crop. */
    @Test(expected = IllegalArgumentException.class)
    public void aTooSmallBufferIsRefused() {
        FrameCopy.pack(ByteBuffer.wrap(tight2x2()), 2, 2, 8, 4, new byte[4]);
    }

    /** One frame per capture at phone resolution is 14 MB; the helper's frame loop must not allocate it. */
    @Test
    public void thePackedSizesAreTheBitmapOnes() {
        assertEquals(1260 * 2800 * 4, FrameCopy.packedSize(1260, 2800));
    }

    /** MIUI/MediaTek emits all-black buffers right after VirtualDisplay surface reattach. */
    @Test
    public void anAllBlackPaddedPlaneIsDetectedWithoutMovingPosition() {
        int w = 32;
        int h = 32;
        int rowStride = w * 4 + 16;
        byte[] zeros = new byte[rowStride * h];
        // Set opaque alpha on every pixel: RGBA (0,0,0,255) is still black.
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                zeros[y * rowStride + x * 4 + 3] = (byte) 0xFF;
            }
        }
        ByteBuffer buf = ByteBuffer.wrap(zeros);
        buf.position(0);
        assertTrue(FrameCopy.isAllBlack(buf, w, h, rowStride, 4));
        assertEquals(0, buf.position());

        // One non-black pixel on a sampled point marks the frame visible.
        zeros[(h - 1) * rowStride + (w - 1) * 4] = 40;
        assertFalse(FrameCopy.isAllBlack(buf, w, h, rowStride, 4));
        assertEquals(0, buf.position());
    }
}
