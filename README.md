# FarField

**面向 Minecraft `26.3`（NeoForge + RenderPearl Vulkan）的客户端远景地形 LOD 引擎。**

> **Vulkan GPU 驱动可见性**、**零回读 Compute 贪心网格化**、**分级 ID 金字塔存储** 与 **原生态/光影包双路径光栅化** 为核心。

---

## 特性

- **GPU 驱动与持久八叉树遍历**：由 Vulkan Compute（`traverse.comp`）配合双阶段 Reverse-Z Hi-Z 深度金字塔在显存中完成视锥剔除、遮挡剔除与屏幕误差细分决策
- **零回读 Compute 网格化**：`VulkanIdMesher` 直接从 ID 体素窗口在设备本地显存生成紧凑 8 字节四边形（`DIRECT_8B`）与四角体素 AO 补丁，通过 GPU-to-GPU 拷贝写入分页显存池
- **三层 ID 金字塔与堆外冷池**：`IdWorld` 将状态压缩为 `state << 8 | light`，结合 Hot / Warm / `OffHeapColdStore`（4 MiB 原生 Slab + 32 字节对齐句柄）将海量祖先体素移出 JVM 堆
- **亚像素双引擎光栅化**：远景 1–2 px 微小面元，提供基于 64-bit 原子 `uint64_t`（Reverse-Z + 预光照色彩）的独立异步计算软光栅管线，同时支持原版渲染与第三方光影包扩展

---

## 技术栈与依赖

| 维度 | 选型与版本 |
| :--- | :--- |
| **运行环境** | Minecraft `26.3` · NeoForge `26.3.0.6-beta` · Java `25` |
| **前端依赖** | Sodium `0.9.2+mc26.3` · RenderPearl Vulkan Backend |
| **图形 API 与扩展** | LWJGL Vulkan 1.2 · VMA · Shaderc<br>`VK_EXT_mesh_shader` · `VK_KHR_dynamic_rendering` · `VK_KHR_push_descriptor` · `VK_KHR_synchronization2`<br>`VK_KHR_buffer_device_address` · `VK_EXT_shader_atomic_int64` · `VK_KHR_draw_indirect_count` · Subgroup Ballot/Shuffle/Arithmetic |
| **持久化与压缩** | RocksDB `org.rocksdb:rocksdbjni:10.2.1` · Zstd `com.github.luben:zstd-jni:1.5.7-3` |
| **基础数据结构** | `it.unimi.dsi.fastutil` 原生类型集合 · `sun.misc.Unsafe` / LWJGL `MemoryUtil` 堆外内存 |

---

## 数据结构与存储体系

### 1. 八叉树坐标键（`LodNodeKey`）

每个节点代表自身层级分辨率下的 `16 × 16 × 16` 体素砖块（`level = 0..7`，源码上界 `MAX_LEVEL = 20`；方块边长 `16 << level`）：

- **L0 网格分组（`MeshGroups`）**：存储、选择与遍历保持 `16³` 粒度，但 `level == 0` 在网格化与绘制阶段合并为 `32³`（由 `octant-0` 的 `owner` 节点统一承载，跨子块边界贪心合并减少约 20% 面片并削减 7/8 提交次数）。
- **64-bit 紧凑编码（`LodNodeKey.packed()`）**：覆盖 `|y| < 256` section 与 `|x|, |z| < 2²⁴` 节点坐标

### 2. 三层 ID 金字塔（`IdWorld` / `IdNode` / `OffHeapColdStore`）

启用 `farfield.idDirectL0` 与 `farfield.idCoarseOnDemand` 后，客户端维护 `L0..L7` 双通道（`SOLID = 0`、`FLUID = 1`）ID 金字塔：

- **单元格式**：`state << 8 | light`（`EMPTY_STATE = 0xFFFFFE`，含浸水方块双通道计数与局部表面下降 `fluidDrops`）。
- **Hot 层（L0..TOP 快速窗口）**：原始 `int[4096]` / 快速索引结构，默认容量随堆大小自适应，直接支持毫秒级邻域拼装。
- **Warm 层（`IdNode` 调色板压缩）**：按首次出现构建局部状态调色板 + 位压缩编码（均匀节点 `O(1)` 表示），默认保留 `8,192`（≥6 GiB 堆）或 `4,096` 个热用祖先节点。
- **Cold 层（`OffHeapColdStore` 原生堆外 Slab）**：
  - 将冷态祖先节点移出 JVM 堆，放入 `4 MiB` 对齐的原生缓冲区（`MemoryUtil.memAlloc`），通过 `java.lang.ref.Cleaner` 自动回收。
  - **64-bit 句柄寻址**（32 字节对齐，`SLAB_BYTES = 4 MiB`）：支持 `len == 0` 的纯均匀节点内联标记，并在读锁下完成非阻塞反序列化。

### 3. 双数据库持久化（`WorldDatabase` & `IdSectionStore`）

- **`WorldDatabase`（RocksDB `world-db-v2-ids`）**：
  - 4 个列族：`META`（修订号、节点时间戳 `nodeStamp`、统计计数器）、`MAPPINGS`、`FACTS`、`DERIVED`。
  - **异步写后缓存（`writeBehind`）**：提交立即可见于无锁 `ConcurrentSkipListMap` 内存覆盖层，后台单写线程按序合批落盘；配合 `4 MiB` 元数据读缓存（`MetadataReadCache`）与窗口预取 `MultiGet`。
- **`IdSectionStore`（独立 L0 ID 库）**：
  - 按 `n + key`（压缩 `IdNode` + 64 噪声生物群系）、`p + stateId`、`b + biomeId` 分开存储，使用 **64 分片原语读缓存** 与独立的缺省布隆过滤/缺失集合（`ABSENT_LIMIT = 1M`）。

### 4. 虚拟分页显存池（`PagedGeometryStore` & `DIRECT_8B`）

- **分页架构（`GeometryPageTable`）**：每个材质层（Bank）拥有 4 块显存 Slab；物理/虚拟页固定 `64 KiB`（64 字节对齐），虚拟地址空间为物理上限的 `4×`，支持运行期后台页搬移而不改动已上传实例的虚拟基址；旧页经 Vulkan Fence 验证完成后再回收。
- **极简图元格式（`DIRECT_8B` / `format 82`）**：每个合并后的 Quad 仅占 **`uvec2`（8 字节）**，实例记录按 `OpaqueFaceGroups` 4 字前置头分法线朝向组，附带 **5 个渲染分桶**：
  - `R0`：无 Discard 实心不透明表面（含末尾解耦体素四角 AO 补丁 `AO_DATA`）
  - `R1`：结构性镂空 / 粗层级边沿垂面（`RECT`）
  - `R2`：半透明流体与玻璃（`RECT`）
  - `R3`：远景微装饰镂空面（`DIRECT_8B`，支持按屏幕像素大小平滑剔除）
  - `R4`：受相机-天空可见门控（`cameraSkyGated`）控制的地下实心表面（高空视角自动整桶跳过，消除地下空洞提交）

---

## 端到端网格化与渲染管线

```mermaid
flowchart TD
    Source["地形数据层: 原生区块捕获 / IdSectionStore / IdWorld 金字塔"] --> Mesher["Vulkan Compute 零回读网格化 (id_mesh.comp / id_mesh_coarse.comp)"]
    Mesher -->|"GPU-to-GPU 拷贝"| PagedVRAM["PagedGeometryStore (64 KiB 虚拟分页显存池)"]
    PagedVRAM --> HiZ1["Early Reverse-Z Hi-Z 金字塔 (hiz.comp / hiz_fused.comp)"]
    HiZ1 --> Traverse["GPU 八叉树遍历与误差细分 (traverse.comp)"]
    Traverse -->|"写回流式请求队列"| Source
    Traverse --> Split["分桶间接指令拆分与排序 (mesh_split_indirect.comp / compact_ordered.comp)"]

    Split --> NativePath{"渲染路径分支"}
    NativePath -->|"原生态 FarField 管线"| NativeRaster["原生不透明光栅 + 独立异步 Compute 软光栅 (native_soft_raster.comp)"]
    NativeRaster --> PostSSAO["深度 Mip 与四步 Compute Post-SSAO (ssao_depth_mip / ssao / ssao_filter / composite)"]

    NativePath -->|"第三方光影包 (ShaderPackBridge v8)"| PackVis["Visibility Buffer (R32UI / Depth) + VK_EXT_mesh_shader (lod_opaque.task/mesh)"]
    PackVis --> PackSoft["异步 Compute Queue 软光栅重叠 (packSoftRaster + VulkanAsyncCompute)"]
    PackSoft --> PackShade["光影包全屏着色与阴影多视角 (shadow_commands.comp)"]

    PostSSAO --> Trans["顺序无关 / 深度归并半透明 (translucent_*.comp / gather_ordered.comp)"]
    PackShade --> Trans
    Trans --> Seamless["SectionReadiness 与 Sodium 区块无缝衔接"]
```

### 管线分阶段拆解

| 阶段 | 核心类与着色器 | 关键机制 |
| :--- | :--- | :--- |
| **1. 零回读 Compute 网格化** | `VulkanIdMesher`<br>`id_mesh.comp` · `id_mesh_coarse.comp` | **L0（`32³`）**：提取 `34³` 含邻域窗口 + 512 群系；**L1–L5（`16³`）**：双通道 + 6 面邻域 + 流体垂落；工作组 32 路并行切片贪心合并，直接输出 `R0..R4` 至 Staging/VRAM 并 `vkCmdCopyBuffer` 入页 |
| **2. GPU 可见性与细分** | `VulkanVisibility` · `SubmittedNodes`<br>`traverse.comp` · `hiz*.comp` · `mesh_dispatch.comp` | 在 GPU 端维护持久化节点拓扑表与历史状态；按屏幕投影误差决定沿用、细分或请求流式升级；支持 Initial / Final / Late 三段遮挡裁剪与帧时间自适应 `adaptiveKnownStep` |
| **3. 异步 Compute 亚像素软光栅** | `VulkanNativeSoftRaster` · `VulkanAsyncCompute`<br>`native_soft_raster.comp` · `lod_pack_soft_raster.glsl` | 通过 `soft_expand_indirect.comp` 按面片屏幕面积过滤极远/微装饰 Quad；利用 32-lane Subgroup 无屏障设置与 24.8 定点 4 边光栅，将 `[Reverse-Z 32b | valid/noFog 2b | R10G10B10 30b]`（原生态）或 `payloadIdx`（光影包 VisBuffer）以 64-bit `atomicMax` 写入，并在独立计算队列上与硬件管线通过时间线信号量（Timeline Semaphore）并行重叠 |
| **4. 硬件光栅 / Mesh Shader** | `VulkanMeshShader` · `VulkanVisibilityBuffer`<br>`lod_opaque.task` · `lod_opaque.mesh` · `lod_solid.mesh` · `lod_compact.vsh` | 优先启用 `VK_EXT_mesh_shader` 按 8/16 quad meshlet 进行 Task/Mesh 级 Subpixel 与背面四边面剔除；未启用时回退到无顶点缓冲（Instanced Indirect）+ `TexelBufferViews` 查表路径；同时兼容光影包 **Shadow Pass 多视口合并**（`shadow_commands.comp`） |
| **5. Post-SSAO 与无缝融合** | `VulkanSsao` · `ReadinessMaskAllocator`<br>`ssao*.comp` · `translucent_*.comp` | 仅对 LOD 不透明深度计算半分辨率/Tile Mip SSAO，不污染 Sodium 原版近景与透明 pass；`SectionReadiness` 动态掩码精确剔除已被原版接管的区块，保证近远景交界无 Z-fighting |

## 模块结构与构建方式

### 仓库布局

```text
FarField/
├── src/
│   ├── main/java/dev/farfield/
│   │   ├── client/render/    # Vulkan 管线、PagedGeometryStore、Hi-Z、VisBuffer、MeshShader、SSAO
│   │   ├── client/facts/     # 原生捕获、材质烘焙、Voxel AO 与状态标记
│   │   ├── lod/              # LodNodeKey、MeshGroups、IdWorld、OffHeapColdStore、RocksDB 存储
│   │   └── mixin/            # RenderPearl Vulkan 后端、Sodium 衔接、客户端生命周期 Hook
│   └── main/resources/assets/farfield/shaders/
│       ├── compute/          # 21 个 Vulkan Compute 着色器 (遍历/Hi-Z/网格化/软光栅/SSAO/半透明)
│       ├── mesh/             # VK_EXT_mesh_shader Task & Mesh 着色器
│       ├── core/             # 核心渲染 / 合成 / Spill 顶点与片元着色器
│       └── include/          # 共享 GLSL 几何解包、相机投影与光影包 ABI 库
├── monitor-common/           # 客户端/服务端共享监控与诊断状态定义 (:monitor-common)
└── server-addon/             # 配套服务端扩展模组 (:server-addon)，负责分流、流控与异步地形供数
```

### 构建与运行

确保本机已安装 **JDK 25**
