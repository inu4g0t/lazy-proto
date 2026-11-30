# Lazy-Proto 技术总结报告：分层架构（Lower Level + Java Compat）与真实官方基线对比

> **报告概述**：本报告基于统一 Schema [proto/order_envelope.proto](/home/inu4g0t/t3work/lazy-proto/proto/order_envelope.proto)，对 `lazy-proto` 的两层设计——**Lower Level（Java `io.lazyproto.core` + C++20 无兼容 Input-Bytes Wrapper）**与 **Java Intermediate Compat Layer（`Message`/`Builder` 兼容）**——与真实官方 `protoc 3.25.5` (Java) / `libprotobuf 3.21.12` (C++) 及手写 Eager 基线进行了同生命周期、同输出缓冲口径（含对称防 DCE 保活）的交叉验证与微基准评测。

---

## 1. 三级模式定位与核心算法创新

> **聚焦特定场景原则**：本项目定位于单线程高吞吐数据面（EventLoop / Thread-per-Core 网关、RPC 代理、路由、脱敏、字段富化、多路扇出），**不试图覆盖全场景通用 Protobuf 需求**。

1. **Mode 1 — Lower Level Core（主推荐，零官方依赖）**：
   - **Java `io.lazyproto.core`**（[`WireTape`](lazy-proto-core/src/main/java/io/lazyproto/core/WireTape.java)、[`RawOrderEnvelope`](lazy-proto-core/src/main/java/io/lazyproto/core/RawOrderEnvelope.java)、[`RawWireView`](lazy-proto-core/src/main/java/io/lazyproto/core/RawWireView.java)）与 **C++20**（[`cpp/lazy_proto.hpp`](cpp/lazy_proto.hpp)：`WireView` / `OrderEnvelopeView`）：
   - 零 `protobuf` 官方接口依赖，单线程可变 Input-Bytes Wrapper：单层浅扫描（SWAR Varint 跳过）+ 读写统一缓存 + 自动脏传播 + 4 级拼接序列化（FP0 直通、FP1 原地修补、FP2 连续区间合并、FP3 单遍投机长度回填）。
   - **C++ 定位**：**不追求任何 `google::protobuf::Message` 接口兼容**，直接交付纯 Lower Level。
2. **Mode 2 — Non-Thread-Safe Java Compat（推荐兼容模式：`MutableCompat`）**：
   - [`AbstractMutableCompatMessage`](lazy-proto-compat/src/main/java/io/lazyproto/runtime/AbstractMutableCompatMessage.java) + [`MutableOrderProto`](lazy-proto-compat/src/main/java/io/lazyproto/model/MutableOrderProto.java)：放弃多线程不可变快照共享，将 `Message` + `Message.Builder` + `OrBuilder` 合一为单层轻量适配器直接包装 `lazy-proto-core`（零锁、零 COW、零 Base/Overlay 拆分，~750 行），性能几乎追平 Mode 1（全非 `String` 场景 **`0 B/op`**）。
3. **Mode 3 — Thread-Safe Immutable Compat（不推荐 · 已冻结开发 / Frozen）**：
   - [`AbstractLazyMessage`](lazy-proto-compat/src/main/java/io/lazyproto/runtime/AbstractLazyMessage.java) / `ImmutableWireBase` / `WireOverlay` / `WireMergeEngine` / [`LazyOrderProto`](lazy-proto-compat/src/main/java/io/lazyproto/model/LazyOrderProto.java) / [`ProtoDocument`](lazy-proto-compat/src/main/java/io/lazyproto/dynamic/ProtoDocument.java)：采用不可变底座 + 外挂 COW Overlay 换取多线程只读快照安全，引入 ~6× 代码复杂度与显著重写入分配税。**现已冻结开发**，仅保留为历史对比基线；跨线程异步发送推荐在 Mode 1/Mode 2 出口通过 `copyEncodedBytes()` / `toByteArray()` / C++ `shared_encoded_bytes()` 交接不可变字节。

---

## 2. 实验环境、版本与严格对等对比口径

### 2.1 软硬件与工具链版本
- **CPU**：AMD Ryzen 7 7840HS (Zen 4)
- **操作系统**：Ubuntu Linux x86_64
- **Java 21 官方基线与横向对比库**：`Eclipse Temurin OpenJDK 21.0.13.1-LTS`，官方 `com.google.protobuf:protoc:3.25.5` + `protobuf-java 3.25.5`、**QuickBuffers `1.4`** (`us.hebi.quickbuf`, `allocation=lazy` + `clearQuick()`)、**LightProto `0.9.3`** (`io.streamnative.lightproto` + Netty `4.1.115.Final` heap `ByteBuf`)、**JMH `1.37`** (`-prof gc`)；手写 Eager 基线为 [StandardOrderProto.java](lazy-proto-benchmarks/src/main/java/io/lazyproto/model/StandardOrderProto.java)。
- **C++20 官方基线与横向对比库**：`GCC 15.2.0` (`-O3 -march=native -std=c++20 -Wall -Wextra -lprotobuf`)，`libprotoc 3.21.12` + `libprotobuf-dev 3.21.12`（含 **`PB-Reuse`** 与预分配 512 KB 块 **`google::protobuf::Arena`** `PB-Arena` 模式）、**Mapbox `protozero v1.8.2`**（零拷贝流式 `pbf_reader` + `basic_pbf_writer<fixed_size_buffer_adaptor>`）；手写 Eager 基线为 [std_proto.hpp](cpp/bench/std_proto.hpp)。

### 2.2 对比口径与对称校验原则
- **Java Track I（同不可变生命周期 + 每次分配 `toByteArray()`）**：官方 PB / 手写 Eager / Compat `LazyImm` 均走 `parseFrom -> toBuilder -> build -> toByteArray()`。
- **Java Track II（统一复用 `reusableOutBuf`）**：
  - `OffImm` vs `CompatImm`：不可变快照 + `outBuf`；
  - `OffReuseB` vs `CompatReuseB`：线程局部复用 `Builder`（`clear().mergeFrom()` / `reuse()`；`B1` 独立测量 `clear() -> getUserBuilder() + addItemsBuilder()`）；
  - **`RawLower` (`RawOrderEnvelope`)**：Java Lower Level 零兼容税基准（`wrap()` / `initScratch()` + 1-pass `writeToBuffer()`；`B2` 对齐全树 `String` 解码）。
- **C++ 三生命周期严格区分（均使用每轮 `do_not_optimize` + `clobber_memory()` + `sink += r` 与对称 `observe_output` 防 DCE/DSE，并经 `objdump -d` 核验 `-O3` 下全部计时循环未被提炼或消除；且用 `LP_CHECK` 确保 `-DNDEBUG` 下不跳过解析与输入生成）**：
  - **`PB-Fresh` vs `Lazy-Fresh`**：每轮构造全新消息对象 + 分配输出 `std::string`；
  - **`Lazy-WrapAlloc`**：复用外部 `OrderEnvelopeView`（`wrap()`/`init_scratch()`）+ 分配输出 `std::string`；
  - **`PB-Reuse` vs `Lazy-Reuse`**：复用消息对象 + 复用 `out_buf`。

> **基准对比契约（Benchmark Comparison Contract）**：
> - **生命周期对等**：除显式标明 `Fresh` 与 `Reuse` 的轨道对照外，横向评测（JMH 与 C++ `open_benchmark_main`）统一采用**单线程对象复用 + 预分配输出缓冲复用**口径；
> - **未知字段保留差异**：官方 PB 与 `lazy-proto` 默认完整保留未知字段 `#50/#51`；QuickBuffers 默认生成代码与 LightProto 会跳过未知字段（`A2b` 与 `O4` 专门采用无未知字段报文以隔离该变量）；
> - **访问字段集合与对拍口径**：只读基准在各引擎间严格访问**完全相同的字段集合**（含 `O3d` 全引擎读取 `ScopeSpans.schema_url`）并校验一致校验和；读写/序列化基准统一通过官方 `protoc` / `libprotobuf` 解码校验全消息字段等价；
> - **防优化屏障**：Java 统一由 JMH 1.37 `Blackhole` 消费结果；C++ 每轮迭代显式插入 `clobber_memory()` + `do_not_optimize(r)` 并累加 `sink += r`（避免 `^=` 偶数次抵消及 `-O3` 提炼纯读循环）。

主测试包：12.4 KB 复杂嵌套 `OrderEnvelope`（100 个 `LineItem` + 4 KB `payload` + 2 个未知字段 `#50, #51`）；B3 为 20 个 `LineItem`；B4 为 **8 字节** 3 整数极小包（`order_id=1001, status=1, total_cents=5000`）。

---

## 3. Java 21 实测基准数据（Track I & Track II）

### 3.1 Java Track I：同不可变生命周期 + `toByteArray()`

| 场景编号 | 工作负载描述 | 官方 `protoc` PB (`ns/op`) | 手写 Eager (`ns/op`) | **Compat `Imm` (`ns/op`)** | `vs 官方 PB` | 官方 PB 堆分配 | **Compat 堆分配** |
| :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| **A1** | 只读 3 个字段 (12.4 KB，无序列化) | 9,432.6 | 5,843.7 | **2,437.7** | **3.87x** | 34,961 B | **3,644 B** |
| **A2** | 读 2 字段 + 原样转发 (FP0) | 19,375.6 | 21,356.5 | **1,475.1** | **13.14x** | 50,936 B | **15,760 B** |
| **A3** | 改 3 个定长/同长字段 (FP1) | 19,329.3 | 18,650.8 | **2,948.7** | **6.56x** | 51,312 B | **16,552 B** |
| **A4** | 改变长字符串与嵌套 City (FP2) | 19,013.2 | 18,419.6 | **3,057.2** | **6.22x** | 51,344 B | **16,667 B** |
| **A5** | 100 项列表改第 42 项 | 19,826.0 | 18,108.9 | **3,529.3** | **5.62x** | 52,640 B | **17,075 B** |
| **A6** | 脱敏删 1 个字段 + 转发 | 18,645.3 | 18,077.6 | **2,131.5** | **8.75x** | 51,088 B | **16,136 B** |
| **B1** | 从零构建新消息 (10 子项) | 2,130.8 | 2,539.8 | **3,353.6** | **0.64x** | 4,224 B | **4,024 B** |
| **B2** | **100% 全树读取** (100 子项，含 `String`) | 6,634.5 | 5,257.8 | **14,866.2** | **0.45x** | 34,960 B | **51,648 B** |
| **B3** | **100% 全树变长修改** (20 子项) | 13,159.6 | 9,728.6 | **11,325.4** | **1.16x** | 15,880 B | **15,747 B** |
| **B4** | 8 字节极小包全读+全变长改 | 545.4 | 403.5 | **456.9** | **1.19x** | 536 B | **2,816 B** |

### 3.2 Java Track II：复用输出 Buffer（Compat vs Lower-Level `RawOrderEnvelope`）

| 场景编号 | 工作负载描述 | 官方 Imm | 官方 ReuseB | 手写 Eager | Compat Imm | Compat ReuseB | **Lower `Raw`** | `ReuseB` 加速比 | **`Raw` 加速比** | 官方 ReuseB 分配 | Compat ReuseB 分配 | **Lower `Raw` 分配** |
| :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| **A1** | 只读 3 字段 (无输出) | 9,432.6 | 8,427.7 | 5,843.7 | 2,437.7 | 683.2 | **1,167.5** | 12.34x | **7.22x** | 34,312 B | 0 B | **0 B** |
| **A2** | 读 2 字段 + 转发 (FP0) | 18,134.8 | 17,994.8 | 17,205.8 | 955.9 | 795.5 | **626.8** | 22.62x | **28.71x** | 38,424 B | 0 B | **0 B** |
| **A3** | 改 3 同长字段 (FP1) | 18,150.8 | 17,997.8 | 17,599.7 | 1,102.6 | 1,167.5 | **1,082.8** | 15.42x | **16.62x** | 38,424 B | 0 B | **0 B** |
| **A4** | 改变长字符串 + City (FP2) | 18,199.6 | 18,119.8 | 17,622.2 | 1,433.1 | 1,118.5 | **1,427.9** | 16.20x | **12.69x** | 38,424 B | 80 B | **0 B** |
| **A5** | 100 项列表改第 42 项 | 18,979.4 | 19,068.0 | 17,414.6 | 1,506.5 | 1,586.2 | **1,577.9** | 12.02x | **12.08x** | 39,040 B | 208 B | **0 B** |
| **A6** | 脱敏删 1 字段 + 转发 | 17,907.2 | 18,326.9 | 17,285.0 | 1,256.5 | 1,055.8 | **812.9** | 17.36x | **22.55x** | 38,424 B | 0 B | **0 B** |
| **B1** | 从零构建 (10 子项，独立 `clear()`) | 1,557.3 | 1,411.8 | 988.7 | 1,454.3 | 1,355.1 | **1,267.1** | 1.04x | **1.11x** | 3,392 B | 1,144 B | **0 B** |
| **B2** | **100% 全树读取 (含 `String`)** | 6,634.5 | 7,016.9 | 5,257.8 | 14,866.2 | 18,437.0 | **15,159.5** | 0.38x | **0.46x** | 34,312 B | 19,545 B | **15,520 B** |
| **B3** | **100% 全树变长改** | 4,149.0 | 4,224.1 | 3,635.8 | 9,736.0 | 9,787.8 | **4,344.8** | 0.43x | **0.97x** | 13,920 B | 6,176 B | **1,280 B** |
| **B4** | 8 字节全读+全变长改 | 403.0 | 261.0 | 192.0 | 393.2 | 228.9 | **194.8** | 1.14x | **1.34x** | 224 B | 0 B | **0 B** |

### 3.3 Java JMH 1.37 (`-prof gc`) 横向对比：Official PB vs QuickBuffers 1.4 vs LightProto 0.9.3 vs `lazy-proto`

为验证 `lazy-proto` 相对社区主流高性能零分配 Java Protobuf 引擎的真实定位，我们在统一 JMH 1.37 基准 [JavaProtoJmhBenchmark.java](lazy-proto-benchmarks/src/test/java/io/lazyproto/JavaProtoJmhBenchmark.java)（`Mode.AverageTime`，`-prof gc`，5 库语义由 [CrossLibraryParityTest.java](lazy-proto-benchmarks/src/test/java/io/lazyproto/CrossLibraryParityTest.java) 全量对拍通过）下，以完全对等的**对象复用 + 预分配输出缓冲复用**口径对比以下 5 套实现：
- **Official PB (`3.25.5`)**：`Builder.clear().mergeFrom()` + `CodedOutputStream.newInstance(outBuf, 0, size)`；
- **QuickBuffers (`1.4`)**：`clearQuick()` + 复用 `ProtoSource.newArraySource()` / `ProtoSink.newArraySink()`（默认代码生成跳过未知字段 `#50/#51`）；
- **LightProto (`0.9.3`)**：复用消息对象 + 复用 Netty 堆内 `Unpooled.wrappedBuffer` 读写（`CLEAR_RETAIN_MAX = 64 KB`，延迟解码 String/Bytes 但**急切解析全部子消息与重复项**，且跳过未知字段 `#50/#51`）；
- **`lazy-proto` Compat (`ReuseB`)**：`LazyOrderEnvelope.Builder.reuse()` + `writeToBuffer(outBuf, 0)`（保留全部未知字段）；
- **`lazy-proto` Raw (`lazy-proto-core`)**：零依赖 `RawOrderEnvelope.wrap()` + `writeToBuffer(outBuf, 0)`（保留全部未知字段）。

| 场景 | 工作负载描述 | Official PB (`ns / B`) | QuickBuffers 1.4 (`ns / B`) | LightProto 0.9.3 (`ns / B`) | **`lazy-proto` Compat (`ns / B`)** | **`lazy-proto` Raw (`ns / B`)** | `Raw` vs OffPB / QB / LP |
| :--- | :--- | ---: | ---: | ---: | ---: | ---: | :---: |
| **A1** | 只读 3 字段 (12.4 KB，无序列化) | 5,714.1 / 34,312 B | 3,094.1 / 0 B | 2,458.6 / 0 B | **590.9 / 0 B** | **580.0 / 0 B** | **9.85x / 5.33x / 4.24x** |
| **A2** | 读 2 字段 + 原样转发 (12.4 KB 含未知字段) | 18,175.5 / 38,392 B | 4,873.0 / 0 B | 3,864.0 / 0 B | **645.0 / 0 B** | **627.3 / 0 B** | **28.97x / 7.77x / 6.16x** |
| **A2b** | 原样转发 (去除未知字段，命中 LightProto `_cachedSize`) | — | — | 3,913.8 / 0 B | — | **622.4 / 0 B** | **— / — / 6.29x** |
| **A3** | 改 3 个定长/同长字段 + 序列化 (FP1) | 18,568.4 / 38,392 B | 4,923.5 / 0 B | 4,047.1 / 0 B | **709.3 / 0 B** | **670.8 / 0 B** | **27.68x / 7.34x / 6.03x** |
| **A4** | 改变长字符串 + 嵌套 City + 序列化 (FP2) | 20,575.8 / 38,360 B | 5,018.9 / 0 B | 4,114.7 / 0 B | **1,066.6 / 80 B** | **976.2 / 0 B** | **21.08x / 5.14x / 4.22x** |
| **A5** | 100 项列表改第 42 项 + 序列化 | 19,337.6 / 39,008 B | 4,964.9 / 0 B | 4,058.4 / 0 B | **1,232.0 / 200 B** | **882.7 / 0 B** | **21.91x / 5.62x / 4.60x** |
| **A6** | 网关脱敏删 `auth_token` + 转发 | 18,798.9 / 38,360 B | 4,850.1 / 0 B | 3,842.9 / 0 B | **872.1 / 0 B** | **741.3 / 0 B** | **25.36x / 6.54x / 5.18x** |
| **B1** | 从零构建新消息 (10 子项，0% 复用) | 1,012.2 / 2,992 B | 489.0 / 0 B | **289.5 / 0 B** | 1,032.2 / 1,064 B | 623.5 / 0 B | 1.62x / 0.78x / 0.46x |
| **B2** | 100% 全树读取 (100 子项，含 `String` 解码) | 6,500.5 / 34,312 B | 5,307.5 / 15,520 B | **4,608.2 / 15,520 B** | 10,421.3 / 18,720 B | 8,629.1 / 15,520 B | 0.75x / 0.62x / 0.53x |
| **B3** | 100% 全树变长修改 (20 子项，0% 区间复用) | 3,657.9 / 12,544 B | 1,608.9 / 0 B | **1,127.7 / 0 B** | 8,288.7 / 4,736 B | 2,891.4 / 0 B | 1.27x / 0.56x / 0.39x |
| **B4** | 8 字节极小包全读 + 全变长修改 | 45.2 / 152 B | **18.1 / 0 B** | 21.3 / 0 B | 62.0 / 0 B | 52.0 / 0 B | 0.87x / 0.35x / 0.41x |

> **关键架构洞察（帕累托前沿分工）**：
> 1. **稀疏读、路由转发、局部修改与脱敏（A1–A6）**：即便面对 Java 生态中最快的两套零分配引擎，**`lazy-proto` Raw 依然领先 LightProto `4.22x ~ 6.29x`、领先 QuickBuffers `5.14x ~ 7.77x`、领先官方 `protobuf-java` `9.85x ~ 28.97x`**，且保持严格的 **`0 B/op`**（零 Netty 依赖，并完整保留未知字段 `#50/#51`）。`A2b`（无未知字段）证实 LightProto 的 `3.9 µs` 开销并非来自未知字段，而是源于其必须急切解析全部 100 个 `LineItem` 子消息并逐字段重新编码；`lazy-proto` 仅浅扫描顶层并整段拼接未修改字节区间。
> 2. **全树构筑、全量读改与极小包（B1–B4）**：当 100% 字段均被访问或改写（无字节区间可复用）时，LightProto 与 QuickBuffers 凭借扁平生成的强类型字段（无 Tape/Overlay 间接层）明显占优（快于 `lazy-proto` Raw `1.3x ~ 2.9x`）；`lazy-proto` Raw 在 B1/B3 仍快于官方 PB `1.27x ~ 1.62x` 且保持 `0 B/op`（B2 仅分配必选的 `15,520 B` `java.lang.String`，与 QuickBuffers/LightProto 完全一致）。
> 3. **JMH `-prof gc` 实测价值**：在首轮 JMH 剖析中，`-prof gc` 捕获到 `WireTape.scanRange` 与 `ImmutableWireBase.scanRange` 中每次扫描捕获 Lambda 导致的 `16~24 B/op` 隐性分配；将其改为缓存的 `RawRecordSink` 方法引用后，Java `Raw` 在全部 9 个非 `String` 解码场景（含 B3 全树变长改）均回落至严格的 **`0 B/op`**。

#### 3.3.1 线程安全取舍实测：Mode 1 (`Raw`) vs Mode 2 (`MutableCompat`) vs Mode 3 (冻结 `LazyCompat`)

为定量剥离“`Message`/`Builder` 接口兼容税”与“多线程不可变快照税”，我们在同一轮 JMH 1.37 (`-prof gc`) 中同机对比三套 Java 模式（[MutableCompatParityTest.java](lazy-proto-benchmarks/src/test/java/io/lazyproto/MutableCompatParityTest.java) 全量对拍通过）：

| 场景 | Mode 3: 线程安全 `LazyCompat` *(已冻结)* | **Mode 2: 非线程安全 `MutableCompat`** | **Mode 1: 零依赖 `Raw`** | Mode 2 vs Mode 3 | Mode 2 距 Mode 1 |
| :--- | ---: | ---: | ---: | :---: | :---: |
| **A1** 只读 3 字段 (12.4 KB) | 586.0 ns / 0 B | **574.0 ns / 0 B** | 587.5 ns / 0 B | **1.02x** | ≈ 0% |
| **A2** 读 2 + 转发 (FP0) | 627.7 ns / 0 B | **616.4 ns / 0 B** | 617.4 ns / 0 B | **1.02x** | ≈ 0% |
| **A3** 改 3 同长字段 (FP1) | 721.0 ns / 0 B | **657.4 ns / 0 B** | 656.0 ns / 0 B | **1.10x** | +0.2% |
| **A4** 改变长字符串 + City (FP2) | 1,074.9 ns / 80 B | **959.0 ns / 0 B** | 894.4 ns / 0 B | **1.12x**（消 80 B） | +7.2% |
| **A5** 100 项改第 42 项 | 1,253.5 ns / 224 B | **925.4 ns / 0 B** | 852.1 ns / 0 B | **1.35x**（消 224 B） | +8.6% |
| **A6** 脱敏删 `auth_token` + 转发 | 861.6 ns / 0 B | **732.1 ns / 0 B** | 733.4 ns / 0 B | **1.18x** | ≈ 0% |
| **B1** 从零构建 10 子项 | 1,038.2 ns / 1,304 B | **602.2 ns / 0 B** | 632.0 ns / 0 B | **1.72x**（消 1.3 KB） | ≈ 0% |
| **B2** 100% 全树读取 (100 项) | 10,826.4 ns / 21,120 B | **9,148.8 ns / 15,520 B** | 8,717.6 ns / 15,520 B | **1.18x**（消 5.6 KB） | +4.9% |
| **B3** 100% 全树变长改 (20 项) | 8,332.1 ns / 5,216 B | **2,997.6 ns / 0 B** | 2,928.5 ns / 0 B | **2.78x**（消 5.2 KB） | +2.4% |
| **B4** 8 字节极小包全读+改 | 61.4 ns / 0 B | **56.1 ns / 0 B** | 54.0 ns / 0 B | **1.09x** | +3.9% |

> **关键结论（冻结 Mode 3 的直接依据）**：放弃线程安全与不可变快照后，Mode 2 `MutableCompat` 在保留 `Message`/`Builder`/`OrBuilder` 常用接口的同时，**全部非 `String` 场景归零分配（`0 B/op`），延迟基本追平 Mode 1 `Raw`（B3 提速 `2.78x`），且代码量缩减 ~6×（~750 行 vs ~4,500 行）**。这证明原 Compat 层的性能与复杂度代价几乎全部源自“强行在懒解析结构上支持多线程不可变快照”，而非 `Message`/`Builder` 接口本身；因此本项目正式将 **Mode 3 降级为不推荐并冻结开发**。

### 3.4 开放生态标准基准与选择性交叉点扫描（JMH 1.37 `-prof gc`）

为避免“自建 Schema 偏差”，我们在 [proto/open_benchmarks.proto](proto/open_benchmarks.proto) 与 [OpenBenchmarksJmh.java](lazy-proto-benchmarks/src/test/java/io/lazyproto/OpenBenchmarksJmh.java)（4 库语义由 [OpenBenchmarksParityTest.java](lazy-proto-benchmarks/src/test/java/io/lazyproto/OpenBenchmarksParityTest.java) 全量对拍验证）中引入了 4 套社区公认开放基准：
1. **O1 — `jvm-serializers` 经典 `MediaContent`**（241 B 小包，验证小消息边界）；
2. **O2 — Apache Pulsar `MessageMetadata`**（489 B，含 10 条 `KeyValue` 属性 — LightProto 自身主打的官方基准场景）；
3. **O3 — 简化合成 OpenTelemetry 风格（OTel-like）`ExportTraceServiceRequest`**（13.4 KB，4 层深嵌套：1 `ResourceSpans` → 2 `ScopeSpans` → 50 `Span` × 6 属性 — 用于模拟云原生可观测网关/脱敏代理的深嵌套批处理负载；注意该模型为**简化合成 Schema**：`OtelKeyValue.value` 简化为 `string` 而非完整 OTLP `AnyValue` oneof，`OtelSpan.status_code` 简化为 `int32` 而非完整 `Status` 子消息，因此结果仅反映该合成深嵌套模型下的行为，不直接等同于完整 OTLP 线格式基准）；
4. **O4 — 修改选择性交叉点扫描（Selectivity Sweep）**：在 12.4 KB 无未知字段 `OrderEnvelope` 上精确扫描修改 `1% / 10% / 25% / 50% / 100%` 列表项的延迟曲线。

> 注：O1–O3 中 `lazy-proto` 直接使用**无代码生成的通用 `RawWireView`** 迎战官方 `protoc 3.25.5`、QuickBuffers `1.4` 与 LightProto `0.9.3` 的代码生成类；O4 使用强类型 `RawOrderEnvelope`。此外，O3 实测中 `-prof gc` 还捕获并修复了 `RawWireView.resetLocal()` 误清空重复子视图池 `repSubViews[r]` 的问题，使 O3a–O3c 回落至与 QuickBuffers/LightProto 完全齐平的 `0 B / 64 B`，O3d（全引擎对齐读取 `ScopeSpans.schema_url` 后）堆分配降至与 QuickBuffers/LightProto 逐字节一致的 `38,048 B`。

| 开放场景 | 负载描述 | Official PB 3.25.5 (`ns / B`) | QuickBuffers 1.4 (`ns / B`) | LightProto 0.9.3 (`ns / B`) | **`lazy-proto` Raw (`ns / B`)** | `Lazy` vs OffPB / QB / LP |
| :--- | :--- | ---: | ---: | ---: | ---: | :---: |
| **O1a** | `jvm-serializers` `MediaContent` 局部读 (241 B) | 246.1 / 1,200 B | 135.2 / 56 B | **98.3 / 56 B** | 144.9 / 56 B | 1.70x / 0.93x / 0.68x |
| **O1b** | `jvm-serializers` `MediaContent` 全量读 (241 B) | 255.7 / 1,200 B | **215.9 / 616 B** | 226.0 / 616 B | 459.3 / 616 B | 0.56x / 0.47x / 0.49x |
| **O1c** | `MediaContent` 改 `title` + 序列化 (241 B) | 641.6 / 1,528 B | 256.4 / 112 B | **171.3 / 0 B** | 202.2 / 0 B | 3.17x / 1.27x / 0.85x |
| **O2a** | Apache Pulsar `MessageMetadata` Broker 路由 (489 B) | 541.5 / 2,560 B | 210.9 / 64 B | **160.8 / 64 B** | **164.4 / 64 B** | **3.29x / 1.28x / 0.98x** |
| **O2b** | Pulsar Broker 盖章 `replicated_from` + 转发 (489 B) | 1,295.2 / 3,088 B | 351.4 / 0 B | 341.9 / 0 B | **217.2 / 0 B** | **5.96x / 1.62x / 1.57x** |
| **O2c** | Pulsar 全量读取全部 10 条 `KeyValue` 属性 | 540.8 / 2,560 B | **389.9 / 1,344 B** | 421.3 / 1,344 B | 885.6 / 1,344 B | 0.61x / 0.44x / 0.48x |
| **O3a** | **OTel-like（简化合成）** 按 `service.name` 路由转发 (13.4 KB) | 36,674.9 / 101,585 B | 12,209.5 / 64 B | 10,914.9 / 64 B | **320.6 / 64 B** | **114.39x / 38.08x / 34.04x** |
| **O3b** | **OTel-like（简化合成）** 注入 Resource 属性 + 转发 (13.4 KB) | 37,062.7 / 103,249 B | 12,734.9 / 0 B | 11,173.4 / 0 B | **488.6 / 0 B** | **75.86x / 26.06x / 22.87x** |
| **O3c** | **OTel-like（简化合成）** 4 层深嵌套脱敏 1 条 PII Span 属性 | 37,852.0 / 104,145 B | 12,794.9 / 0 B | 10,796.2 / 0 B | **985.1 / 0 B** | **38.42x / 12.99x / 10.96x** |
| **O3d** | OTel-like（简化合成）全量遍历 50 Spans × 6 属性 + `schema_url` | 19,330.9 / 89,936 B | 14,584.0 / 38,048 B | **13,666.3 / 38,048 B** | 30,285.1 / 38,049 B | 0.64x / 0.48x / 0.45x |
| **O4 (1%)** | Selectivity Sweep：改 **1 / 100** 项 + 序列化 | 19,094.5 / 37,904 B | 5,011.9 / 0 B | 3,868.0 / 0 B | **852.0 / 0 B** | **22.41x / 5.88x / 4.54x** |
| **O4 (10%)** | Selectivity Sweep：改 **10 / 100** 项 + 序列化 | 19,082.3 / 39,488 B | 5,136.5 / 0 B | 3,924.3 / 0 B | **1,604.9 / 0 B** | **11.89x / 3.20x / 2.45x** |
| **O4 (25%)** | Selectivity Sweep：改 **25 / 100** 项 + 序列化 | 18,547.6 / 42,128 B | 4,888.5 / 0 B | 4,096.6 / 0 B | **2,812.0 / 0 B** | **6.60x / 1.74x / 1.46x** |
| **O4 (50%)** | Selectivity Sweep：改 **50 / 100** 项 + 序列化 | 19,471.6 / 46,528 B | 5,848.5 / 0 B | **3,900.1 / 0 B** | 4,929.6 / 0 B | **3.95x / 1.19x** / 0.79x |
| **O4 (100%)** | Selectivity Sweep：改 **100 / 100** 项 + 序列化 | 15,848.7 / 55,328 B | 6,304.7 / 0 B | **3,986.9 / 0 B** | 8,764.2 / 0 B | **1.81x** / 0.72x / 0.45x |

> **定量选型趋势（基于上述 O1–O4 测试负载）**：
> - **消息体量边界**：在 `241 B` 极小包（O1）上 LightProto 占优；而在 `489 B` 含 10 条属性的 Pulsar 元数据写回场景（O2b）中，通用无代码生成的 `RawWireView` 已以 `217 ns (0 B)` 反超 LightProto (`1.57x`) 与 QuickBuffers (`1.62x`)。
> - **深嵌套批处理放大效应（简化合成 OTel-like O3）**：在该 4 层深嵌套合成追踪批次（13.4 KB / 50 Spans）上，因为无需解析其余 49 个 Span 与 299 条属性，通用 `RawWireView` 实现 **`11x–34x` 领先 LightProto、`13x–38x` 领先 QuickBuffers、`38x–114x` 领先官方 PB**（但在全量读取 O3d 下弱于三者，需按访问稀疏度取舍）。
> - **修改选择性趋势（O4）**：在 `OrderEnvelope`（12.4 KB / 100 项）的 5 个采样点（`1%/10%/25%/50%/100%`）上，`lazy-proto` 在低至中等修改比例（采样点 `≤ 25%` 领先 LightProto、`≤ 50%` 领先 QuickBuffers；线性插值趋势分别约在 `~40%` 与 `~65%` 附近交叉，具体交叉点随消息体积、字段分布与嵌套深度变化）保持显著优势；即使 100% 列表项全部改写，仍以 `0 B/op` 领先官方 `protobuf-java` **`1.81x`**。

### 3.5 Java 多路扇出内容版本化输出缓存基准（O5, JMH 1.37 `-prof gc`）

针对网关多路广播场景（12.4 KB `OrderEnvelope`，1 次脱敏删除 `auth_token` → 4 个下游并发/连续写出），[OpenBenchmarksJmh.java](lazy-proto-benchmarks/src/test/java/io/lazyproto/OpenBenchmarksJmh.java) 实测结果如下：

| 场景 / 模式 | 操作语义 | 延迟 (`ns/op`) | 堆分配 (`B/op`) | 说明 |
| :--- | :--- | ---: | ---: | :--- |
| **`o5_cacheHit_lazyCompatByteString`** | 不可变快照 `encodedByteString()` 纯缓存命中 | **1.36** | **0 B** | 线程安全 `EncodedOutputCell` 直接返回缓存 `ByteString` |
| **`o5_cacheHit_lazyRawView`** | `RawOrderEnvelope.cachedEncodedView()` 纯缓存命中 | **1.52** | **0 B** | 同 `contentVersion()` 零拷贝借用切片 |
| **`o5_fanout4_lightProto`** | LightProto 解析 + 脱敏 + 4 次序列化写出 | 8,118.3 | 0 B | 每次写出重复遍历并序列化全部子项 |
| **`o5_fanout4_lazyRawUncached`** | `RawOrderEnvelope` 解析 + 脱敏 + 4 次 `writeToBuffer` | 1,291.0 | 0 B | 未启用缓存，重复执行 4 次拼接拷贝 |
| **`o5_fanout4_lazyRawCachedView`** | `RawOrderEnvelope` 解析 + 脱敏 + 4 次 `cachedEncodedView()` | **731.4** | **0 B** | **单次编码 4 路复用：快于 LightProto `11.10x`、快于未缓存 `1.77x`** |
| **`o5_fanout4_lazyCompatSnapshot`** | `LazyOrderEnvelope` 不可变快照 + 4 次 `encodedByteString()` | **1,951.1** | 16,000 B | 异步/多线程安全快照，单次编码共享 4 路（仍快于 LightProto `4.16x`） |

---

## 4. C++20 实测基准数据（官方 `libprotobuf 3.21.12` vs 手写 Eager vs C++20 Lower-Level `OrderEnvelopeView`）

| 场景 | 工作负载描述 | PB-Fresh (`ns`) | PB-Reuse (`ns`) | HandEager (`ns`) | **Lazy-Fresh (`ns`)** | **Lazy-WrapAlloc (`ns`)** | **Lazy-Reuse (`ns`)** | `vs PB-Fresh` | `vs PB-Reuse` | PB-Reuse 分配 | **Lazy-Reuse 分配** |
| :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| **A1** | 只读 3 字段 (12.4 KB) | 13,121.5 | 5,105.1 | 5,367.6 | **378.5** | **343.7** | **343.7** | **34.67x** | **14.85x** | 214 B | **0 B** |
| **A2** | 读 2 + 转发 (FP0) | 16,090.4 | 8,408.0 | 6,480.6 | **505.3** | **492.6** | **402.7** | **31.84x** | **20.88x** | 214 B | **0 B** |
| **A3** | 3 同长/定长字段 (FP1) | 16,094.4 | 8,436.3 | 6,663.0 | **522.4** | **510.3** | **428.8** | **30.81x** | **19.68x** | 214 B | **0 B** |
| **A4** | 变长字符串 + City (FP2) | 16,633.5 | 8,884.9 | 6,760.9 | **661.8** | **698.9** | **561.2** | **25.14x** | **15.83x** | 244 B | **0 B** |
| **A5** | 100 项改第 42 项 | 16,525.3 | 8,424.0 | 6,737.2 | **706.6** | **671.6** | **538.7** | **23.39x** | **15.64x** | 235 B | **0 B** |
| **A6** | 脱敏删 1 字段 + 转发 | 16,142.8 | 8,465.5 | 6,539.6 | **584.3** | **588.0** | **485.2** | **27.63x** | **17.45x** | 214 B | **0 B** |
| **B1** | 从零构建 (10 子项) | 1,075.2 | 697.0 | 267.6 | **498.9** | **366.5** | **310.9** | **2.16x** | **2.24x** | 156 B | **0 B** |
| **B2** | 100% 全树读取 (100 项) | 13,391.9 | 5,255.4 | 5,536.8 | **1,954.4** | **1,935.0** | **1,935.0** | **6.85x** | **2.72x** | 214 B | **0 B** |
| **B3** | 100% 全树变长改 (20 项) | 4,322.5 | 2,346.2 | 1,752.7 | **1,868.9** | **1,560.7** | **1,424.9** | **2.31x** | **1.65x** | 889 B | **0 B** |
| **B4** | 8 字节全读+全变长改 | 50.2 | 42.4 | 27.5 | **61.5** | **47.8** | **42.1** | **0.82x** | **1.01x** | 0 B | **0 B** |

> 注：C++ `Lazy-Fresh` 在只读场景（A1、B2）与 8 字节小包（B4）上均为 **`0 B/op`**（其余场景仅分配输出 `std::string`）；`Lazy-Reuse` 在 **全部 10 个场景中均为严格的 `0 B/op`**。上述数据均在启用每轮 `do_not_optimize` + `clobber_memory()` + `sink += r` 屏障下重测。

### 4.1 C++20 横向对比与开放生态标准基准（`PB-Reuse` vs `PB-Arena` vs Mapbox `protozero v1.8.2` vs `lazy-proto`）

为在 C++ 侧同样覆盖真实开放 Schema 与社区极致零拷贝流式竞品，我们在 [open_benchmark_main.cpp](cpp/bench/open_benchmark_main.cpp) 中以每轮 `do_not_optimize` + `clobber_memory()` + `sink += r` 屏障、对称 `observe_output` 防 DCE/DSE 与全局 `operator new` 堆分配统计（并经 `objdump -d` 核验 `-O3` 下全部 77 个计时函数均保留完整循环体），对以下 4 套 C++ 引擎完成全量语义对拍与基准评测：
- **`PB-Reuse`**（`libprotobuf 3.21.12` 复用对象 + `SerializeToArray`）；
- **`PB-Arena`**（`libprotobuf 3.21.12` + 预分配 512 KB 内存块的 `google::protobuf::Arena` + `SerializeToArray`）；
- **`protozero v1.8.2`**（Mapbox 头文件零拷贝流式读写器 `pbf_reader` + `fixed_size_buffer_adaptor`；**手写最优实现**：A1/A2/O1a/O2a/O3a 采用提前终止流扫描，A3–A6/O1c/O2b/O3b/O3c/O4 对未修改子消息直接通过 `get_view()` + `add_bytes()` 原始拷贝，全程 `0 B/op`）；
- **`lazy-proto` C++20**：核心 `OrderEnvelope`（A1–A6、B2、O4）使用 `OrderEnvelopeView`，开放基准 O1–O3 直接使用**无代码生成的通用 `WireView`**（升级 `slot_count_` 就地复用槽位后，**全部 22 项场景均实现严格 `0 B/op`**）。

#### 表 4.1a：核心 `OrderEnvelope` (12.4 KB) 4 引擎横向对比

| 场景 | 工作负载描述 | `PB-Reuse` (`ns / B`) | `PB-Arena` (`ns / B`) | `protozero v1.8.2` (`ns / B`) | **`lazy-proto` C++20 (`ns / B`)** | `Lazy` vs Reuse / Arena / PZ |
| :--- | :--- | ---: | ---: | ---: | ---: | :---: |
| **A1** | 只读 3 字段 (12.4 KB，无序列化) | 8,013.1 / 214 B | 12,879.9 / 9,830 B | **36.5 / 0 B** | 551.8 / 0 B | **14.52x / 23.34x** / 0.07x |
| **A2** | 读 2 字段 + 原样转发 (FP0) | 13,106.1 / 214 B | 13,777.8 / 9,830 B | **103.4 / 0 B** | 446.2 / 0 B | **29.37x / 30.88x** / 0.23x |
| **A3** | 改 3 个定长/同长字段 (FP1) | 8,666.8 / 214 B | 11,961.3 / 9,830 B | 1,111.6 / 0 B | **441.6 / 0 B** | **19.63x / 27.09x / 2.52x** |
| **A4** | 改变长字符串 + City (FP2) | 8,394.8 / 244 B | 11,375.7 / 9,860 B | 1,101.8 / 0 B | **644.3 / 0 B** | **13.03x / 17.66x / 1.71x** |
| **A5** | 100 项列表改第 42 项 | 8,298.4 / 235 B | 11,321.0 / 9,851 B | 1,043.6 / 0 B | **584.3 / 0 B** | **14.20x / 19.38x / 1.79x** |
| **A6** | 脱敏删 `auth_token` + 转发 | 8,262.1 / 214 B | 11,354.9 / 9,830 B | 938.2 / 0 B | **498.7 / 0 B** | **16.57x / 22.77x / 1.88x** |
| **B2** | 100% 全树读取 (100 子项) | 5,136.3 / 214 B | 8,306.0 / 9,830 B | 3,104.3 / 0 B | **1,964.4 / 0 B** | **2.61x / 4.23x / 1.58x** |

#### 表 4.1b：C++20 开放生态标准基准（O1 `MediaContent` / O2 Pulsar / O3 简化合成 OTel-like / O4 Selectivity Sweep）

| 开放场景 | 负载描述 | `PB-Reuse` (`ns / B`) | `PB-Arena` (`ns / B`) | `protozero v1.8.2` (`ns / B`) | **`lazy-proto` C++20 (`ns / B`)** | `Lazy` vs Reuse / Arena / PZ |
| :--- | :--- | ---: | ---: | ---: | ---: | :---: |
| **O1a** | `MediaContent` 局部读 (241 B) | 314.2 / 383 B | 349.0 / 105 B | **50.1 / 0 B** | 94.6 / 0 B | **3.32x / 3.69x** / 0.53x |
| **O1b** | `MediaContent` 全量读 (241 B) | 322.6 / 383 B | 358.4 / 105 B | **196.2 / 0 B** | 243.5 / 0 B | **1.32x / 1.47x** / 0.81x |
| **O1c** | `MediaContent` 改 `title` + 序列化 | 490.9 / 447 B | 521.8 / 169 B | **124.2 / 0 B** | 133.8 / 0 B | **3.67x / 3.90x** / 0.93x |
| **O2a** | Apache Pulsar Broker 路由 (489 B) | 482.2 / 0 B | 716.6 / 280 B | **37.1 / 0 B** | 119.9 / 0 B | **4.02x / 5.98x** / 0.31x |
| **O2b** | Pulsar Broker 盖章 + 转发 (489 B) | 806.7 / 0 B | 1,049.6 / 280 B | 184.6 / 0 B | **164.8 / 0 B** | **4.90x / 6.37x / 1.12x** |
| **O2c** | Pulsar 全量读 10 条属性 (489 B) | 501.3 / 0 B | 735.5 / 280 B | **223.4 / 0 B** | 447.5 / 0 B | **1.12x / 1.64x** / 0.50x |
| **O3a** | **OTel-like（简化合成）** 路由转发 (13.4 KB) | 26,402.0 / 1,074 B | 35,394.3 / 6,581 B | **116.4 / 0 B** | 235.7 / 0 B | **112.01x / 150.16x** / 0.49x |
| **O3b** | **OTel-like（简化合成）** 注入 Resource 属性 | 26,921.1 / 1,114 B | 35,657.8 / 6,621 B | **331.6 / 0 B** | 406.7 / 0 B | **66.20x / 87.68x** / 0.82x |
| **O3c** | **OTel-like（简化合成）** 4 层深嵌套脱敏 PII | 26,760.3 / 1,074 B | 35,627.3 / 6,581 B | 768.5 / 0 B | **737.7 / 0 B** | **36.27x / 48.29x / 1.04x** |
| **O3d** | OTel-like（简化合成）全量遍历 50 Spans × 6 + `schema_url` | 16,840.7 / 1,074 B | 25,700.5 / 6,581 B | **7,763.2 / 0 B** | 15,148.0 / 0 B | **1.11x / 1.70x** / 0.51x |
| **O4 (1%)** | Selectivity Sweep：改 **1 / 100** 项 | 8,387.0 / 169 B | 11,376.2 / 9,737 B | 965.1 / 0 B | **560.8 / 0 B** | **14.95x / 20.28x / 1.72x** |
| **O4 (10%)** | Selectivity Sweep：改 **10 / 100** 项 | 8,493.5 / 331 B | 11,507.2 / 9,899 B | 1,369.7 / 0 B | **1,022.0 / 0 B** | **8.31x / 11.26x / 1.34x** |
| **O4 (25%)** | Selectivity Sweep：改 **25 / 100** 项 | 8,872.4 / 601 B | 11,807.1 / 10,169 B | 2,011.4 / 0 B | **1,826.2 / 0 B** | **4.86x / 6.47x / 1.10x** |
| **O4 (50%)** | Selectivity Sweep：改 **50 / 100** 项 | 9,058.9 / 1,051 B | 11,985.2 / 10,619 B | **3,065.7 / 0 B** | 3,090.9 / 0 B | **2.93x / 3.88x** / 0.99x |
| **O4 (100%)** | Selectivity Sweep：改 **100 / 100** 项 | 9,828.6 / 1,951 B | 12,688.3 / 11,519 B | **5,192.9 / 0 B** | 5,608.6 / 0 B | **1.75x / 2.26x** / 0.93x |

#### 表 4.1c：C++20 多路扇出内容版本化输出缓存（12.4 KB `OrderEnvelope`：1× 脱敏 + 4× 下游扇出）

| 阶段 / 扇出模式 | 延迟 (`ns/op`) | 堆分配 (`B/op`) | 说明 |
| :--- | ---: | ---: | :--- |
| **1. Parse + Redact Only（不编码）** | 327.1 | 0 B | 基线拆解：浅扫描 + 标记 `auth_token` 删除 |
| **2. Parse + Redact + 1st Cached Encode** | 606.4 | 0 B | 首次调用 `cached_encoded_view()` 写入可复用内部缓冲 |
| **3a. Pure Cache Hit（借用 `string_view`）** | **0.6** | **0 B** | 同 `content_version()` O(1) 零拷贝命中 |
| **3b. Pure Cache Hit（`memcpy` 至目标缓冲）** | **77.8** | **0 B** | `write_cached_to_buffer()` 仅执行 12.4 KB 顺序 `memcpy` |
| **4a. 4× Egress `PB-Reuse`（重编码 4 次）** | 18,130.0 | 214 B | 4 次重复执行 `SerializeToArray` |
| **4b. 4× Egress Lazy Uncached（`merge_to` 4 次）** | 1,078.2 | 0 B | 未启用缓存，重复执行 4 次区间拼接 |
| **4c. 4× Egress Lazy Cached（`memcpy` 4 次）** | **848.7** | **0 B** | 单次拼接 + 4 次目标缓冲写出（快于 `PB-Reuse` `21.36x`） |
| **4d. 4× Egress Lazy Cached（借用 `string_view` 4 次）** | **515.5** | **0 B** | **同步多路零拷贝扇出：快于 `PB-Reuse` `35.17x`、快于未缓存 `2.09x`** |
| **4e. 4× Egress Lazy Async `shared_ptr<const string>`** | **709.1** | 12,432 B | **异步安全快照**：1 次堆拷贝共享 4 路（快于 `PB-Reuse` `25.57x`） |

> **C++20 架构对决洞察**：
> 1. **`lazy-proto` vs `libprotobuf` (`PB-Reuse` & `PB-Arena`)**：在 O1–O4 与 A1–A6/B2 全部 22 项场景均显著领先（简化合成 OTel-like O3a–O3c 达 **`36x–112x` vs Reuse、`48x–150x` vs Arena**；即使在对齐读取 `ScopeSpans.schema_url` 的 O3d 全量遍历与 O4 100% 全改下依然领先 `1.11x–1.75x` 且全程 `0 B/op`）。注：在 `libprotobuf 3.21` 中，长于 SSO 的 `std::string` 仍会从系统堆分配，因此每轮重置 `PB-Arena` 反而慢于保留字符串容量的 `PB-Reuse`。
> 2. **`lazy-proto` vs Mapbox `protozero v1.8.2`**：
>    - **前部提前退出只读（A1/A2/O1a/O2a/O3a）**：手写 `protozero` 流扫描可在读到前几个字段后立刻 `break`（`37–116 ns`），但前提是放弃 Protobuf“后出现重复 Tag 覆盖前者（last-one-wins）”语义且仅支持单遍顺序访问；`lazy-proto` 扫描顶层至 EOF 以保证严格 Protobuf 语义与任意随机读写。
>    - **局部修改 + 拼接写回（A3–A6、O2b、O3c、O4 ≤25% 采样点）与全树读取（B2）**：即便 `protozero` 手写了数十行嵌套流式重写器并直接 `get_view()` 透传未修改子消息，它仍必须逐个 Tag 驱动 `pbf_writer` 写入；`lazy-proto` 凭借 FP1 原地修补与 FP2 连续区间整段 `memcpy`，在 **A3–A6 上反超 `protozero` `1.71x–2.52x`**、在 **B2 上反超 `1.58x`**、在 **O2b Pulsar 盖章（489 B）与 O3c 4 层合成 OTel-like PII 脱敏上反超 `1.04x–1.12x`**，且调用方仅需 1 行链式随机读写 API 而非数十行状态机样板代码。

---

## 5. 横向优劣势对比与工程选型指南（Pros & Cons）

### 5.1 架构维度对比矩阵

| 对比维度 | 官方 `protobuf` (Java / C++) | QuickBuffers 1.4 (Java) | LightProto 0.9.3 (Java) | Mapbox `protozero` 1.8.2 (C++) | **`lazy-proto`** (Java Core/Compat + C++20) |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **核心执行模型** | 全树急切解析 + 不可变 (Java) / 堆对象 (C++) | 全树急切解析至扁平可复用可变对象 | 结构急切解析 + Netty `ByteBuf` 延迟 String/Bytes 视图 | 单遍零拷贝流式 `pbf_reader` / `pbf_writer` | **分层浅扫描 + 内联 128-bit `WireTape` + 4 级字节拼接** |
| **稳态堆分配** | 高（Java `34–104 KB/op`；C++ `214 B–10 KB/op`） | **`0 B/op`**（`clearQuick()`） | **`0 B/op`**（`< 64 KB` `CLEAR_RETAIN_MAX`） | **`0 B/op`**（`fixed_size_buffer_adaptor`） | **`0 B/op`**（Java `Raw` 与 C++20 全场景复用/修改） |
| **未知字段保留** | 自动保留（`UnknownFieldSet`） | **默认丢弃**（`skipField`） | **丢弃**（`skipUnknownField`） | 手动在 `default:` 分支透传 | **自动完整保留**（未修改字节区间原样拼接） |
| **代码生成与生态** | 成熟 `protoc`（全量 Protobuf 特性） | 成熟 `protoc-gen-quickbuf`（含 JSON） | 成熟 Maven 插件（含 gRPC Stub） | 纯头文件，**无代码生成**（手写 `switch` 状态机） | **尚无 `protoc` 插件**（`RawWireView`/`WireView` 通用免生成；强类型模型手写） |
| **运行时依赖** | `protobuf-java` / `libprotobuf` | `quickbuf-runtime`（极轻量） | **强依赖 Netty `netty-buffer`**（+ `sun.misc.Unsafe`） | 纯头文件（零依赖） | **零依赖**（`lazy-proto-core` & C++20）；Compat 依赖 `protobuf-java` |
| **线程安全模型** | 不可变快照（Java） | 单线程可变复用 | 单线程可变复用 | 单线程游标 | **单线程复用**（Mode 1 Core/C++ & Mode 2 `MutableCompat`）；Mode 3 不可变快照 *(已冻结)* |

### 5.2 `lazy-proto` 的核心优势（Pros）

1. **稀疏读、路由透传、脱敏、局部修改与多路扇出断层领先**：
   - **Java**：在 `OrderEnvelope` A1–A6 上领先 **LightProto `4.2x–6.3x`**、领先 **QuickBuffers `5.1x–7.8x`**、领先官方 PB **`9.9x–29x`**；在简化合成 4 层深嵌套 OTel-like 批次（13.4 KB / 50 Spans）上进一步放大至 **`11x–34x` vs LightProto、`13x–38x` vs QuickBuffers、`38x–114x` vs 官方 PB**；启用内容版本化输出缓存后，4 路下游扇出（O5）领先 LightProto **`11.1x`**（`731 ns / 0 B`）。
   - **C++20**：在网关/代理场景领先 **`libprotobuf` Reuse/Arena `13x–150x`**；即便对比手写零拷贝透传的 **`protozero`**，凭借 FP1 原地修补与 FP2 连续区间单次 `memcpy` 拼接，仍在 **A3–A6 领先 `1.71x–2.52x`**、**B2 领先 `1.58x`**、**O2b Pulsar 盖章（489 B）与 O3c 4 层合成 OTel-like 脱敏领先 `1.04x–1.12x`**；启用内容版本化缓存后，4 路扇出同步零拷贝达 **`515.5 ns (0 B)`（领先 `PB-Reuse` `35.17x`）**，异步 `shared_ptr` 快照达 **`709.1 ns`（领先 `PB-Reuse` `25.57x`）**。
2. **随机读写与链式修改 API，无流式状态机样板税**：对比 `protozero` 需手写 35 行嵌套 `while (r.next())` + RAII `PzWriter` 才能修改 4 层深嵌套的合成 OTel-like PII 属性，`lazy-proto` 仅需 **1 行链式调用**且运行更快。
3. **默认前向兼容（未知字段与分段子消息保留）**：API 网关、代理与消息队列**不能静默丢弃新版客户端的未知字段**；QuickBuffers（默认）与 LightProto 均会丢弃未知字段，而 `lazy-proto` 以零额外开销天然原样透传。
4. **核心零第三方依赖且无 `Unsafe` 反射风险**：`lazy-proto-core` 与 C++20 头文件无任何外部依赖（不绑定 Netty，也不依赖 JDK 24+ JEP 498 告警的 `sun.misc.Unsafe` `String` 内部字段反射）。
5. **零分配 Java 兼容迁移路径（Mode 2 `MutableCompat`）**：提供单线程无锁 `Message`/`Builder`/`OrBuilder` 兼容模式（`0 B/op`，性能基本追平 Mode 1 `Raw`），便于存量服务平滑迁移；异步跨线程发送只需在出口边界传递不可变编码字节（`copyEncodedBytes()` / `toByteArray()` / C++ `shared_encoded_bytes()`）。

### 5.3 `lazy-proto` 的局限与取舍（Cons）

1. **全树读写、从零构筑与极小包（Java B1–B4、O1、O3d）不占优**：当几乎 100% 字段均被访问/改写，或消息极小（`< 300 B`，如 241 B `MediaContent`）时，无未触及字节区间可供拼接，**LightProto 0.9.3** 与 **QuickBuffers 1.4** 凭借扁平生成的强类型字段快 `1.3x–2.9x`。在 12.4 KB `OrderEnvelope` 负载上，修改比例超过约 `~40%`（对比 LightProto）或 `~65%`（对比 QuickBuffers）的趋势区间后，扁平急切引擎反超。
2. **C++ 纯前缀提前退出只读场景慢于 `protozero`（A1/A2/O1a/O2a/O3a）**：当目标字段恰位于字节流最前部且允许放弃 Protobuf 严格的“后出现重复 Tag 覆盖前者（last-one-wins）”语义与随机访问时，`protozero` 可扫描 20 字节即 `break`（`37–116 ns`）；`lazy-proto` 扫描完整顶层至 EOF 以保证严格 Protobuf 语义和任意随机读写。
3. **输入缓冲区生命周期耦合（GC Pinning 风险）**：与 LightProto（`materialize()` 前）及 `protozero` 类似，`lazy-proto` 持有原始输入缓冲区引用（`byte[]` / `const uint8_t*`）。调用方就地篡改输入数组会破坏视图；在 Java 中长期缓存一个源自 1 MB 大包的小视图会锚定整块 1 MB 底层数组（需显式拷贝/序列化脱钩）。官方 PB 与 QuickBuffers 在解析时即与输入缓冲解耦。
4. **默认延迟校验（Deferred Validation）**：未访问的子消息在 `wrap()`/`parseFrom()` 阶段不展开，损坏的深层嵌套字节仅在访问时或显式调用 `validateDeep()`/`validate_deep()` 时报错（全量校验会抵消懒解析收益）。
5. **刻意聚焦单线程特定场景（不做通用全特性覆盖）**：JSON/TextFormat、Descriptor 反射、gRPC Stub、`equals`/`hashCode` 及复杂特性（如 `Any`、扩展字段）不在目标范围内；多线程不可变快照模式（Mode 3）因复杂度与分配税过高已**冻结开发**，有此需求应直接使用官方 `protobuf-java`。

### 5.4 工程选型速查表

| 典型业务场景 | Java 推荐 | C++ 推荐 | 核心原因 |
| :--- | :--- | :--- | :--- |
| **API 网关、RPC 代理、消息路由、PII 脱敏、字段富化、多路扇出、深嵌套批处理代理**（`> 400 B`、稀疏/局部修改、单线程复用、必须保留未知字段） | **`lazy-proto`** Mode 1 (`Raw`) 或 Mode 2 (`MutableCompat`) | **`lazy-proto`** Mode 1 (`WireView` / 强类型) | 比 LightProto 快 `4x–34x`、比 `libprotobuf` 快 `13x–150x`，`0 B/op`，自动保留未知字段，支持内容版本化多路扇出缓存 |
| **极致低延迟纯前缀只读路由**（仅读前 1–2 字段、无修改、确定无重复覆盖 Tag） | **`lazy-proto` Raw** / **LightProto** | **Mapbox `protozero`** | 流式游标读完前缀即提前终止（`37–50 ns`） |
| **全树业务逻辑、DB/缓存反序列化、`< 300 B` 极小 RPC、从零构筑消息** | **LightProto 0.9.3**（允许 Netty）或 **QuickBuffers 1.4**（无 Netty） | **`protozero`**（只读）/ **`libprotobuf` Reuse**（可变 DOM） | 100% 字段触及时，扁平生成字段免除 Tape 间接开销 |
| **通用多线程不可变对象树与全规范 Protobuf 特性**（反射/Descriptor、`Any`、JSON、gRPC） | **官方 `protobuf-java`** *(不推荐冻结的 Mode 3)* | **官方 `libprotobuf`** | 生态完整、无边界特性裁剪、天然线程安全 |

---

## 6. 核心结论与仓库索引

1. **Java 分层效果与真实性能边界**：将 `io.lazyproto.core`（`RawOrderEnvelope` / `RawWireView`）从 `Message`/`Builder` 兼容税中剥离后，Java Lower Level 在 **A1–A6、B1、B4 复用场景全部达到 `0 B/op`**（A2–A6 最高达 `28.71x`，B3 追平官方至 `0.97x`）；在需要 100% 解码全量 JVM `String` 的 **B2 劣势场景**中，Lower Level（`15,160 ns, 15,520 B`）优于 Compat（`18,437 ns, 19,545 B`），但仍明显慢于 Eager 单遍顺序反序列化（`0.46x`），符合“按需懒解析适用稀疏读写、全树 `String` 读取不占优”的架构预期。
2. **C++ 纯 Lower Level 在严格对等生命周期下全面领先**：即便在每轮新建对象（`Lazy-Fresh` vs `PB-Fresh`）并启用每轮 `do_not_optimize` + `clobber_memory()` + `observe_output` 防优化屏障后，A1–A6 仍实现 **`23.39x ~ 34.67x`** 领先，B1–B3 实现 **`2.16x ~ 6.85x`** 领先；复用模式下全场景 **`0 B/op`** 且全部优于 `libprotobuf` Reuse（含 B4 极小包 `1.01x`）。
3. **仓库索引**：
   - 统一协议定义：[order_envelope.proto](proto/order_envelope.proto)、[open_benchmarks.proto](proto/open_benchmarks.proto)
   - Java Lower Level（`lazy-proto-core`，零 `protobuf-java` 依赖）：[WireTape.java](lazy-proto-core/src/main/java/io/lazyproto/core/WireTape.java)、[ScratchUtf8Arena.java](lazy-proto-core/src/main/java/io/lazyproto/core/ScratchUtf8Arena.java)、[RawOrderEnvelope.java](lazy-proto-core/src/main/java/io/lazyproto/core/RawOrderEnvelope.java)、[RawWireView.java](lazy-proto-core/src/main/java/io/lazyproto/core/RawWireView.java)
   - Java Compat & 测试（`lazy-proto-compat` / `lazy-proto-benchmarks`）：[pom.xml](pom.xml)、[JavaProtoJmhBenchmark.java](lazy-proto-benchmarks/src/test/java/io/lazyproto/JavaProtoJmhBenchmark.java)、[OpenBenchmarksJmh.java](lazy-proto-benchmarks/src/test/java/io/lazyproto/OpenBenchmarksJmh.java)、[CrossLibraryParityTest.java](lazy-proto-benchmarks/src/test/java/io/lazyproto/CrossLibraryParityTest.java)、[OpenBenchmarksParityTest.java](lazy-proto-benchmarks/src/test/java/io/lazyproto/OpenBenchmarksParityTest.java)、[LazyProtoBenchmarkSuite.java](lazy-proto-benchmarks/src/test/java/io/lazyproto/LazyProtoBenchmarkSuite.java)、[LazyProtoCorrectnessTest.java](lazy-proto-benchmarks/src/test/java/io/lazyproto/LazyProtoCorrectnessTest.java)、[StatefulModelFuzzTest.java](lazy-proto-benchmarks/src/test/java/io/lazyproto/StatefulModelFuzzTest.java)、[LowerLevelFuzzAndRegressionTest.java](lazy-proto-benchmarks/src/test/java/io/lazyproto/LowerLevelFuzzAndRegressionTest.java)
   - C++ Lower Level（模块化头文件）：[Makefile](cpp/Makefile)、[wire.hpp](cpp/include/lazyproto/wire.hpp)、[tape.hpp](cpp/include/lazyproto/tape.hpp)、[wire_view.hpp](cpp/include/lazyproto/wire_view.hpp)、[order_envelope_view.hpp](cpp/include/lazyproto/order_envelope_view.hpp)、[test_main.cpp](cpp/tests/test_main.cpp)、[benchmark_main.cpp](cpp/bench/benchmark_main.cpp)、[open_benchmark_main.cpp](cpp/bench/open_benchmark_main.cpp)
