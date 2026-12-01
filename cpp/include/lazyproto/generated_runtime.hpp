#pragma once

#include "lazyproto/tape.hpp"

#include <array>
#include <cstddef>
#include <cstdint>
#include <memory>
#include <stdexcept>
#include <string>
#include <string_view>
#include <type_traits>
#include <vector>

namespace lazyproto::detail {

// ============================================================================
// 1. Adaptive BitMask<NumSlots> (uint32_t / uint64_t / std::array<uint64_t, W>)
// ============================================================================

template <size_t NumSlots>
class BitMask {
    static constexpr size_t kWords = (NumSlots + 63) / 64;
    using Storage = std::conditional_t<
            (NumSlots <= 32), uint32_t,
            std::conditional_t<(NumSlots <= 64), uint64_t, std::array<uint64_t, kWords>>>;

    Storage bits_{};

public:
    void reset() noexcept {
        if constexpr (NumSlots <= 64) {
            bits_ = 0;
        } else {
            bits_.fill(0ULL);
        }
    }

    bool test(uint32_t slot) const noexcept {
        if constexpr (NumSlots <= 32) {
            return (bits_ & (1U << slot)) != 0U;
        } else if constexpr (NumSlots <= 64) {
            return (bits_ & (1ULL << slot)) != 0ULL;
        } else {
            return (bits_[slot >> 6] & (1ULL << (slot & 63U))) != 0ULL;
        }
    }

    void set(uint32_t slot) noexcept {
        if constexpr (NumSlots <= 32) {
            bits_ |= (1U << slot);
        } else if constexpr (NumSlots <= 64) {
            bits_ |= (1ULL << slot);
        } else {
            bits_[slot >> 6] |= (1ULL << (slot & 63U));
        }
    }

    void clear(uint32_t slot) noexcept {
        if constexpr (NumSlots <= 32) {
            bits_ &= ~(1U << slot);
        } else if constexpr (NumSlots <= 64) {
            bits_ &= ~(1ULL << slot);
        } else {
            bits_[slot >> 6] &= ~(1ULL << (slot & 63U));
        }
    }

    void set_all_low(uint32_t count) noexcept {
        if constexpr (NumSlots <= 32) {
            bits_ = (count >= 32) ? ~0U : ((1U << count) - 1U);
        } else if constexpr (NumSlots <= 64) {
            bits_ = (count >= 64) ? ~0ULL : ((1ULL << count) - 1ULL);
        } else {
            reset();
            for (uint32_t i = 0; i < count; ++i) set(i);
        }
    }

    bool is_zero() const noexcept {
        if constexpr (NumSlots <= 64) {
            return bits_ == 0;
        } else {
            for (uint64_t w : bits_) {
                if (w != 0ULL) return false;
            }
            return true;
        }
    }

    static bool all_zero(const BitMask& a, const BitMask& b) noexcept {
        if constexpr (NumSlots <= 64) {
            return (a.bits_ | b.bits_) == 0;
        } else {
            for (size_t i = 0; i < kWords; ++i) {
                if ((a.bits_[i] | b.bits_[i]) != 0ULL) return false;
            }
            return true;
        }
    }

    static bool all_zero(const BitMask& a, const BitMask& b, const BitMask& c) noexcept {
        if constexpr (NumSlots <= 64) {
            return (a.bits_ | b.bits_ | c.bits_) == 0;
        } else {
            for (size_t i = 0; i < kWords; ++i) {
                if ((a.bits_[i] | b.bits_[i] | c.bits_[i]) != 0ULL) return false;
            }
            return true;
        }
    }

    template <typename Fn>
    void for_each_set(Fn&& fn) const noexcept {
        if constexpr (NumSlots <= 32) {
            uint32_t m = bits_;
            while (m != 0U) {
                uint32_t slot = static_cast<uint32_t>(__builtin_ctz(m));
                fn(slot);
                m &= (m - 1U);
            }
        } else if constexpr (NumSlots <= 64) {
            uint64_t m = bits_;
            while (m != 0ULL) {
                uint32_t slot = static_cast<uint32_t>(__builtin_ctzll(m));
                fn(slot);
                m &= (m - 1ULL);
            }
        } else {
            for (size_t wi = 0; wi < kWords; ++wi) {
                uint64_t m = bits_[wi];
                while (m != 0ULL) {
                    uint32_t slot = static_cast<uint32_t>((wi << 6) + static_cast<size_t>(__builtin_ctzll(m)));
                    fn(slot);
                    m &= (m - 1ULL);
                }
            }
        }
    }
};

// ============================================================================
// 2. Non-Virtual Parent Notification Hook & Reallocation-Safe String Slot
// ============================================================================

struct ParentHook {
    using NotifyFn = void (*)(void* parent, uint32_t slot, int32_t child_idx) noexcept;

    void* parent = nullptr;
    NotifyFn fn = nullptr;
    uint32_t slot = 0;
    int32_t child_idx = -1;
    ScratchArena* shared_arena = nullptr;

    void bind(void* p, NotifyFn f, uint32_t s, int32_t idx, ScratchArena* arena) noexcept {
        parent = p;
        fn = f;
        slot = s;
        child_idx = idx;
        shared_arena = arena;
    }

    void detach() noexcept {
        parent = nullptr;
        fn = nullptr;
        child_idx = -1;
    }

    bool is_bound() const noexcept { return fn != nullptr; }

    void notify() const noexcept {
        if (fn != nullptr) {
            fn(parent, slot, child_idx);
        }
    }
};

struct StringSlotValue {
    std::string_view borrowed{};
    ScratchArena::SliceRef arena_ref{};
    bool in_arena = false;

    void reset() noexcept {
        borrowed = {};
        arena_ref = {};
        in_arena = false;
    }

    void set_borrowed(std::string_view sv) noexcept {
        borrowed = sv;
        in_arena = false;
    }

    void set_owned(ScratchArena& arena, std::string_view sv) {
        arena_ref = arena.store(sv);
        in_arena = true;
    }

    std::string_view get(const ScratchArena* arena) const noexcept {
        if (in_arena) {
            return arena != nullptr ? arena->resolve(arena_ref) : std::string_view{};
        }
        return borrowed;
    }

    uint32_t size() const noexcept {
        return in_arena ? arena_ref.length : static_cast<uint32_t>(borrowed.size());
    }
};

// ============================================================================
// 3. Repeated Primitive Field (Packed & Unpacked Wire Decode + Zero-Alloc Reuse)
// ============================================================================

enum class ScalarKind : uint8_t {
    INT32,
    UINT32,
    SINT32,
    FIXED32,
    SFIXED32,
    INT64,
    UINT64,
    SINT64,
    FIXED64,
    SFIXED64,
    FLOAT,
    DOUBLE,
    BOOL
};

inline constexpr uint8_t scalar_element_wire_type(ScalarKind k) noexcept {
    switch (k) {
        case ScalarKind::FIXED32:
        case ScalarKind::SFIXED32:
        case ScalarKind::FLOAT:
            return WIRETYPE_FIXED32;
        case ScalarKind::FIXED64:
        case ScalarKind::SFIXED64:
        case ScalarKind::DOUBLE:
            return WIRETYPE_FIXED64;
        default:
            return WIRETYPE_VARINT;
    }
}

template <typename T, ScalarKind Kind>
class RepeatedPrimitiveField {
    using StorageT = std::conditional_t<std::is_same_v<T, bool>, uint8_t, T>;

    std::vector<uint32_t> chunk_tape_idx_;
    std::vector<StorageT> values_;
    bool decoded_ = false;
    bool dirty_ = false;

    static T read_one(const uint8_t* b, uint32_t pos) noexcept {
        if constexpr (Kind == ScalarKind::INT32) {
            return static_cast<T>(static_cast<int32_t>(read_varint32_at(b, pos)));
        } else if constexpr (Kind == ScalarKind::UINT32) {
            return static_cast<T>(read_varint32_at(b, pos));
        } else if constexpr (Kind == ScalarKind::SINT32) {
            return static_cast<T>(read_zigzag32_at(b, pos));
        } else if constexpr (Kind == ScalarKind::FIXED32) {
            return static_cast<T>(read_fixed32_at(b, pos));
        } else if constexpr (Kind == ScalarKind::SFIXED32) {
            return static_cast<T>(static_cast<int32_t>(read_fixed32_at(b, pos)));
        } else if constexpr (Kind == ScalarKind::INT64) {
            return static_cast<T>(static_cast<int64_t>(read_varint64_at(b, pos)));
        } else if constexpr (Kind == ScalarKind::UINT64) {
            return static_cast<T>(read_varint64_at(b, pos));
        } else if constexpr (Kind == ScalarKind::SINT64) {
            return static_cast<T>(read_zigzag64_at(b, pos));
        } else if constexpr (Kind == ScalarKind::FIXED64) {
            return static_cast<T>(read_fixed64_at(b, pos));
        } else if constexpr (Kind == ScalarKind::SFIXED64) {
            return static_cast<T>(static_cast<int64_t>(read_fixed64_at(b, pos)));
        } else if constexpr (Kind == ScalarKind::FLOAT) {
            return read_float_at(b, pos);
        } else if constexpr (Kind == ScalarKind::DOUBLE) {
            return read_double_at(b, pos);
        } else {
            return read_bool_at(b, pos);
        }
    }

    static uint32_t element_size(T v) noexcept {
        if constexpr (Kind == ScalarKind::INT32) return varint_int32_size(static_cast<int32_t>(v));
        else if constexpr (Kind == ScalarKind::UINT32) return varint32_size(static_cast<uint32_t>(v));
        else if constexpr (Kind == ScalarKind::SINT32) return zigzag32_size(static_cast<int32_t>(v));
        else if constexpr (Kind == ScalarKind::FIXED32 || Kind == ScalarKind::SFIXED32 || Kind == ScalarKind::FLOAT) return 4U;
        else if constexpr (Kind == ScalarKind::INT64) return varint64_size(static_cast<uint64_t>(static_cast<int64_t>(v)));
        else if constexpr (Kind == ScalarKind::UINT64) return varint64_size(static_cast<uint64_t>(v));
        else if constexpr (Kind == ScalarKind::SINT64) return zigzag64_size(static_cast<int64_t>(v));
        else if constexpr (Kind == ScalarKind::FIXED64 || Kind == ScalarKind::SFIXED64 || Kind == ScalarKind::DOUBLE) return 8U;
        else return 1U;
    }

    static void write_one(WireWriter& w, T v) noexcept {
        if constexpr (Kind == ScalarKind::INT32) w.write_int32(static_cast<int32_t>(v));
        else if constexpr (Kind == ScalarKind::UINT32) w.write_varint32(static_cast<uint32_t>(v));
        else if constexpr (Kind == ScalarKind::SINT32) w.write_zigzag32(static_cast<int32_t>(v));
        else if constexpr (Kind == ScalarKind::FIXED32) w.write_fixed32(static_cast<uint32_t>(v));
        else if constexpr (Kind == ScalarKind::SFIXED32) w.write_fixed32(static_cast<uint32_t>(static_cast<int32_t>(v)));
        else if constexpr (Kind == ScalarKind::INT64) w.write_varint64(static_cast<uint64_t>(static_cast<int64_t>(v)));
        else if constexpr (Kind == ScalarKind::UINT64) w.write_varint64(static_cast<uint64_t>(v));
        else if constexpr (Kind == ScalarKind::SINT64) w.write_zigzag64(static_cast<int64_t>(v));
        else if constexpr (Kind == ScalarKind::FIXED64) w.write_fixed64(static_cast<uint64_t>(v));
        else if constexpr (Kind == ScalarKind::SFIXED64) w.write_fixed64(static_cast<uint64_t>(static_cast<int64_t>(v)));
        else if constexpr (Kind == ScalarKind::FLOAT) w.write_float(v);
        else if constexpr (Kind == ScalarKind::DOUBLE) w.write_double(v);
        else w.write_bool(v);
    }

    template <uint32_t InlineCap>
    bool mark_dirty(TapeStorage<InlineCap>& tape) noexcept {
        dirty_ = true;
        if (!chunk_tape_idx_.empty()) {
            for (size_t i = 0; i + 1 < chunk_tape_idx_.size(); ++i) {
                tape[chunk_tape_idx_[i]].flags = FLAG_SHADOWED;
            }
            tape[chunk_tape_idx_.back()].flags = values_.empty() ? FLAG_DELETED : FLAG_DIRTY_VAR_SIZE;
            return false;
        }
        return true; // needs appended_mask
    }

public:
    void reset() noexcept {
        chunk_tape_idx_.clear();
        values_.clear();
        decoded_ = false;
        dirty_ = false;
    }

    void record_chunk(uint32_t tape_idx) {
        chunk_tape_idx_.push_back(tape_idx);
    }

    template <uint32_t InlineCap>
    void ensure_decoded(const uint8_t* buf, const TapeStorage<InlineCap>& tape) {
        if (decoded_) return;
        values_.clear();
        try {
            for (uint32_t idx : chunk_tape_idx_) {
                const TapeEntry& e = tape[idx];
                uint32_t off = e.value_offset();
                uint32_t end = e.record_end;
                if (e.wire_type() == WIRETYPE_LENGTH_DELIMITED) {
                    if constexpr (Kind == ScalarKind::FIXED32 || Kind == ScalarKind::SFIXED32 || Kind == ScalarKind::FLOAT) {
                        if (((end - off) & 3U) != 0U) throw std::runtime_error("Truncated packed 32-bit field");
                        for (uint32_t p = off; p < end; p += 4U) {
                            values_.push_back(static_cast<StorageT>(read_one(buf, p)));
                        }
                    } else if constexpr (Kind == ScalarKind::FIXED64 || Kind == ScalarKind::SFIXED64 || Kind == ScalarKind::DOUBLE) {
                        if (((end - off) & 7U) != 0U) throw std::runtime_error("Truncated packed 64-bit field");
                        for (uint32_t p = off; p < end; p += 8U) {
                            values_.push_back(static_cast<StorageT>(read_one(buf, p)));
                        }
                    } else {
                        uint32_t p = off;
                        while (p < end) {
                            uint32_t next = 0;
                            if (!skip_varint_swar_checked(buf, p, end, next)) {
                                throw std::runtime_error("Truncated packed varint element");
                            }
                            values_.push_back(static_cast<StorageT>(read_one(buf, p)));
                            p = next;
                        }
                    }
                } else {
                    values_.push_back(static_cast<StorageT>(read_one(buf, off)));
                }
            }
            decoded_ = true;
        } catch (...) {
            values_.clear();
            decoded_ = false;
            throw;
        }
    }

    template <uint32_t InlineCap>
    uint32_t count(const uint8_t* buf, const TapeStorage<InlineCap>& tape) {
        ensure_decoded(buf, tape);
        return static_cast<uint32_t>(values_.size());
    }

    template <uint32_t InlineCap>
    T get(const uint8_t* buf, const TapeStorage<InlineCap>& tape, uint32_t index) {
        ensure_decoded(buf, tape);
        if (index >= values_.size()) throw std::out_of_range("RepeatedPrimitiveField index out of range");
        return static_cast<T>(values_[index]);
    }

    template <uint32_t InlineCap>
    bool set(const uint8_t* buf, TapeStorage<InlineCap>& tape, uint32_t index, T v) {
        ensure_decoded(buf, tape);
        if (index >= values_.size()) throw std::out_of_range("RepeatedPrimitiveField index out of range");
        values_[index] = static_cast<StorageT>(v);
        return mark_dirty(tape);
    }

    template <uint32_t InlineCap>
    bool add(const uint8_t* buf, TapeStorage<InlineCap>& tape, T v) {
        ensure_decoded(buf, tape);
        values_.push_back(static_cast<StorageT>(v));
        return mark_dirty(tape);
    }

    template <uint32_t InlineCap>
    bool clear(TapeStorage<InlineCap>& tape) noexcept {
        values_.clear();
        decoded_ = true;
        dirty_ = true;
        if (!chunk_tape_idx_.empty()) {
            for (uint32_t idx : chunk_tape_idx_) {
                tape[idx].flags = FLAG_DELETED;
            }
            return true;
        }
        return false;
    }

    size_t compute_payload_size() const noexcept {
        if constexpr (Kind == ScalarKind::FIXED32 || Kind == ScalarKind::SFIXED32 || Kind == ScalarKind::FLOAT) {
            return values_.size() * 4U;
        } else if constexpr (Kind == ScalarKind::FIXED64 || Kind == ScalarKind::SFIXED64 || Kind == ScalarKind::DOUBLE) {
            return values_.size() * 8U;
        } else if constexpr (Kind == ScalarKind::BOOL) {
            return values_.size();
        } else {
            size_t sz = 0;
            for (StorageT v : values_) sz += element_size(static_cast<T>(v));
            return sz;
        }
    }

    size_t compute_serialized_size(uint32_t t_size, bool packed) const noexcept {
        if (values_.empty()) return 0;
        size_t payload = compute_payload_size();
        if (packed) {
            return t_size + varint32_size(static_cast<uint32_t>(payload)) + payload;
        }
        return values_.size() * t_size + payload;
    }

    void write_to(WireWriter& w, uint32_t field_number, bool packed) const noexcept {
        if (values_.empty()) return;
        if (packed) {
            uint32_t payload = static_cast<uint32_t>(compute_payload_size());
            w.write_tag(field_number, WIRETYPE_LENGTH_DELIMITED);
            w.write_varint32(payload);
            for (StorageT v : values_) write_one(w, static_cast<T>(v));
        } else {
            uint8_t wt = scalar_element_wire_type(Kind);
            for (StorageT v : values_) {
                w.write_tag(field_number, wt);
                write_one(w, static_cast<T>(v));
            }
        }
    }
};

// ============================================================================
// 4. Repeated String / Bytes Field (Sparse Per-Item Dirty + FP1 + Arena Safe)
// ============================================================================

class RepeatedBytesField {
    static constexpr uint8_t STATE_CLEAN = 0;
    static constexpr uint8_t STATE_SAME_SIZE = 1;
    static constexpr uint8_t STATE_VAR_SIZE = 2;

    std::vector<uint32_t> item_tape_idx_;
    std::vector<StringSlotValue> dirty_vals_;
    std::vector<uint8_t> dirty_states_;
    std::vector<StringSlotValue> appended_vals_;
    bool cleared_ = false;
    uint32_t same_size_count_ = 0;
    uint32_t var_size_count_ = 0;

public:
    void reset() noexcept {
        item_tape_idx_.clear();
        dirty_vals_.clear();
        dirty_states_.clear();
        appended_vals_.clear();
        cleared_ = false;
        same_size_count_ = 0;
        var_size_count_ = 0;
    }

    uint32_t record_item(uint32_t tape_idx) {
        uint32_t ord = static_cast<uint32_t>(item_tape_idx_.size());
        item_tape_idx_.push_back(tape_idx);
        return ord;
    }

    uint32_t count() const noexcept {
        return (cleared_ ? 0U : static_cast<uint32_t>(item_tape_idx_.size()))
                + static_cast<uint32_t>(appended_vals_.size());
    }

    bool is_same_size_only() const noexcept {
        return !cleared_ && appended_vals_.empty() && var_size_count_ == 0U && same_size_count_ > 0U;
    }

    bool has_var_size_or_appended() const noexcept {
        return cleared_ || !appended_vals_.empty() || var_size_count_ > 0U;
    }

    template <uint32_t InlineCap>
    std::string_view get(const uint8_t* buf, const TapeStorage<InlineCap>& tape,
                         const ScratchArena* arena, uint32_t index) const {
        uint32_t base = cleared_ ? 0U : static_cast<uint32_t>(item_tape_idx_.size());
        if (index >= base + appended_vals_.size()) {
            throw std::out_of_range("RepeatedBytesField index out of range");
        }
        if (index >= base) {
            return appended_vals_[index - base].get(arena);
        }
        if (index < dirty_states_.size() && dirty_states_[index] != STATE_CLEAN) {
            return dirty_vals_[index].get(arena);
        }
        const TapeEntry& e = tape[item_tape_idx_[index]];
        return std::string_view(reinterpret_cast<const char*>(buf + e.value_offset()), e.value_length());
    }

    template <uint32_t InlineCap>
    void set(TapeStorage<InlineCap>& tape, ScratchArena* arena, uint32_t index, std::string_view v, bool copy_to_arena) {
        uint32_t base = cleared_ ? 0U : static_cast<uint32_t>(item_tape_idx_.size());
        if (index >= base + appended_vals_.size()) {
            throw std::out_of_range("RepeatedBytesField index out of range");
        }
        StringSlotValue sv;
        if (copy_to_arena && arena != nullptr) sv.set_owned(*arena, v);
        else sv.set_borrowed(v);

        if (index >= base) {
            appended_vals_[index - base] = sv;
            return;
        }
        if (index >= dirty_states_.size()) {
            dirty_states_.resize(index + 1, STATE_CLEAN);
            dirty_vals_.resize(index + 1);
        }
        uint8_t old = dirty_states_[index];
        if (old == STATE_SAME_SIZE) same_size_count_--;
        else if (old == STATE_VAR_SIZE) var_size_count_--;

        dirty_vals_[index] = sv;
        uint32_t t_idx = item_tape_idx_[index];
        if (tape[t_idx].value_length() == v.size()) {
            dirty_states_[index] = STATE_SAME_SIZE;
            same_size_count_++;
            tape[t_idx].flags = FLAG_DIRTY_SAME_SIZE;
        } else {
            dirty_states_[index] = STATE_VAR_SIZE;
            var_size_count_++;
            tape[t_idx].flags = FLAG_DIRTY_VAR_SIZE;
        }
    }

    void add(ScratchArena* arena, std::string_view v, bool copy_to_arena) {
        StringSlotValue sv;
        if (copy_to_arena && arena != nullptr) sv.set_owned(*arena, v);
        else sv.set_borrowed(v);
        appended_vals_.push_back(sv);
    }

    template <uint32_t InlineCap>
    bool clear(TapeStorage<InlineCap>& tape) noexcept {
        bool had_wire = !cleared_ && !item_tape_idx_.empty();
        if (had_wire) {
            for (uint32_t idx : item_tape_idx_) tape[idx].flags = FLAG_DELETED;
            dirty_states_.clear();
            dirty_vals_.clear();
        }
        cleared_ = true;
        same_size_count_ = 0;
        var_size_count_ = 0;
        appended_vals_.clear();
        return had_wire;
    }

    template <uint32_t InlineCap>
    void apply_in_place_patches(const TapeStorage<InlineCap>& tape, const ScratchArena* arena,
                                uint8_t* target, uint32_t base_offset) const noexcept {
        if (cleared_ || same_size_count_ == 0U) return;
        for (size_t i = 0; i < dirty_states_.size(); ++i) {
            if (dirty_states_[i] == STATE_SAME_SIZE) {
                std::string_view sv = dirty_vals_[i].get(arena);
                if (!sv.empty()) {
                    const TapeEntry& e = tape[item_tape_idx_[i]];
                    std::memcpy(target + (e.value_offset() - base_offset), sv.data(), sv.size());
                }
            }
        }
    }

    uint32_t resolve_ordinal(uint32_t tape_idx, uint16_t aux_hint) const noexcept {
        if (aux_hint < 0xFFFFU) return aux_hint;
        auto it = std::lower_bound(item_tape_idx_.begin(), item_tape_idx_.end(), tape_idx);
        return static_cast<uint32_t>(it - item_tape_idx_.begin());
    }

    void write_dirty_entry(uint32_t tape_idx, uint16_t aux_hint, uint32_t field_number,
                           const ScratchArena* arena, WireWriter& w) const noexcept {
        uint32_t ord = resolve_ordinal(tape_idx, aux_hint);
        w.write_len_delimited(field_number, dirty_vals_[ord].get(arena));
    }

    void write_appended(uint32_t field_number, const ScratchArena* arena, WireWriter& w) const noexcept {
        for (const auto& sv : appended_vals_) {
            w.write_len_delimited(field_number, sv.get(arena));
        }
    }

    size_t max_extra_serialized_size(uint32_t t_size) const noexcept {
        size_t sz = 0;
        if (!cleared_ && var_size_count_ > 0U) {
            for (size_t i = 0; i < dirty_states_.size(); ++i) {
                if (dirty_states_[i] == STATE_VAR_SIZE) {
                    uint32_t len = dirty_vals_[i].size();
                    sz += t_size + varint32_size(len) + len;
                }
            }
        }
        for (const auto& sv : appended_vals_) {
            uint32_t len = sv.size();
            sz += t_size + varint32_size(len) + len;
        }
        return sz;
    }
};

// ============================================================================
// 5. Repeated Message Field (Lazy Pool, O(1) aux_index, Map Delete Support)
// ============================================================================

template <typename ChildView>
class RepeatedMessageField {
    static constexpr uint8_t STATE_CLEAN = 0;
    static constexpr uint8_t STATE_SAME_SIZE = 1;
    static constexpr uint8_t STATE_VAR_SIZE = 2;
    static constexpr uint8_t STATE_DELETED = 3;

    std::vector<uint32_t> item_tape_idx_;
    std::vector<ChildView*> active_items_;
    std::vector<uint8_t> active_states_;
    std::vector<ChildView*> appended_items_;
    std::vector<std::unique_ptr<ChildView>> pool_;
    uint32_t pool_used_ = 0;
    bool cleared_ = false;
    uint32_t same_size_count_ = 0;
    uint32_t var_size_count_ = 0;
    uint32_t deleted_count_ = 0;

    ChildView* borrow(void* parent, ParentHook::NotifyFn fn, uint32_t parent_slot,
                      int32_t child_idx, ScratchArena* arena) {
        uint32_t p = pool_used_++;
        if (p >= pool_.size()) {
            pool_.push_back(std::make_unique<ChildView>());
        }
        ChildView* item = pool_[p].get();
        item->bind_parent(parent, fn, parent_slot, child_idx, arena);
        return item;
    }

    uint32_t nth_live_wire_ordinal(uint32_t logical_idx) const {
        uint32_t seen = 0;
        for (uint32_t i = 0; i < item_tape_idx_.size(); ++i) {
            if (i >= active_states_.size() || active_states_[i] != STATE_DELETED) {
                if (seen == logical_idx) return i;
                seen++;
            }
        }
        throw std::out_of_range("RepeatedMessageField index out of range");
    }

public:
    void reset() noexcept {
        for (ChildView* c : active_items_) {
            if (c != nullptr) c->detach_parent();
        }
        for (ChildView* c : appended_items_) {
            if (c != nullptr) c->detach_parent();
        }
        item_tape_idx_.clear();
        active_items_.clear();
        active_states_.clear();
        appended_items_.clear();
        pool_used_ = 0;
        cleared_ = false;
        same_size_count_ = 0;
        var_size_count_ = 0;
        deleted_count_ = 0;
    }

    uint32_t record_item(uint32_t tape_idx) {
        uint32_t ord = static_cast<uint32_t>(item_tape_idx_.size());
        item_tape_idx_.push_back(tape_idx);
        return ord;
    }

    uint32_t raw_wire_count() const noexcept {
        return static_cast<uint32_t>(item_tape_idx_.size());
    }

    uint32_t active_live_wire_count() const noexcept {
        return cleared_ ? 0U : (static_cast<uint32_t>(item_tape_idx_.size()) - deleted_count_);
    }

    uint32_t count() const noexcept {
        return active_live_wire_count() + static_cast<uint32_t>(appended_items_.size());
    }

    bool is_wire_deleted(uint32_t wire_ord) const noexcept {
        return cleared_ || (wire_ord < active_states_.size() && active_states_[wire_ord] == STATE_DELETED);
    }

    bool is_same_size_only() const noexcept {
        return !cleared_ && deleted_count_ == 0U && appended_items_.empty()
                && var_size_count_ == 0U && same_size_count_ > 0U;
    }

    bool has_var_size_or_deleted_or_appended() const noexcept {
        return cleared_ || deleted_count_ > 0U || !appended_items_.empty() || var_size_count_ > 0U;
    }

    bool has_appended() const noexcept { return !appended_items_.empty(); }
    uint32_t appended_count() const noexcept { return static_cast<uint32_t>(appended_items_.size()); }
    ChildView& get_appended(uint32_t app_idx) noexcept { return *appended_items_[app_idx]; }

    template <uint32_t InlineCap>
    ChildView& get_by_wire_ordinal(uint32_t wire_ord, const uint8_t* buf, const TapeStorage<InlineCap>& tape,
                                   void* parent, ParentHook::NotifyFn fn, uint32_t parent_slot, ScratchArena* arena) {
        if (wire_ord >= active_items_.size()) {
            active_items_.resize(wire_ord + 1, nullptr);
            active_states_.resize(wire_ord + 1, STATE_CLEAN);
        }
        ChildView* item = active_items_[wire_ord];
        if (item == nullptr) {
            const TapeEntry& e = tape[item_tape_idx_[wire_ord]];
            item = borrow(parent, fn, parent_slot, static_cast<int32_t>(wire_ord), arena);
            item->wrap(buf, e.value_offset(), e.value_length());
            active_items_[wire_ord] = item;
        }
        return *item;
    }

    template <uint32_t InlineCap>
    ChildView& get(uint32_t index, const uint8_t* buf, const TapeStorage<InlineCap>& tape,
                   void* parent, ParentHook::NotifyFn fn, uint32_t parent_slot, ScratchArena* arena) {
        uint32_t base_live = active_live_wire_count();
        if (index >= base_live + appended_items_.size()) {
            throw std::out_of_range("RepeatedMessageField index out of range");
        }
        if (index >= base_live) {
            return *appended_items_[index - base_live];
        }
        uint32_t wire_ord = (deleted_count_ == 0U) ? index : nth_live_wire_ordinal(index);
        return get_by_wire_ordinal(wire_ord, buf, tape, parent, fn, parent_slot, arena);
    }

    ChildView& add(void* parent, ParentHook::NotifyFn fn, uint32_t parent_slot, ScratchArena* arena) {
        ChildView* item = borrow(parent, fn, parent_slot, -1, arena);
        item->init_scratch();
        appended_items_.push_back(item);
        return *item;
    }

    template <uint32_t InlineCap>
    void delete_wire_ordinal(uint32_t wire_ord, TapeStorage<InlineCap>& tape) {
        if (cleared_ || wire_ord >= item_tape_idx_.size()) return;
        if (wire_ord >= active_states_.size()) {
            active_items_.resize(wire_ord + 1, nullptr);
            active_states_.resize(wire_ord + 1, STATE_CLEAN);
        }
        uint8_t old = active_states_[wire_ord];
        if (old == STATE_DELETED) return;
        if (old == STATE_SAME_SIZE) same_size_count_--;
        else if (old == STATE_VAR_SIZE) var_size_count_--;
        if (active_items_[wire_ord] != nullptr) {
            active_items_[wire_ord]->detach_parent();
            active_items_[wire_ord] = nullptr;
        }
        active_states_[wire_ord] = STATE_DELETED;
        deleted_count_++;
        tape[item_tape_idx_[wire_ord]].flags = FLAG_DELETED;
    }

    void remove_appended_at(uint32_t app_idx) noexcept {
        if (app_idx >= appended_items_.size()) return;
        if (appended_items_[app_idx] != nullptr) appended_items_[app_idx]->detach_parent();
        appended_items_.erase(appended_items_.begin() + app_idx);
    }

    template <uint32_t InlineCap>
    bool clear(TapeStorage<InlineCap>& tape) noexcept {
        bool had_wire = !cleared_ && !item_tape_idx_.empty();
        if (had_wire) {
            for (uint32_t idx : item_tape_idx_) tape[idx].flags = FLAG_DELETED;
            for (ChildView* c : active_items_) {
                if (c != nullptr) c->detach_parent();
            }
            active_items_.clear();
            active_states_.clear();
        }
        for (ChildView* c : appended_items_) {
            if (c != nullptr) c->detach_parent();
        }
        appended_items_.clear();
        cleared_ = true;
        same_size_count_ = 0;
        var_size_count_ = 0;
        deleted_count_ = 0;
        return had_wire;
    }

    template <uint32_t InlineCap>
    void on_child_mutated(int32_t child_idx, TapeStorage<InlineCap>& tape) noexcept {
        if (cleared_ || child_idx < 0) return;
        uint32_t wire_ord = static_cast<uint32_t>(child_idx);
        if (wire_ord >= active_items_.size() || active_states_[wire_ord] == STATE_DELETED) return;
        ChildView* item = active_items_[wire_ord];
        if (item == nullptr) return;

        uint8_t old = active_states_[wire_ord];
        uint8_t next = item->is_clean() ? STATE_CLEAN : (item->is_same_size_dirty_only() ? STATE_SAME_SIZE : STATE_VAR_SIZE);
        if (old == STATE_SAME_SIZE) same_size_count_--;
        else if (old == STATE_VAR_SIZE) var_size_count_--;
        active_states_[wire_ord] = next;

        uint32_t t_idx = item_tape_idx_[wire_ord];
        if (next == STATE_CLEAN) {
            tape[t_idx].flags = FLAG_CLEAN_RAW;
        } else if (next == STATE_SAME_SIZE) {
            tape[t_idx].flags = FLAG_DIRTY_SAME_SIZE;
            same_size_count_++;
        } else {
            tape[t_idx].flags = FLAG_DIRTY_VAR_SIZE;
            var_size_count_++;
        }
    }

    template <uint32_t InlineCap>
    void validate_all(const uint8_t* buf, const TapeStorage<InlineCap>& tape,
                      void* parent, ParentHook::NotifyFn fn, uint32_t parent_slot, ScratchArena* arena) {
        if (!cleared_) {
            for (uint32_t i = 0; i < item_tape_idx_.size(); ++i) {
                if (!is_wire_deleted(i)) {
                    get_by_wire_ordinal(i, buf, tape, parent, fn, parent_slot, arena).validate_deep();
                }
            }
        }
        for (ChildView* c : appended_items_) {
            c->validate_deep();
        }
    }

    void apply_in_place_patches(uint8_t* target, uint32_t base_offset) const noexcept {
        if (cleared_ || same_size_count_ == 0U) return;
        for (size_t i = 0; i < active_states_.size(); ++i) {
            if (active_states_[i] == STATE_SAME_SIZE && active_items_[i] != nullptr) {
                active_items_[i]->apply_in_place_patches(target, base_offset);
            }
        }
    }

    uint32_t resolve_ordinal(uint32_t tape_idx, uint16_t aux_hint) const noexcept {
        if (aux_hint < 0xFFFFU) return aux_hint;
        auto it = std::lower_bound(item_tape_idx_.begin(), item_tape_idx_.end(), tape_idx);
        return static_cast<uint32_t>(it - item_tape_idx_.begin());
    }

    void write_dirty_entry(uint32_t tape_idx, uint16_t aux_hint, uint32_t field_number, WireWriter& w) const noexcept {
        uint32_t ord = resolve_ordinal(tape_idx, aux_hint);
        write_submessage_single_pass(field_number, w, [this, ord](WireWriter& cw) {
            active_items_[ord]->write_spliced_to(cw);
        });
    }

    void write_appended(uint32_t field_number, WireWriter& w) const noexcept {
        for (const ChildView* c : appended_items_) {
            write_submessage_single_pass(field_number, w, [c](WireWriter& cw) {
                c->write_spliced_to(cw);
            });
        }
    }

    size_t max_extra_serialized_size(uint32_t t_size) const noexcept {
        size_t sz = 0;
        if (!cleared_ && var_size_count_ > 0U) {
            for (size_t i = 0; i < active_states_.size(); ++i) {
                if (active_states_[i] == STATE_VAR_SIZE && active_items_[i] != nullptr) {
                    size_t isz = active_items_[i]->max_serialized_size();
                    sz += t_size + varint32_size(static_cast<uint32_t>(isz)) + isz;
                }
            }
        }
        for (const ChildView* c : appended_items_) {
            size_t isz = c->max_serialized_size();
            sz += t_size + varint32_size(static_cast<uint32_t>(isz)) + isz;
        }
        return sz;
    }

    size_t max_extra_serialized_size_mut(uint32_t t_size) {
        size_t sz = 0;
        if (!cleared_ && var_size_count_ > 0U) {
            for (size_t i = 0; i < active_states_.size(); ++i) {
                if (active_states_[i] == STATE_VAR_SIZE && active_items_[i] != nullptr) {
                    size_t isz = active_items_[i]->max_serialized_size();
                    sz += t_size + varint32_size(static_cast<uint32_t>(isz)) + isz;
                }
            }
        }
        for (ChildView* c : appended_items_) {
            size_t isz = c->max_serialized_size();
            sz += t_size + varint32_size(static_cast<uint32_t>(isz)) + isz;
        }
        return sz;
    }
};

} // namespace lazyproto::detail
