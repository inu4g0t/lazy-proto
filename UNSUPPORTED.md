# Lazy-Proto 不支持的行为与边界契约清单（Unsupported Behaviors & Explicit Non-Goals）

> **设计原则**：`lazy-proto` 聚焦于**单线程高吞吐数据面场景**（EventLoop / Thread-per-Core 网关、RPC 代理、路由转发、脱敏、字段富化、多路扇出）中的**“读少、改少、大部分字节原样透传”**负载。**本项目刻意不试图覆盖所有通用 Protobuf 场景**；对于不在目标边界内的协议特性、反射 API 或并发模型，我们采取**编译期 Fail-Fast 拒绝**、**运行期显式异常**或**明确冻结**策略，绝不静默产生与官方 Protobuf 不一致的行为。

---

## 1. 编译器（`protoc-gen-lazyproto`）在编译期显式拒绝的 Protobuf 特性

以下合法 `.proto` 语法在进入 [DescriptorIrBuilder.java](lazy-proto-compiler/src/main/java/io/lazyproto/compiler/ir/DescriptorIrBuilder.java) 时会**直接抛出编译错误（`CodeGeneratorResponse.error`）**，不再生成存在隐性语义偏差的代码：

| 特性 | 拒绝条件 | 原因与取舍 | 推荐替代方案 |
| :--- | :--- | :--- | :--- |
| **`proto2 required` 字段** | `Label.LABEL_REQUIRED` | 强约束要求每次 `parse`/`build` 递归扫描全树校验必填项，与懒解析 O(1) 入口目标根本冲突 | 改为 `optional`（或在业务入口显式校验），或使用官方 `protoc` |
| **`proto2` 显式 `[default = ...]` 默认值** | `FieldDescriptorProto.hasDefaultValue()` 非空 | 为保持扁平零值初始化与全后端一致默认语义，不维护自定义默认值表 | 使用 proto3 或零值默认 `proto2 optional`，或使用官方 `protoc` |
| **`proto2` 非零首值枚举** | `syntax = "proto2"` 且枚举首项数值 `!= 0` | proto2 枚举默认值为首项声明值，非零首项会破坏零值默认一致性 | 将枚举首项设为 `= 0`（同 proto3 约定），或使用官方 `protoc` |
| **`proto2` `group` 类型** | `Type.TYPE_GROUP`（WireType 3 / 4） | 已废弃的历史分组编码，与长度前缀 O(1) 跳过模型不兼容 | 改为嵌套 `message` |
| **`proto2` `extensions` / `extend`** | `extensionCount > 0` 或 `extensionRangeCount > 0` | 扩展字段需要全局 `ExtensionRegistry` 与动态槽位路由 | 使用 `proto3` 字段或 `google.protobuf.Any`（由官方 PB 解析） |
| **Protobuf `Editions` (2023+)** | 非 `proto2` / `proto3` 语法 | 当前仅面向 `proto3` 及上述 `proto2` 子集 | 使用官方 `protoc` |
| **C++20 保留内部命名空间 `lazyproto::detail`** | `target=cpp20` 最终解析出的目标命名空间为 `lazyproto::detail` 或 `lazyproto::detail::*`（无论来自 `package`、`cpp_namespace` 或 `cpp_namespace_suffix`），或在 `lazyproto` 命名空间下定义名为 `detail` 的顶层 `message`/`enum` | `::lazyproto::detail` 为 C++20 运行时（`generated_runtime.hpp`）及扁平嵌套类型隔离命名空间的保留边界，禁止用户代码落入该作用域以杜绝符号碰撞 | 使用其他 `package`，或通过 `cpp_namespace` / `cpp_namespace_suffix` / `class_suffix` 将用户类型映射到非保留命名空间 |

> **说明**：编译器仍支持不含上述特性的 **`proto2` 合法子集**（`optional` 显式 presence、默认零值、`[packed = true]` / unpacked repeated、首项为 0 的 closed enum — 且 `JavaCoreEmitter` 对未声明枚举值严格按 unknown 策略过滤而不覆盖已知槽位或切换 oneof）。

---

## 2. 已冻结且不推荐的模式（Mode 3 — Won't Fix）

| 模块 / 类别 | 状态 | 不推荐原因 | 替代路径 |
| :--- | :---: | :--- | :--- |
| **Mode 3：线程安全不可变 Java Compat**（`AbstractLazyMessage`、`AbstractLazyBuilder`、`ImmutableWireBase`、`WireOverlay`、`WireMergeEngine`、`LazyOrderProto`、`ProtoDocument`、`target=java_compat` / `JavaCompatEmitter`、`CompatOverlaySlots`） | **Frozen（冻结开发 · Won't Fix）** | 在懒解析树上强行提供多线程不可变快照导致代码量膨胀 ~6×、引入 `Base + Overlay + COW` 结构性分配税（B3 慢 `2.78×` 且多分配 `5.2 KB/op`）及复杂的并发可见性维护负担 | 单线程网关/代理使用 **Mode 1 (`lazy-proto-core` / C++20)** 或 **Mode 2 (`MutableCompat`)**；跨线程异步发送在出口边界调用 `copyEncodedBytes()` / `toByteArray()` / C++ `shared_encoded_bytes()` 交接不可变字节；通用多线程不可变对象树直接使用官方 `protobuf-java` |

---

## 3. 运行期刻意禁用（Fail-Fast `UnsupportedOperationException`）的官方 Protobuf API

在 Java Compat 层（Mode 2 `AbstractMutableCompatMessage` 与已冻结 Mode 3）中，以下会破坏懒解析性能模型或引入重型元数据树的 API 统一**显式抛出 `UnsupportedOperationException`**：

| 类别 | 不支持的方法 | 原因 |
| :--- | :--- | :--- |
| **结构等价与哈希** | `equals(Object)`、`hashCode()` | 正确实现必须递归反序列化全树所有字段与未知字段，静默摧毁懒解析收益；请按业务关键字段对比或比较序列化字节 |
| **Descriptor 反射读写** | `getDescriptorForType()`、`getAllFields()`、`hasField()`、`getField()`、`setField()`、`clearField()`、`hasOneof()`、`getOneofFieldDescriptor()`、`getRepeatedField*()`、`newBuilderForField()`、`getFieldBuilder()`、`getRepeatedFieldBuilder()` | 依赖全量 `FileDescriptor` 元数据与装箱对象；动态按字段号操作请使用 Mode 1 通用 `RawWireView` / C++ `WireView` |
| **`UnknownFieldSet` 对象物化** | `getUnknownFields()`、`setUnknownFields()`、`mergeUnknownFields()` | 未知字段在默认 `PRESERVE` 模式下已随原始字节区间**自动零拷贝原样保留**，无需物化 `UnknownFieldSet` 对象树 |
| **通用 `Parser` / 必填初始化诊断** | `getParserForType()`、`findInitializationErrors()`、`getInitializationErrorString()` | 请直接调用静态 `parseFrom(...)` / `reuse(...)` |
| **文本 / JSON 编解码与 gRPC Stub** | `JsonFormat`、`TextFormat`、`toString()` 全字段展开、gRPC Stub 生成 | 调试或控制面需要 JSON/TextFormat/gRPC 时，直接交由官方 `protobuf-java` / `libprotobuf` |

---

## 4. 并发、内存生命周期与校验语义的非目标（Non-Goals）

1. **不支持多线程并发读写同一实例（Mode 1 & Mode 2）**：
   - Mode 1（`Raw*` / `RawWireView` / C++20 视图）与 Mode 2（`MutableCompat`）均严格限定**单线程拥有与复用**（Thread-per-Core / `ThreadLocal`）。
   - Mode 2 中 `toBuilder()` / `build()` 返回 `this`（可变别名），不提供不可变快照隔离；跨线程传递必须显式 `toByteArray()` / `copyEncodedBytes()` / `clone()`。
2. **输入缓冲区借用（Zero-Copy Borrowing）与 GC Pinning**：
   - `wrap(buf, off, len)` / `reuse(buf, off, len)` 直接借用调用方输入缓冲区，**不支持调用方在视图存活期间就地篡改输入数组**；
   - 再次 `wrap()` / `reuse()` / `clear()` 后，此前获取的所有子视图引用与借用切片（`Utf8Slice` / `std::string_view`）**立即失效**；
   - 在 Java 中长期缓存一个源自超大报文的视图会锚定整块底层输入数组（GC Pinning），需要长生命周期持有时应显式拷贝所需字段或重新序列化。
3. **默认不执行入口全树预校验（Deferred Validation）**：
   - `wrap()` / `parseFrom()` 仅做 $O(1)$ 切片绑定，未访问的嵌套子消息内部畸形字节在未读取时不报错并在未修改转发时原样透传；
   - 若安全边界要求入口强校验，必须显式调用 `validateDeep()` / `validate_deep()`（会抵消未访问子树的懒解析收益）。
4. **不追求全树读取 / 极小包 / 从零构筑场景胜过 Eager 引擎**：
   - 当消息极小（`< 300 B`）或 100% 字段均需解析/改写时，请直接使用 **LightProto** / **QuickBuffers**（Java）或 **`protozero`** / **`libprotobuf` Reuse**（C++）。详细边界数据见 [TECHNICAL_REPORT.md](TECHNICAL_REPORT.md) §5。
