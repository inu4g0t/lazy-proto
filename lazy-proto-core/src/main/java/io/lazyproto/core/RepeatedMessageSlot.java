package io.lazyproto.core;

import io.lazyproto.wire.WireWriter;

import java.util.Arrays;
import java.util.function.Supplier;

/**
 * Reusable, zero-allocation-on-reuse lazy slot for {@code repeated} nested messages (and {@code map} entries).
 *
 * <p>Uses {@link WireTape#auxIndex(int)} for O(1) dirty entry dispatch during splicing (no binary search),
 * lazily materializes child views from an internal reusable pool, propagates same-size vs var-size state
 * to the parent, and detaches stale child references on {@link #reset()} or {@link #clear(WireTape)}.
 */
public final class RepeatedMessageSlot<T extends LazyCoreMessage> {
    public static final byte STATE_CLEAN     = 0;
    public static final byte STATE_SAME_SIZE = 1;
    public static final byte STATE_VAR_SIZE  = 2;
    public static final byte STATE_DELETED   = 3;

    private final Supplier<T> factory;

    private int[] itemTapeIdx = new int[8];
    private int itemCount;
    private boolean cleared;

    private Object[] activeItems = new Object[8];
    private byte[] activeStates = new byte[8];
    private int sameSizeCount;
    private int varSizeCount;
    private int deletedCount;

    private Object[] appendedItems = new Object[4];
    private int appendedCount;

    private Object[] itemPool = new Object[8];
    private int poolUsed;

    public RepeatedMessageSlot(Supplier<T> factory) {
        this.factory = factory;
    }

    public void reset() {
        int lim = Math.min(itemCount, activeItems.length);
        for (int i = 0; i < lim; i++) {
            Object o = activeItems[i];
            if (o != null) {
                ((LazyCoreMessage) o).detachParent();
                activeItems[i] = null;
            }
            activeStates[i] = STATE_CLEAN;
        }
        for (int i = 0; i < appendedCount; i++) {
            Object o = appendedItems[i];
            if (o != null) {
                ((LazyCoreMessage) o).detachParent();
                appendedItems[i] = null;
            }
        }
        itemCount = 0;
        cleared = false;
        sameSizeCount = 0;
        varSizeCount = 0;
        deletedCount = 0;
        appendedCount = 0;
        poolUsed = 0;
    }

    /** Records a scanned wire entry and returns its ordinal (to store in {@link WireTape#setFlagsAndAux}). */
    public int recordItem(int tapeIdx) {
        int ord = itemCount;
        if (ord == itemTapeIdx.length) {
            itemTapeIdx = Arrays.copyOf(itemTapeIdx, itemTapeIdx.length << 1);
        }
        itemTapeIdx[ord] = tapeIdx;
        itemCount = ord + 1;
        return ord;
    }

    public int rawWireCount() {
        return itemCount;
    }

    public int count() {
        return (cleared ? 0 : (itemCount - deletedCount)) + appendedCount;
    }

    public int activeLiveWireCount() {
        return cleared ? 0 : (itemCount - deletedCount);
    }

    public boolean isWireItemDeleted(int wireOrd) {
        return cleared || (wireOrd < activeStates.length && activeStates[wireOrd] == STATE_DELETED);
    }

    public boolean isSameSizeOnly() {
        return !cleared && deletedCount == 0 && appendedCount == 0 && varSizeCount == 0 && sameSizeCount > 0;
    }

    public boolean hasVarSizeOrDeletedOrAppended() {
        return cleared || deletedCount > 0 || appendedCount > 0 || varSizeCount > 0;
    }

    public boolean hasDeleted() {
        return (cleared && itemCount > 0) || deletedCount > 0;
    }

    public boolean hasAppended() {
        return appendedCount > 0;
    }

    @SuppressWarnings("unchecked")
    public T getByWireOrdinal(
            int wireOrd, WireTape tape, LazyCoreMessage.ParentDirtyListener parent,
            int parentSlot, ScratchUtf8Arena sharedArena) {
        if (wireOrd >= activeItems.length) {
            int newCap = Math.max(wireOrd + 1, activeItems.length << 1);
            activeItems = Arrays.copyOf(activeItems, newCap);
            activeStates = Arrays.copyOf(activeStates, newCap);
        }
        T item = (T) activeItems[wireOrd];
        if (item == null) {
            int tIdx = itemTapeIdx[wireOrd];
            item = borrow(parent, parentSlot, wireOrd, sharedArena);
            item.wrap(tape.buf, tape.valueOffset(tIdx), tape.valueLength(tIdx));
            activeItems[wireOrd] = item;
        }
        return item;
    }

    @SuppressWarnings("unchecked")
    public T get(
            int index, WireTape tape, LazyCoreMessage.ParentDirtyListener parent,
            int parentSlot, ScratchUtf8Arena sharedArena) {
        int baseLive = activeLiveWireCount();
        int total = baseLive + appendedCount;
        if (index < 0 || index >= total) {
            throw new IndexOutOfBoundsException("Index " + index + ", size " + total);
        }
        if (index >= baseLive) {
            return (T) appendedItems[index - baseLive];
        }
        int wireOrd = (deletedCount == 0) ? index : nthLiveWireOrdinal(index);
        return getByWireOrdinal(wireOrd, tape, parent, parentSlot, sharedArena);
    }

    private int nthLiveWireOrdinal(int logicalIdx) {
        int seen = 0;
        for (int i = 0; i < itemCount; i++) {
            if (i >= activeStates.length || activeStates[i] != STATE_DELETED) {
                if (seen == logicalIdx) return i;
                seen++;
            }
        }
        throw new IndexOutOfBoundsException("Index " + logicalIdx);
    }

    public T add(LazyCoreMessage.ParentDirtyListener parent, int parentSlot, ScratchUtf8Arena sharedArena) {
        T item = borrow(parent, parentSlot, -1, sharedArena);
        item.initScratch();
        if (appendedCount == appendedItems.length) {
            appendedItems = Arrays.copyOf(appendedItems, appendedItems.length << 1);
        }
        appendedItems[appendedCount++] = item;
        return item;
    }

    public void deleteWireOrdinal(int wireOrd, WireTape tape) {
        if (cleared || wireOrd < 0 || wireOrd >= itemCount) return;
        if (wireOrd >= activeStates.length) {
            int newCap = Math.max(wireOrd + 1, activeStates.length << 1);
            activeItems = Arrays.copyOf(activeItems, newCap);
            activeStates = Arrays.copyOf(activeStates, newCap);
        }
        byte oldState = activeStates[wireOrd];
        if (oldState == STATE_DELETED) return;
        if (oldState == STATE_SAME_SIZE) sameSizeCount--;
        else if (oldState == STATE_VAR_SIZE) varSizeCount--;
        if (activeItems[wireOrd] != null) {
            ((LazyCoreMessage) activeItems[wireOrd]).detachParent();
            activeItems[wireOrd] = null;
        }
        activeStates[wireOrd] = STATE_DELETED;
        deletedCount++;
        tape.setFlags(itemTapeIdx[wireOrd], WireTape.FLAG_DELETED);
    }

    public void removeAppendedAt(int appIdx) {
        if (appIdx < 0 || appIdx >= appendedCount) return;
        Object o = appendedItems[appIdx];
        if (o != null) ((LazyCoreMessage) o).detachParent();
        int tail = appendedCount - appIdx - 1;
        if (tail > 0) {
            System.arraycopy(appendedItems, appIdx + 1, appendedItems, appIdx, tail);
        }
        appendedItems[--appendedCount] = null;
    }

    public int appendedCount() {
        return appendedCount;
    }

    @SuppressWarnings("unchecked")
    public T getAppended(int appIdx) {
        return (T) appendedItems[appIdx];
    }

    public boolean clear(WireTape tape) {
        boolean hadWire = !cleared && itemCount > 0;
        if (hadWire) {
            for (int i = 0; i < itemCount; i++) {
                tape.setFlags(itemTapeIdx[i], WireTape.FLAG_DELETED);
            }
            int lim = Math.min(itemCount, activeItems.length);
            for (int i = 0; i < lim; i++) {
                Object o = activeItems[i];
                if (o != null) {
                    ((LazyCoreMessage) o).detachParent();
                    activeItems[i] = null;
                }
                activeStates[i] = STATE_DELETED;
            }
        }
        for (int i = 0; i < appendedCount; i++) {
            Object o = appendedItems[i];
            if (o != null) {
                ((LazyCoreMessage) o).detachParent();
                appendedItems[i] = null;
            }
        }
        cleared = true;
        sameSizeCount = 0;
        varSizeCount = 0;
        deletedCount = 0;
        appendedCount = 0;
        return hadWire;
    }

    public void onChildMutated(int wireOrd, WireTape tape) {
        if (cleared || wireOrd < 0 || wireOrd >= itemCount || wireOrd >= activeItems.length) return;
        byte oldState = activeStates[wireOrd];
        if (oldState == STATE_DELETED) return;
        LazyCoreMessage item = (LazyCoreMessage) activeItems[wireOrd];
        if (item == null) return;

        byte newState = item.isClean() ? STATE_CLEAN : (item.isSameSizeDirtyOnly() ? STATE_SAME_SIZE : STATE_VAR_SIZE);
        if (oldState == STATE_SAME_SIZE) sameSizeCount--;
        else if (oldState == STATE_VAR_SIZE) varSizeCount--;
        activeStates[wireOrd] = newState;

        int tIdx = itemTapeIdx[wireOrd];
        if (newState == STATE_CLEAN) {
            tape.setFlags(tIdx, WireTape.FLAG_CLEAN_RAW);
        } else if (newState == STATE_SAME_SIZE) {
            tape.setFlags(tIdx, WireTape.FLAG_DIRTY_SAME_SIZE);
            sameSizeCount++;
        } else {
            tape.setFlags(tIdx, WireTape.FLAG_DIRTY_VAR_SIZE);
            varSizeCount++;
        }
    }

    public void validateAll(WireTape tape, LazyCoreMessage.ParentDirtyListener parent,
                            int parentSlot, ScratchUtf8Arena sharedArena) {
        if (!cleared) {
            for (int i = 0; i < itemCount; i++) {
                if (i >= activeStates.length || activeStates[i] != STATE_DELETED) {
                    getByWireOrdinal(i, tape, parent, parentSlot, sharedArena).validateDeep();
                }
            }
        }
        for (int i = 0; i < appendedCount; i++) {
            ((LazyCoreMessage) appendedItems[i]).validateDeep();
        }
    }

    public void applyInPlacePatches(byte[] target, int baseOffset) {
        if (cleared || sameSizeCount == 0) return;
        int lim = Math.min(itemCount, activeStates.length);
        for (int i = 0; i < lim; i++) {
            if (activeStates[i] == STATE_SAME_SIZE && activeItems[i] != null) {
                ((LazyCoreMessage) activeItems[i]).applyInPlacePatches(target, baseOffset);
            }
        }
    }

    public void writeDirtyOrdinal(int wireOrd, int fieldNumber, int oneByteTag, WireWriter writer) {
        int lenSlot = (oneByteTag > 0)
                ? writer.beginSubmessageOneByteTag(oneByteTag)
                : writer.beginSubmessage(fieldNumber);
        ((LazyCoreMessage) activeItems[wireOrd]).writeSplicedTo(writer);
        writer.endSubmessage(lenSlot);
    }

    public void writeAppended(int fieldNumber, int oneByteTag, WireWriter writer) {
        for (int i = 0; i < appendedCount; i++) {
            int lenSlot = (oneByteTag > 0)
                    ? writer.beginSubmessageOneByteTag(oneByteTag)
                    : writer.beginSubmessage(fieldNumber);
            ((LazyCoreMessage) appendedItems[i]).writeSplicedTo(writer);
            writer.endSubmessage(lenSlot);
        }
    }

    public int maxExtraSerializedSize(int tagSize) {
        int sz = 0;
        if (!cleared && varSizeCount > 0) {
            int lim = Math.min(itemCount, activeStates.length);
            for (int i = 0; i < lim; i++) {
                if (activeStates[i] == STATE_VAR_SIZE && activeItems[i] != null) {
                    int isz = ((LazyCoreMessage) activeItems[i]).maxSerializedSize();
                    sz += tagSize + WireWriter.uint32Size(isz) + isz;
                }
            }
        }
        for (int i = 0; i < appendedCount; i++) {
            int isz = ((LazyCoreMessage) appendedItems[i]).maxSerializedSize();
            sz += tagSize + WireWriter.uint32Size(isz) + isz;
        }
        return sz;
    }

    @SuppressWarnings("unchecked")
    private T borrow(LazyCoreMessage.ParentDirtyListener parent, int parentSlot, int childIdx, ScratchUtf8Arena sharedArena) {
        int p = poolUsed++;
        if (p >= itemPool.length) {
            itemPool = Arrays.copyOf(itemPool, itemPool.length << 1);
        }
        T item = (T) itemPool[p];
        if (item == null) {
            item = factory.get();
            itemPool[p] = item;
        }
        item.bindParent(parent, parentSlot, childIdx, sharedArena);
        return item;
    }
}
