package io.lazyproto.core;

import io.lazyproto.wire.WireWriter;

/**
 * Common low-level contract implemented by all generated Java Core ({@code lazy-proto-core}) message views.
 *
 * <p>Zero {@code com.google.protobuf} dependencies. Designed for single-threaded, reusable,
 * zero-allocation lazy parsing and input-reusing splicing serialization.
 */
public interface LazyCoreMessage {

    /**
     * Lightweight callback implemented directly by parent message views to receive child dirty notifications
     * without allocating per-child listener objects.
     */
    @FunctionalInterface
    interface ParentDirtyListener {
        void onChildMutated(int parentSlot, int childIndex);
    }

    LazyCoreMessage wrap(byte[] buf, int off, int len);

    LazyCoreMessage initScratch();

    boolean isScanned();

    boolean isClean();

    boolean isSameSizeDirtyOnly();

    void validateDeep();

    int writeToBuffer(byte[] outBuf, int outOffset);

    int maxSerializedSize();

    byte[] toByteArray();

    void writeSplicedTo(WireWriter writer);

    void applyInPlacePatches(byte[] target, int baseOffset);

    void wrapMultiSegments(WireTape parentTape, int[] segTapeIdx, int segCount);

    void bindParent(ParentDirtyListener parent, int parentSlot, int childIndex, ScratchUtf8Arena sharedArena);

    void detachParent();
}
