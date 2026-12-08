# Neo Proto-Processor: Data-Specified, Profile-Guided, Agent-Synthesized High-Performance Protobuf & Data Processing

> **Document Purpose**: Technical architecture specification, wire-format design, AI-agent optimization harness specification, industry landscape survey (2025–2026), and complete hardware-verified benchmark report for building a next-generation ("Neo-Planner") Protobuf and recurring data-processing optimization system.

---

## 1. Executive Summary & Core Thesis

High-volume streaming and batch pipelines (Kafka → Flink, raw log lakes → Spark, RPC gateways, telemetry routers) spend a disproportionate share of CPU cycles and JVM garbage-collection time decoding wide Protobuf/JSON messages when downstream business logic only touches **10%–35% of fields** and filters out **75%–98% of records**.

Across our investigation and working prototypes in [`proto-processor/`](../proto-processor/), we proved three compounding architectural leaps over official `libprotobuf`, streaming pull parsers (`protozero`), and generic lazy tape parsers (`lazy-proto`):

| Architecture Generation | Core Mechanism | Single-Core Analytics (`8.4 KB/rec`) | Single-Core Gateway Transform | Wire Compatibility | Arbitrary User Logic? |
| :--- | :--- | ---: | ---: | :--- | :--- |
| **Baseline: Pure Python** | Dynamic decode + Python `process(msg)` | `154,200–252,190 ns/rec` (`0.05 GB/s`) | `168,400 ns/rec` | Standard Proto3 | Yes |
| **Baseline: Official `libprotobuf`** | Full eager tree parse + serialize | `2,694–2,820 ns/rec` (`3.0 GB/s`) | `3,088–3,129 ns/rec` | Standard Proto3 | Yes (manual C++) |
| **Generic Fast Parsers** (`protozero` / `lazy-proto`) | Streaming pull / lazy wire tape | `542–576 ns/rec` (`14.6–15.5 GB/s`) | `601–615 ns/rec` | Standard Proto3 | Manual C++ |
| **Gen 1: Proto-Processor Compiler** | Static projection + `MLP-8x` + canonical early-exit + PGO | **`189.7 ns` Strict / `16.0 ns` Canon** (`44.2 / 525.2 GB/s`) | **`259.5 ns` Strict / `218.1 ns` Canon** (`32.3 / 38.4 GB/s`) | Standard Proto3 | Restricted AST subset |
| **Gen 2: Writer–Reader Indexed Co-Design** | Reader-generated `LayoutSpec` + field `1023` O(1) offset header (`+0.94%` bytes) + Hot-Prefix reordering | **`8.0 ns/rec`** (**`1,056 GB/s`**, `336× vs PB`; **`1.3 ns` @ 16T**) | **`120.6 ns/rec`** (**`70.2 GB/s`**, `25.6× vs PB`; **`34.5 ns` @ 16T**) | **100% valid Proto3** + auto fallback | Any supported writer |
| **Gen 3: AI-Era Agent Harness ("Neo-Planner")** | Perf SDK + deterministic ASan/UBSan/Fuzz/Holdout verifier + `SKILL.md` iterative agent rewriting | **`220.1 ns` Strict / `54.1 ns` Canon** on complex arbitrary Python (`1,146×–4,659× vs Py`) | Arbitrary transforms & UDFs | Standard Proto3 or Indexed | **100% arbitrary Python/SQL/UDF** |

---

## 2. Pillar I: Domain-Specific Proto-Processor Architecture (Standard Wire)

### 2.1 Compilation & Synthesis Pipeline

When the system receives `(schema.proto, process.py, sample_data.bin)`, it exploits information unavailable to any generic parser:

```mermaid
flowchart LR
    P["schema.proto"] --> S["Schema Loader (protoc FileDescriptorSet)"]
    U["process.py (User Logic)"] --> A["AST / Dataflow Analyzer"]
    D["sample_data.bin"] --> PR["Wire Distribution Profiler"]
    S --> A
    S --> PR
    A --> IR["Typed ProcessorPlan (Live Tree, Predicates, Mutations)"]
    PR --> PROF["SampleProfile (Tag Order, Canonicality, Sizes)"]
    IR --> CG["C++20 Code Synthesizer"]
    PROF --> CG
    CG --> K1["Strict Proto3 + MLP-8x Kernel"]
    CG --> K2["Canonical Early-Exit Kernel"]
    K1 --> VER["Golden-Truth Verifier + ASan/UBSan + PGO"]
    K2 --> VER
    D --> VER
    U --> VER
```

Reference implementation: [`proto_schema.py`](../proto-processor/framework/proto_schema.py), [`py_analyzer.py`](../proto-processor/framework/py_analyzer.py), [`sample_profiler.py`](../proto-processor/framework/sample_profiler.py), [`codegen_cpp.py`](../proto-processor/framework/codegen_cpp.py), [`cli.py`](../proto-processor/framework/cli.py).

### 2.2 Key Microarchitectural Optimizations

1. **Static Field Projection & Dead-Field Elimination**
   - Unused fields (e.g., 4 KB `payload`, `buyer_name`, `trace_id`, `user.email`, `item.description`) never allocate, never decode, and never write tape entries — they advance `p` in-register (`p += len`, `p += 8`, or SWAR varint skip).
2. **Deferred Nested & Repeated Span Capture + Staged Predicate Pushdown**
   - Top-level scan never descends into nested singular submessages (`user`) or repeated submessages (`items`); it captures only byte spans (`Span{ptr, len}` or contiguous `[items_begin, items_end)`).
   - Predicates execute in strict cost order: **Stage 1 (Root Scalars) → Stage 2 (Deferred `user` leaves) → Stage 3 (Deferred `items` loop, reached by only ~2.3%–5% of records)**.
3. **Profile-Guided Speculative Straight-Line Tag Dispatch**
   - Uses `SampleProfile.dominant_tag_order` to emit branch-predicted straight-line checks (`if (p < end && *p == 0xXX) [[likely]]`), eliminating indirect `switch` jump-table dispatch on 99.9%+ of records while keeping a full `while (p < end) switch (tag)` fallback for 100% Strict Proto3 compliance (out-of-order tags, duplicate singular last-one-wins, merged submessages, unknown fields).
4. **Branchless BMI2 `_pext_u64` / SWAR Varint Primitives**
   - 1-byte varints take a single `int8_t >= 0` fast path; 2–8 byte varints decode branchlessly in ~5 instructions using `_pext_u64(word, (lsb - 1) & 0x7F7F7F7F7F7F7F7FULL)` + `__builtin_ctzll(term)` (verified safe with `end - p >= 8` guard and scalar tail for 9–10 byte varints).
5. **Breaking the Single-Core Pointer-Chasing Wall via 8-Way Interleaved MLP (`MLP-8x`)**
   - **Root-cause bottleneck discovery**: On messages containing ~50 repeated `LineItem`s (~80 B each, spanning 1–2 cache lines per item), single-record wire scanning (`protozero`, `lazy-proto`, and 1-way strict PPF) all hit an identical **~500–575 ns/rec (~15–17 GB/s)** wall. The culprit is a **50-hop serial pointer-chasing dependency chain** (`p -> load len -> p += len -> next load`), starving the CPU's Load/Store Queue of Memory-Level Parallelism (MLP).
   - **Fix**: Process **8 records in lockstep** inside `skip_repeated_len_mlp8<0x32>` ([`proto_perf_kit.hpp`](../proto-processor/harness/proto_perf_kit.hpp#L179-L208)). Eight independent cache-miss chains execute concurrently in the Out-of-Order ROB, boosting 1-core Strict Proto3 throughput by **2.65×** (`503.7 ns` → **`189.7 ns/rec`**, **`44.2 GB/s`** on one core) while falling back per-lane to `process_strict` if any lane has trailing/out-of-order bytes.
6. **Zero-Tape Wire-Span Splicing (for Transform / Redact / Gateway Pipelines)**
   - Instead of materializing a 60-entry wire tape to patch 2 fields and delete 1 field, the kernel records only the `2–3` mutated/deleted byte spans on the stack (`EditSpan edits[16]`) and emits the untouched ~8 KB message body via **2–3 contiguous `memcpy` calls**.
7. **Strict Proto3 vs. Canonical Early-Exit Contract**
   - **Strict Proto3 (`MLP-8x`)**: 100% wire-spec compliant for untrusted/arbitrary producers; scans to EOF to respect Proto3's last-one-wins rule.
   - **Canonical Early-Exit**: Opt-in when producers emit standard ascending-unique Protobuf wire format (verified at 100% on `sample_data.bin`). Rejects `status != 2` at **byte ~30 of an 8.4 KB message** (~99.6% of bytes never touch L1/L2 cache), reaching **`16.0 ns/rec` (`525.2 GB/s`)** on 1 core with 2-pass GCC PGO.

---

## 3. Pillar II: Writer–Reader Co-Designed Protobuf-Compatible Indexed Binary

When both Writer and Reader are controlled (e.g., Kafka producer + Flink/Spark consumer, internal RPC pipelines, bronze-layer storage writers), the **Reader automatically synthesizes a `LayoutSpec`** ([`layout_spec.py`](../proto-processor/framework/layout_spec.py)) that the Writer uses to produce **100% standard-Protobuf-valid binary** with O(1) direct field access.

### 3.1 Wire Format Specification (`PPF1`)

```
Byte 0       2   3                                         3+P   ~80..200             ~200..8458
┌────────────┬───┬──────────────────────────────────────────┬───────────────────────┬──────────────────────────┐
│ 0xFA, 0x3F │ P │ PpfHeader (magic="PPF1", layout_id,      │     HOT PREFIX        │       COLD SUFFIX        │
│ field 1023 │len│ total_msg_len, flags, uint32 off[K])     │ status, total_cents,  │ repeated LineItem items  │
│ (WT_LEN=2) │   │ (unknown field to legacy libprotobuf)    │ updated_at, auth_tok, │ (qty, price FIRST/item), │
└────────────┴───┴──────────────────────────────────────────┴ order_id, user(city,  │ buyer_name, payload(4KB),│
                                                            │ vip FIRST)            │ trace_id                 │
                                                            └───────────────────────┴──────────────────────────┘
```

- **Header Field**: Reserved unknown length-delimited field `1023` (`tag = (1023 << 3) | 2 = 0x3FFA` → varint bytes `0xFA, 0x3F`), payload `< 128 B` (1-byte length varint).
- **Direct Nested & Span Offsets**: `PpfHeader.off[]` stores `uint32_t` byte offsets from byte `0` directly to:
  - Root predicate/projected/mutated scalar values (`off_status_val`, `off_total_cents_val`, `off_order_id_val`, `off_updated_at_fixed64_val`)
  - Mutated/redacted record spans (`[off_auth_token_rec_start, off_auth_token_rec_end)`)
  - **Nested leaf values inside `user`** (`off_user_city_val`, `off_user_vip_level_val`) — zero submessage framing decode!
  - Contiguous repeated block spans (`[off_items_begin, off_items_end)`) — O(1) jump straight to items!
- **Single-Pass Zero-Allocation Writer** ([`ppf_indexed_layout.hpp`](../proto-processor/gen/ppf_indexed_layout.hpp#L112-L246)):
  - Reserves `HDR_WIRE_BYTES` at byte `0`, writes Hot Prefix → Cold Suffix in **one forward pass** (eliminating `libprotobuf`'s two-pass `ByteSizeLong()` pre-walk via reserve-1-byte length backpatching for `< 128 B` submessages), and backpatches `PpfHeader` at byte `0` with one `memcpy`.
- **Downstream-Preserving O(1) Gateway Splicing**:
  - Because `auth_token` sits in the Hot Prefix, Gateway Redact copies `[0..auth_s)` (~100 B), patches `status = 3` (1 B) and `updated_at_fixed64` (8 B) in-place, copies `[auth_e..len)` (~8.2 KB) in **one single `memcpy` with zero field scanning**, and subtracts `delta = auth_e - auth_s` from subsequent offsets in `PpfHeader` so **downstream PPF readers retain O(1) access**.

### 3.2 Compatibility, Safety & Evolution Guardrails

1. **100% Legacy `libprotobuf` Compatibility**: Unmodified `libprotobuf` skips field `1023` as an unknown field and parses every real field identically (verified field-by-field on both Writer and Gateway outputs).
2. **Legacy Middleware Re-Serialization Safety**: If a non-PPF `libprotobuf` service parses, mutates, and re-serializes a PPF message, `libprotobuf` writes known fields `1..10` first and appends unknown field `1023` at the **end**. Our reader validates in 3 instructions:
   ```cpp
   data[0] == 0xFA && data[1] == 0x3F && data[2] == HDR_PAYLOAD_BYTES &&
   hdr.magic == 0x31465050 && hdr.layout_id == EXPECTED_LAYOUT_ID && hdr.total_msg_len == len
   ```
   Any mismatch triggers **instant automatic fallback to `Strict Proto3`**, preventing stale-offset reads.
3. **Rolling Deployment / Layout Evolution**: `layout_id` is a 32-bit Blake2b hash of `(schema, hot_order, cold_order, slots)`. Upgraded readers can dispatch a small table of recent `layout_id`s or fall back seamlessly to `Strict MLP-8x` during rollouts.
4. **Small-Message Cutoff & Hashing Caveat**: Skip emitting `_ppf_hdr` for tiny messages (`< 256 B`) where fixed overhead outweighs skip gain; note that Hot-Prefix reordering changes raw wire byte order relative to ascending Protobuf serialization if downstream systems hash raw wire bytes.

---

## 4. Pillar III: AI-Era Agent-Driven Optimization Harness ("Neo-Planner")

Instead of maintaining a brittle 20,000-line AST compiler that breaks on complex business logic, we treat **an LLM coding agent as the optimizing compiler** inside a **deterministic, un-cheatable verification & profiling harness**.

```mermaid
flowchart TD
    IN["User Inputs: schema.proto + arbitrary spec.py + sample_data.bin"] --> INIT["harness.py init"]
    INIT --> PROF["profile.md (Tag order, sizes, ISA, Py baseline)"]
    INIT --> ORC["Golden Oracle: Verify + Hidden Holdout + 25 Adversarial Proto3 Fuzz Cases"]
    PROF --> AGENT["LLM Coding Agent + SKILL.md + proto_perf_kit.hpp"]
    AGENT --> CAND["candidate.cpp (Rewritten C++20 Kernel)"]
    CAND --> G1["Gate 1: -Werror + ASan + UBSan + Verify + Holdout + Fuzz + 1T/4T Parity"]
    ORC --> G1
    G1 -- "FAIL (exact diff / sanitizer trace)" --> AGENT
    G1 -- "PASS (0 mismatches, 0 UB)" --> G2["Gate 2: -O3 -march=native (+PGO) Bench + rdtsc + operator new Alloc Tracker"]
    G2 --> G3["Gate 3: history.jsonl Ledger + best_*.cpp Snapshot + objdump asm"]
    G3 -- "Profile / ASM Feedback" --> AGENT
```

### 4.1 Core Harness Components

1. **Reusable Perf SDK** ([`proto_perf_kit.hpp`](../proto-processor/harness/proto_perf_kit.hpp)): ~370 lines of verified BMI2/SWAR varint primitives, `skip_repeated_len_mlp8`, single-pass writers, `IndexedHeader<N>`, and persistent `ThreadPool`.
2. **Deterministic Verification & Benchmarking Harness** ([`harness.py`](../proto-processor/harness/harness.py)):
   - `init`: Profiles `sample_data.bin`, splits into `verify` + hidden `holdout`, **auto-synthesizes 25 adversarial Proto3 fuzz mutations** (empty message, reversed fields, interleaved repeated fields, injected unknown fields of all 4 wire types, duplicate singular last-one-wins, split merged nested submessages), and records the Python golden oracle.
   - `eval`: Enforces `-Wall -Wextra -Werror`, ASan + UBSan, exact per-record equivalence on `verify` + `holdout` + `fuzz`, `process_one == process_batch(1T) == process_batch(4T)` parity, global `operator new` heap allocation tracking (`0 B/op` check), `rdtsc` cycle counting, 1T/16T throughput, optional 2-pass PGO, and ledger snapshots (`history.jsonl`).
   - `asm`: Disassembles any hot compiled symbol (`objdump -d -M intel`) so the agent can inspect register spills, inlining, and BMI2/SIMD codegen.
3. **Agent Optimization Skill** ([`SKILL.md`](../proto-processor/harness/SKILL.md)): Codifies the systematic optimization ladder (Projected Switch → Deferred Spans & Predicate Pushdown → Speculative Straight-Line Tags → `MLP-8x` on pointer-chase plateau → ASM Inspection → Canonical Early-Exit / PGO / Indexed Co-Design) and hard anti-cheating rules.

---

## 5. Pillar IV: Extending to Recurring Spark & Flink Jobs (Neo-Planner Vision & Landscape)

### 5.1 Integration Points in Spark & Flink

Recurring daily/hourly ETL, feature engineering, and streaming jobs (>50% of enterprise compute) are the ideal production target:

1. **Batched Native Protobuf/JSON Ingress**: Plug agent-synthesized C++/Rust batch scanners into Flink (Panama FFM / JNI / `gluten-flink`) or Spark (Arrow C Data Interface) to filter 80–95% of raw Kafka/log bytes before JVM allocation/GC occurs.
2. **Eliminating Silent Native Fallbacks on Custom UDFs**: Profile yesterday's Spark event log / Flink flamegraph → isolate custom Python/Java UDFs or `ProcessFunction`s that force Gluten/Comet/Auron to fall back to JVM → run the offline harness on a 100 MB production slice → synthesize a verified Velox C++ / DataFusion Rust UDF → promote via shadow run.
3. **Co-Designed Storage & State Layouts**: Feed recurring downstream access profiles back to upstream Kafka Protobuf producers (`IndexedHeader`), Parquet/Iceberg clustering/column order, or Flink RocksDB state encodings.
4. **Drift Guardrails**: Maintain automatic fallback to `Strict` / generic execution on layout mismatch and trigger offline re-evolution when telemetry detects selectivity or schema drift.

### 5.2 Active Research & Open-Source Landscape (2025–2026)

| Category | Project / Paper | Key Contribution | Open Gap Addressed by This Design |
| :--- | :--- | :--- | :--- |
| **Agent-Synthesized Query Engines** | **GenDB** ([arXiv:2603.02081](https://arxiv.org/abs/2603.02081)) & **GenDB-V** ([arXiv:2611.02779](https://arxiv.org/abs/2611.02779), [`GenLang-V/GenDB-V`](https://github.com/GenLang-V/GenDB-V)) | Cornell multi-agent pipeline (Workload Analyzer → Storage/Index Designer → Planner → C++/Verus-verified Rust synthesis) beating DuckDB/Umbra on OLAP SQL. | Single-node relational OLAP; does not yet target distributed Spark/Flink streaming or wire-level Protobuf co-design. |
| **Evolutionary Systems Agents** | **ADRS** (*"Barbarians at the Gate"*, UC Berkeley) + **`OpenEvolve` / `EvoX` / `SkyDiscover`**, DeepMind **`AlphaEvolve`**, **`GEPA`** ([`gepa-ai/gepa`](https://github.com/gepa-ai/gepa)) | White-box LLM code evolution driven by automated evaluators and rich profiler/compiler feedback traces. | General search controllers; need domain-specific Protobuf/Spark/Flink Perf SDKs and adversarial wire/SQL fuzz oracles. |
| **Profiler-Guided Code Agents** | **`PerfAgent`**, PyTorch **`KernelAgent`**, **`KernelBench-Verified`**, **`DataKernelBench`** | Closed-loop hardware-profiler/counter feedback pushing coding agents past the first passing patch while preventing reward hacking. | Focused mostly on GPU/Triton kernels or general Python repos; our harness brings this directly to CPU wire/data-processing kernels. |
| **Spark/Flink Native Substrates** | **Apache Gluten + Meta Velox** (`gluten-flink`), **DataFusion Comet**, **Apache Auron**, **Databricks Photon**, **Microsoft Peregrine** | Vectorized C++/Rust SQL backends for Spark/Flink and historical trace specialization for recurring jobs. | Generic operator engines still fall back on custom UDFs, complex Flink `ProcessFunction`s, and wide Protobuf/JSON ingest. |

---

## 6. Verified Benchmark Results

### 6.1 Testbed & Dataset Specification

- **Hardware**: AMD Ryzen 7 7840HS (8C / 16T, AVX-512, AVX2, BMI2), Linux
- **Compiler & Baselines**: GCC 15.2.0 (`-O3 -march=native -std=c++20`), `libprotobuf 3.21.12`, Mapbox `protozero v1.8.2`, `lazy-proto` C++20 (`OrderEnvelopeView`), Python 3.14.4
- **Schema**: [`proto/order_envelope.proto`](../proto/order_envelope.proto) (`OrderEnvelope`: 10 root fields, nested `UserProfile`, ~50 `repeated LineItem`s, 4 KB `bytes payload`; 18 leaf fields total)
- **Dataset**: 20,000 official-`libprotobuf` serialized records (`159.86 MiB`, avg `8,381 B/rec`), generated by [`generate_sample.cpp`](../proto-processor/data/generate_sample.cpp)
- **Verification**: All C++ benchmarks passed **ASan + UBSan** with 0 errors, exact checksum parity across all engines, and 0 mismatches against pure-Python golden truth (including adversarial Proto3 wire edge cases).

---

### 6.2 Table 1 — Standard Wire: Sparse Analytics (`analytics_processor.py`, 7/18 fields live, 2.34% match)

Source: [`benchmark_all.cpp`](../proto-processor/bench/benchmark_all.cpp), [`analytics_processor.py`](../proto-processor/examples/analytics_processor.py). Non-PGO `-O3` baselines used for apples-to-apples speedups.

| Engine | Latency | Throughput | Effective Wire Scan | Speedup vs `libprotobuf` |
| :--- | ---: | ---: | ---: | ---: |
| Pure Python (`process.py`, 1T) | 154,200 ns/rec | 0.006 M rec/s | 0.05 GB/s | 0.02× |
| Official `libprotobuf 3.21` (Reuse, 1T) | 2,819.7 ns/rec | 0.35 M rec/s | 2.97 GB/s | 1.0× |
| Official `libprotobuf 3.21` (Arena, 1T) | 4,727.2 ns/rec | 0.21 M rec/s | 1.77 GB/s | 0.6× |
| Mapbox `protozero v1.8.2` (Manual, 1T) | 541.6 ns/rec | 1.85 M rec/s | 15.47 GB/s | 5.2× |
| `lazy-proto` C++20 (`OrderEnvelopeView`, 1T) | 575.6 ns/rec | 1.74 M rec/s | 14.56 GB/s | 4.9× |
| PPF Compiled C++20 (Strict Proto3 1-way, 1T) | 503.7 ns/rec | 1.99 M rec/s | 16.64 GB/s | 5.6× |
| **PPF Compiled C++20 (Strict `MLP-8x`, 1T)** | **189.7 ns/rec** | **5.27 M rec/s** | **44.18 GB/s** | **14.9×** (**2.9× vs PZ**) |
| **PPF Compiled C++20 (Canonical Exit, 1T)** | **20.7 ns/rec** | **48.41 M rec/s** | **405.71 GB/s** | **136.5×** |
| **PPF Compiled C++20 (Canonical Exit + PGO, 1T)** | **16.0 ns/rec** | **62.66 M rec/s** | **525.19 GB/s** | **176.2×** (**~9,600× vs Py**) |
| **PPF Compiled C++20 (Strict `MLP-8x` + PGO, 16T)** | **85.3 ns/rec** | **11.72 M rec/s** | **98.26 GB/s** | **33.1×** |
| **PPF Compiled C++20 (Canonical Exit, 16T)** | **2.8 ns/rec** | **355.02 M rec/s** | **2,975.44 GB/s** | **1,001×** |

*End-to-end zero-copy Python `mmap` + `ctypes` invocation ([`run_from_python.py`](../proto-processor/examples/run_from_python.py), including stream frame indexing per call): `284.9 ns/rec` (`29.4 GB/s`, Strict `MLP-8x` 1T), `55.9 ns/rec` (`150.1 GB/s`, Canonical 1T), `31.1 ns/rec` (`269.8 GB/s`, Canonical 16T).*

---

### 6.3 Table 2 — Standard Wire: Gateway Filter + Redact + Patch + Forward (`gateway_redact.py`, 3/18 fields live, 25.7% match)

Source: [`benchmark_all.cpp`](../proto-processor/bench/benchmark_all.cpp), [`gateway_redact.py`](../proto-processor/examples/gateway_redact.py).

| Engine | Latency | Throughput | Effective Wire Scan | Speedup vs `libprotobuf` |
| :--- | ---: | ---: | ---: | ---: |
| Pure Python (`process.py`, 1T) | 168,400 ns/rec | 0.006 M rec/s | 0.05 GB/s | 0.02× |
| Official `libprotobuf 3.21` (Reuse, 1T) | 3,129.2 ns/rec | 0.32 M rec/s | 2.68 GB/s | 1.0× |
| Mapbox `protozero v1.8.2` (Manual, 1T) | 600.5 ns/rec | 1.67 M rec/s | 13.96 GB/s | 5.2× |
| `lazy-proto` C++20 (`OrderEnvelopeView`, 1T) | 614.8 ns/rec | 1.63 M rec/s | 13.63 GB/s | 5.1× |
| PPF Compiled C++20 (Zero-Tape Strict, 1T) | 539.2 ns/rec | 1.85 M rec/s | 15.54 GB/s | 5.8× |
| **PPF Compiled C++20 (Strict `MLP-8x`, 1T)** | **259.5 ns/rec** | **3.85 M rec/s** | **32.29 GB/s** | **12.1×** (**2.4× vs LP**) |
| **PPF Compiled C++20 (Zero-Tape Canonical, 1T)** | **218.1 ns/rec** | **4.59 M rec/s** | **38.43 GB/s** | **14.3×** |
| **PPF Compiled C++20 (Strict `MLP-8x`, 16T)** | **102.3 ns/rec** | **9.77 M rec/s** | **81.89 GB/s** | **30.6×** |
| **PPF Compiled C++20 (Zero-Tape Canonical, 16T)** | **34.1 ns/rec** | **29.32 M rec/s** | **245.74 GB/s** | **91.8×** |

---

### 6.4 Table 3 — Writer–Reader Co-Designed Indexed Binary (`PPF1`, `+79 B/rec` = `+0.94%` footprint)

Source: [`benchmark_indexed.cpp`](../proto-processor/bench/benchmark_indexed.cpp), [`ppf_indexed_layout.hpp`](../proto-processor/gen/ppf_indexed_layout.hpp). 100% official `libprotobuf` round-trip compatibility + legacy middleware re-serialization fallback verified.

| Workload & Engine | Latency | Throughput | Effective Bandwidth | Speedup vs `libprotobuf` |
| :--- | ---: | ---: | ---: | ---: |
| **Write**: Official `libprotobuf 3.21` (Reuse, 1T) | 2,920.9 ns/rec | 0.34 M rec/s | 2.87 GB/s | 1.0× |
| **Write**: Official `libprotobuf 3.21` (Arena, 1T) | 4,874.0 ns/rec | 0.21 M rec/s | 1.72 GB/s | 0.6× |
| **Write: PPF Single-Pass Indexed Writer (0 alloc, 1T)** | **862.9 ns/rec** | **1.16 M rec/s** | **9.80 GB/s** | **3.4×** |
| **Write: PPF Single-Pass Indexed Writer (16T Pool)** | **256.8 ns/rec** | **3.89 M rec/s** | **32.94 GB/s** | **11.4×** |
| **Analytics Read**: Official `libprotobuf 3.21` (Std wire, 1T) | 2,694.4 ns/rec | 0.37 M rec/s | 3.11 GB/s | 1.0× |
| **Analytics Read**: PPF Strict `MLP-8x` (Std wire, 1T) | 191.0 ns/rec | 5.24 M rec/s | 43.86 GB/s | 14.1× |
| **Analytics Read**: PPF Canonical Early-Exit (Std wire, 1T) | 20.1 ns/rec | 49.85 M rec/s | 417.73 GB/s | 134.3× |
| **Analytics Read: PPF Indexed O(1) Layout (PPF wire, 1T)** | **8.0 ns/rec** | **124.88 M rec/s** | **1,056.22 GB/s** | **336.5×** (**2.5× vs Canon**) |
| **Analytics Read: PPF Indexed O(1) Layout (PPF wire, 16T)** | **1.3 ns/rec** | **770.77 M rec/s** | **6,519.25 GB/s** | **2,076.8×** |
| **Gateway Transform**: Official `libprotobuf 3.21` (Std wire, 1T) | 3,088.4 ns/rec | 0.32 M rec/s | 2.71 GB/s | 1.0× |
| **Gateway Transform**: `lazy-proto` C++20 View (Std wire, 1T) | 607.6 ns/rec | 1.65 M rec/s | 13.79 GB/s | 5.1× |
| **Gateway Transform**: PPF Zero-Tape Canonical (Std wire, 1T) | 216.3 ns/rec | 4.62 M rec/s | 38.73 GB/s | 14.3× |
| **Gateway Transform: PPF Indexed O(1) Splice (PPF wire, 1T)** | **120.6 ns/rec** | **8.29 M rec/s** | **70.15 GB/s** | **25.6×** (**5.0× vs LP**) |
| **Gateway Transform: PPF Indexed O(1) Splice (PPF wire, 16T)** | **34.5 ns/rec** | **28.95 M rec/s** | **244.90 GB/s** | **89.4×** |

---

### 6.5 Table 4 — Live Agent-Driven Harness Optimization Trajectory (Complex Arbitrary Python)

Workload: [`example_task/spec.py`](../proto-processor/harness/example_task/spec.py) — compound `(status == 2 or status == 3) and total_cents >= 40000`, `double` check `user.score >= 75.0`, `user.email.endswith(...)`, `if/elif/else` city tiering, `item.sku.startswith("SKU-2026-1")`, `max_line_cents`, and post-loop filter `weighted_rev >= 100000` (5.00% match rate). All iterations verified on 500 verify + 300 hidden holdout + 25 auto-synthesized adversarial Proto3 fuzz records under ASan/UBSan (`-Werror`).

| Iter | Mode | PGO | 1T Latency | 1T Scan | 16T Latency | 16T Scan | Heap Allocs | vs Python | Rewrite Strategy |
|---:|---|---:|---:|---:|---:|---:|---:|---:|---|
| — | Pure Python | — | 252,190 ns | 0.03 GB/s | — | — | — | 1× | Unmodified [`spec.py`](../proto-processor/harness/example_task/spec.py) |
| 0 | `strict` | No | 563.5 ns | 14.87 GB/s | 152.4 ns | 54.99 GB/s | 0 B | 448× | Projected `switch` baseline |
| 1 | `strict` | No | 524.4 ns | 15.98 GB/s | 155.6 ns | 53.87 GB/s | 0 B | 481× | Speculative straight-line tags + contiguous `items` span |
| **2** | **`strict`** | **No** | **220.1 ns** | **38.09 GB/s** | **88.7 ns** | **94.47 GB/s** | **0 B** | **1,146×** | **`MLP-8x` lockstep repeated skip ([`candidate.cpp`](../proto-processor/harness/example_task/candidate.cpp))** |
| 3 | `strict` | Yes | 222.0 ns | 37.76 GB/s | 89.2 ns | 93.91 GB/s | 0 B | 1,136× | 2-pass PGO (memory-bound; harness kept Iter 2 as best) |
| **4** | **`canonical`** | **Yes** | **54.1 ns** | **154.83 GB/s** | **3.2 ns** | **2,604.44 GB/s** | **0 B** | **4,659×** | **Canonical early-exit + inner `user` short-circuit + PGO ([`candidate_canonical.cpp`](../proto-processor/harness/example_task/candidate_canonical.cpp))** |

---

## 7. Artifact Map & Reproduction Commands

- **End-to-End Compiler + Standard Wire Benchmarks**: [`proto-processor/run_demo.sh`](../proto-processor/run_demo.sh)
  ```bash
  ./proto-processor/run_demo.sh
  ```
- **Writer–Reader Indexed Layout Co-Design + Benchmarks**: [`gen_layout.py`](../proto-processor/framework/gen_layout.py), [`benchmark_indexed.cpp`](../proto-processor/bench/benchmark_indexed.cpp)
  ```bash
  PYTHONPATH=proto-processor python3 -m framework.gen_layout
  ./proto-processor/bench/benchmark_indexed
  ```
- **AI Agent Optimization Harness + SDK + Skill**: [`harness.py`](../proto-processor/harness/harness.py), [`proto_perf_kit.hpp`](../proto-processor/harness/proto_perf_kit.hpp), [`SKILL.md`](../proto-processor/harness/SKILL.md)
  ```bash
  python3 proto-processor/harness/harness.py status --workdir proto-processor/harness/example_task/work
  python3 proto-processor/harness/harness.py eval \
    --workdir proto-processor/harness/example_task/work \
    --candidate proto-processor/harness/example_task/candidate.cpp \
    --mode strict --note "re-verify best strict"
  ```
