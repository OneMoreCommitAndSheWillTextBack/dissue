# `dissue` 访存路径与超标量流水线时序优化分析报告

基于当前 `lsu-profile` 分支的最新工作树代码（已包含流水化非阻塞 DTLB、`TranslationReplayQueue`、S4 Load 旁路及 `storeFastComplete`）与 `run/perf/` 中的实测性能计数器数据，本报告从**周期级流水时序（IPC / 逐拍延迟与吞吐）**和**电路级组合逻辑时序（Fmax / 综合关键路径）**两个维度，逐拍拆解 Load、Store 及整条双发射流水线的优化空间。

---

## 一、 核心瓶颈全景（结合实测计数器印证）

当前微架构的数据通路划分非常清晰，但多处**保守的跨模块打拍、过小的在途事务槽位、以及未缓存的页表遍历（PTW）锁**限制了超标量后端与非阻塞缓存潜力的释放。现有测试日志中的几组标志性数据可以直接与 RTL 瓶颈一一对应：

| 现象（来自 `run/perf/` 实测日志） | 实测指标数据 | 对应的 RTL 根因 |
| :--- | :--- | :--- |
| **L1 全命中顺序访存吞吐受限** (`sv32-dtlb-seq-4m`) | `LoadTxn full stall: 65,952`；`DCache hit-under-miss: 1`（26.4 万次访问中仅触发 1 次！） | **L1 命中 Load-to-Use 高达 6 拍**，而 `loadTxnEntries` 仅有 **2** 项；只要 2 次访问进入 MSHR，在途 Load 槽位立即耗尽，彻底卡死后续 Hit-Under-Miss |
| **4KB 页表跨页访存断崖下跌** (`sv32-dtlb-strided-4k` vs `4m`) | `4k` 耗时 **11.48M 拍**（IPC 0.641），比 `4m`（6.30M 拍，IPC 1.166）慢 **82%** | PTW 被标记为 `cacheable = false` 走慢速标量 AXI，且每次 PTE 读强制请求 `DCache.cleanInvalidate`，而该操作要求 **`!mshrValid.orR`**——只要有 DCache Miss 在途，非阻塞 DTLB 的 PTW 就被彻底锁死在 `outbound` 队头 |
| **连续写密集循环严重停顿** (`sv32-dtlb-store-4k`) | `StoreQueue full stall: 514,180`（占总周期 **47.8%**）；`MSHR merge: 198,004` | 无写合并（逐个 32-bit 排空）、全行覆写仍发 4-beat AXI 读回填、合并的 4 个 Store 在 `mshrResponding` 串行逐拍写回（4 拍），且脏行写回期间禁止分配第 2 个 MSHR 且阻塞 AXI 读 |
| **通用整数基准发射受阻** (`106.qsort`) | `IssueQueue older store block: 453,607`（占总周期 **14.2%**）；`backend blocked: 767,409` | Store 未拆分 STA/STD（等慢速写数据时阻塞所有年轻 Load），`IssueQueue` 无条件禁止年轻 Load 越过未发射 Store 预翻译；同时 `Dispatch` 将所有分支视为派发截断边界，浪费双发射带宽 |

---

## 二、 Load 指令全路径逐拍拆解与优化点

### 2.1 当前 Load 逐拍时序图（L1 DTLB 命中 + L1 DCache 命中，空队列最优情况）

```mermaid
flowchart LR
  FQ["FetchQueue"] -->|"F_deq: fetchReg"| D0["D0: Decode + Dispatch"]
  D0 -->|"写 IQ 寄存器"| E0["E0: IQ 发射 + LSU S0 AGU"]
  E0 -->|"写 TQ 寄存器"| E1["E1: TQ Head -> MMU 查找"]
  E1 -->|"写 DTLB/Bypass 寄存器"| E2["E2: MMU Resp -> hitFastPath"]
  E2 -->|"写 tReq/tValid 寄存器"| E3["E3: S3 查 SQ + 分配 LTQ + DCache 查找"]
  E3 -->|"写 hitResp 寄存器"| E4["E4: Mem Resp -> Core FIFO"]
  E4 -->|"写 bufferedDmemResp"| E5["E5: LTQ 合并符号扩展 + 唤醒写回"]
  E5 -->|"写 IQ ready 寄存器"| E6["E6: 依赖指令发射 / Load 退休"]
```

逐拍明细对照 RTL：

| 周期 | 所在模块与关键信号 | 发生的操作与硬件开销 |
| :---: | :--- | :--- |
| **E0** | [IssueQueue.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/issue/IssueQueue.scala#L130-L134) $\rightarrow$ [LSU.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/lsu/LSU.scala#L250-L292) | `memIssue.fire`；S0 计算 `src1 + imm`、对齐检查，写入 `TranslationQueue`（`tq` 无空队列直通，必等下一拍）。 |
| **E1** | [TranslationQueue.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/lsu/TranslationQueue.scala#L144-L145) $\rightarrow$ [LsuMmu.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/lsu/LsuMmu.scala#L58-L76) | `tq.head` 发起 `mmu.req.fire`，预留 `replay` 槽；Sv32 查 [DTLB.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/lsu/DTLB.scala#L238-L249) 打入 `respReg`，**即使 M/Bare 模式也打入 `bypassResp` 寄存器等 1 拍**。 |
| **E2** | [LSU.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/lsu/LSU.scala#L488-L504) | `mmu.resp.fire`；即便走 `hitFastPath` 释放 `replay` 槽，**Load 仍必须打入 `tReq/tResp/tValid` 寄存器**（不像 `storeFastComplete` 当拍完成）。若 `hitFastPath` 不满足，走 `replay` 再多花 **+1 拍**。 |
| **E3** | [LSU.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/lsu/LSU.scala#L411-L473) $\rightarrow$ [DCache.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/mem/DCache.scala#L449-L455) | S3 查 `StoreQueue` 转发；若全转发（`fullForward`），本拍唤醒写回（**Load-to-Use = 4 拍**）。否则分配 `LoadTxnQueue` 槽，经 `bypassLoadCandidate` 跳过 `s4Bits`、经 `outbound` 空队列直通送达 `DCache`，比较 Tag 并将读数据锁存进 `hitResp`。 |
| **E4** | [Core.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/Core.scala#L213-L214) | `DCache` 输出 `hitResp`，被顶层 **`bufferedDmemResp = Queue(..., pipe=false, flow=false)` 无条件拦截打 1 拍**。 |
| **E5** | [LoadTxnQueue.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/lsu/LoadTxnQueue.scala#L118-L159) | 合并部分转发字节、做 `lb/lh` 符号扩展，驱动 `lsu.writeback` 和 `lsu.wakeup`（**若本拍恰有 Store 在 S2/S3 完成写回，Load 会被 `allowComplete=false` 再卡 1 拍！**）。 |
| **E6** | [IssueQueue.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/issue/IssueQueue.scala#L277-L288) | 依赖该 Load 的整数指令在 IQ 中看到 `ready=1` 并正式发射（**L1 命中 Load-to-Use 总计 = 6 拍**）。 |

### 2.2 Load 路径具体可优化点

#### L1.【高收益 · 极低改动】扩充 `loadTxnEntries` 与 `DataMemTxn.slotWidth`
- **问题定位**：[config.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/config.scala#L275) 中 `loadTxnEntries = 2`，而单条命中 Load 从 E3 分配 LTQ 到 E5 释放需要跨越 3 个周期；稳态最大吞吐被硬卡在 $\le 2/3 = 0.67$ 条/拍。更严重的是，`DCache` 设计了 `mshrEntries = 2`、`waitersPerMshr = 4` 和 Hit-Under-Miss，但只要有 **2 条 Load 发生 Cache Miss**，2 个 LTQ 槽位就 100% 占满，后续所有可命中的年轻 Load 全部卡死在 S3！
- **优化方案**：
  1. **零协议改动**：直接将 `loadTxnEntries` 从 `2` 改为 `4`（当前 [CoreBundle.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/bundle/CoreBundle.scala#L53) 中 `DataMemTxn.slotWidth = 2` 原生支持 4 个槽位）；
  2. **进阶一步**：将 `DataMemTxn.slotWidth` 从 `2` 扩为 `3`（总 tag 宽从 4 bit 变为 5 bit），把 `loadTxnEntries` 设为 `6~8`、`storeTxnEntries` 设为 `6~8`，彻底匹配 2-MSHR × 4-Waiter 的非阻塞带宽。

#### L2.【高收益 · 低改动】消除顶层 `bufferedDmemResp` 对 DCache 路径的 +1 拍惩罚
- **问题定位**：[Core.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/Core.scala#L211-L214) 为了防止“内存响应组合逻辑直接触发新内存请求形成环路”，在 `Mem` 与 `Backend` 之间放了一个 `flow = false, pipe = false` 的两项 `Queue`，导致**每次 DCache Load 命中、MSHR 返回、Store 排空、PTW 返回全都白白多花 1 拍**。
- **优化方案**：
  - 观察 [DCache.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/mem/DCache.scala#L333-L345)：`DCache.io.resp` 完全由内部寄存器（`hitResp` 或 `mshrWaiters/mshrBeats`）驱动，**不存在**从 AXI 或 `dmemReq` 到 `dmemResp` 的组合直通！真正有 AXI 组合直通的只有 [AxiDataAccess.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/mem/AxiDataAccess.scala#L74-L86) 中的 `readResponseBypass / writeResponseBypass`（仅用于极冷门的 MMIO/AMO 旁路访问）。
  - 只需两步即可安全拿掉 `bufferedDmemResp`（或改为 `pipe = true, flow = true`）：
    1. 在 `AxiDataAccess` 中关闭 `readResponseBypass / writeResponseBypass`（统一走 `sResp` 寄存器输出，仅冷路径 +1 拍）；
    2. 配合 L1 扩充 `LoadTxnQueue` / `StoreDrainEngine` 容量后，去掉 [LoadTxnQueue.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/lsu/LoadTxnQueue.scala#L107) 与 [StoreDrainEngine.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/lsu/StoreDrainEngine.scala#L68-L71) 中 `freeEntry = !active || release` 的同拍释放重分配旁路（改为纯寄存器 `!active` 判空），从源头彻底切断 `dmemResp -> dmemReq` 组合耦合。
  - **收益**：所有 L1 命中 Load-to-Use 立刻从 **6 拍降至 5 拍**，所有 Cache Miss 唤醒与 Store 排空周期同步减少 1 拍，且改善关键路径！

#### L3.【高收益 · 中改动】压缩 LSU 前端空载流水级数（6 拍 $\rightarrow$ 4 拍）
- **问题定位**：一条 Load 在真正访问 `DCache`（E3）之前，先经历了 **E0（入 TQ）$\rightarrow$ E1（查 DTLB/Bypass）$\rightarrow$ E2（写 `tReg`）** 整整 3 拍前端开销：
  1. 当 `tq` 为空且 `!lupPending` 时，[TranslationQueue.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/lsu/TranslationQueue.scala#L139-L145) 不支持 S0 请求直接向 `LsuMmu` 发起查找；
  2. M 模式或 `satp.MODE=0`（Bare 模式）在 [LsuMmu.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/lsu/LsuMmu.scala#L61-L73) 仍硬打一拍 `bypassValid`；
  3. E2 命中时，`Store` 有 `storeFastComplete` 当拍写回，而 `Load` 即使满足 `hitFastPath` 也必须先锁存进 `tReq/tValid` 等 E3 才查 SQ 和发 `DCache`（[LSU.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/lsu/LSU.scala#L498-L504)）。
- **优化建议（兼顾 Fmax 主频）**：
  - **推荐做法（保 500MHz 主频）**：**不要**把 E2 的 DTLB 输出与 E3 的 SQ 16 项查找 + DCache Tag 比较串在同一拍（否则必成综合最差路径）；而是在 **S0 $\rightarrow$ S2 增加空队列旁路**：当 `tq.empty && replay.reserveReady && (!lupPending || mmu.resp.fire)` 时，允许 S0 计算出的 `inputAddr` 直接在 E0 发起 `LsuMmu` 查找（或将 DTLB 改为与虚拟地址同拍索引）。这样既不拉长 S3 关键路径，又能再省 **1 拍**！叠加 L2 后，L1 命中 Load-to-Use 从 **6 拍直降至 4 拍**，Store-to-Load 转发降至 **3 拍**。

#### L4.【中高收益 · 低改动】解除 Store S2/S3 完成对 Load 写回/唤醒端口的抢占
- **问题定位**：[LSU.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/lsu/LSU.scala#L844) 规定 `loadTxns.io.allowComplete := !pipeWriteback.valid && !frontendWriteback.valid`。当一条普通 Store 在 S2/S3 完成地址翻译时，它会拉高 `pipeWriteback.valid` 以标记 ROB `done=1`。尽管 Store **不写寄存器堆、也不产生 IQ `wakeup`**，它却抢走了 LSU 唯一的写回口，导致同拍从内存返回的 Load 被迫在 `LoadTxnQueue` 里多等 1 拍才能唤醒依赖指令并释放 LTQ 槽！
- **优化方案**：
  - **方案 A（最彻底）**：在 [ROB.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/ROB.scala#L53) 为 LSU 普通 Store 增加一个极窄的独立完成口（仅写 `done / storeAddr / storeData / storeMask`），让 `lsu.writeback` 专供 Load / 异常 / SC / AMO 使用；
  - **方案 B（零接口改动）**：翻转优先级——当 `loadTxns` 有有效 Load 响应返回且与 `storeFastComplete` 冲突时，优先让 Load 写回唤醒，Store 走 `tValid` 慢路径延后 1 拍标记 ROB `done`（Store 离退休还有很远，延后 1 拍几乎零代价，而 Load 唤醒直接决定关键链 IPC！）。

---

## 三、 Store 指令、转发与排空（Drain）路径剖析

### 3.1 当前 Store 全生命周期逐拍图

```mermaid
flowchart LR
  D0["D0: Dispatch 分配 ROB+IQ+SQ"] -->|"等 src1 & src2 全就绪"| E0["E0: IQ 发射 -> TQ"]
  E0 --> E1["E1: TQ -> MMU 查找"]
  E1 --> E2["E2: storeFastComplete 更新 SQ=resolved & ROB=done"]
  E2 -->|"到达 ROB Head"| C0["C0: Commit 标记 SQ=committed"]
  C0 --> C1["C1: StoreDrainEngine 锁存 holdValid"]
  C1 --> C2["C2: S4 仲裁 -> Outbound -> DCache 写合并"]
  C2 --> C3["C3: hitResp -> Core FIFO"]
  C3 --> C4["C4: 释放 storeTxn & SQ 槽位并压缩 order"]
```

### 3.2 Store 路径具体可优化点

#### S1.【极高收益 · 中改动】放宽 `loadOrderBlocked` 与拆分 Store 地址/数据（STA / STD）
- **问题定位**：在 `106.qsort` 中，就绪指令因 `older store` 被卡在发射队列的周期高达 **453,607 拍（占总运行周期 14.2%）**！原因有二：
  1. [IssueQueue.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/issue/IssueQueue.scala#L76-L82) 中只要 IQ 内存在任何 `entryAge(j) < entryAge(i)` 的未发射 Store，`loadOrderBlocked` 就无条件置高，禁止所有年轻 Load 发射——哪怕此时 `TranslationReplayQueue` 完全空闲、年轻 Load 原本可以先去把耗时的 DTLB Miss / PTW 跑完！
  2. Store 在 IQ 中必须等 `src1`（基址）和 `src2`（写数据）**全部就绪**才能发射。高频代码如 `a[i] = load_or_mul_result; x = b[j];` 中，基址 `&a[i]` 早就已知，仅因写数据未算出，该 Store 在 `StoreQueue` 中一直处于 `allocated`（地址未知）状态，把后面所有无关地址的 `lw` 全部死死堵住。
- **分步优化方案**：
  - **第一步（低改动即可见效）**：将 IQ 的 `loadOrderBlocked` 改为资源水位门控——统计 IQ + TQ 中更老 Store 的数量 `olderPendingStores`，只要 `replay` 剩余空闲槽位 `>` `olderPendingStores`（或保证至少预留 1 个槽位给最老 Store），就允许年轻 Load 提前进入 LSU 完成 DTLB 翻译甚至触发非阻塞 PTW，在 `replay` 队列里安静等待老 Store 解析地址即可。
  - **第二步（进阶高收益）**：**拆分 STA（Store Address）与 STD（Store Data）**。在 IQ 中当 Store 的 `src1.ready` 时即可走 `memIssue` 进入 LSU 翻译并将物理地址写入 `StoreQueue`（状态细分为 `addrResolved` 与 `dataResolved`）；`src2` 可在就绪时直接旁路写入 `StoreQueue` 数据阵列。这样在 [StoreQueue.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/lsu/StoreQueue.scala#L201-L205) 中，只有**物理字地址真正命中该 Store 且 `!dataResolved`** 的年轻 Load 才需要等待，90% 以上不同地址的年轻 Load 可直接越过发射！

#### S2.【高收益 · 低/中改动】`StoreDrainEngine` 空载直通 + 已提交写合并（Store Coalescing）
- **问题定位**：
  1. [StoreDrainEngine.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/lsu/StoreDrainEngine.scala#L75-L100) 从 `StoreQueue.normalDrain` 接收已提交 Store 后，必须先打入 `holdValid` 寄存器，下一拍（C2）才向 S4 仲裁器拉高 `request.valid`；同时 MMIO Store 完成时在 [LSU.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/lsu/LSU.scala#L171-L177) 又多打了一拍 `serializedSuccessPending`。
  2. `memcpy / memset / 函数栈帧保存` 会产生密集的连续 `sb / sh / sw`。当前每条指令独立占用 1 个 `storeTxn` 槽和 1 次 `DCache` 写端口。
- **优化方案**：
  1. 当 `!holdValid` 时允许 `normalDrain` 在 `StoreDrainEngine` 中组合直通到 `io.request`（或在 `request.fire` 同拍无缝续接下一条 `normalDrain`——当前 line 75 `canCapture = hasFreeSlot && (!holdValid || io.request.fire)` 已支持续接，但首发空载仍多 1 拍）；
  2. 在 `StoreDrainEngine`（或 `StoreQueue` 排空口）加入 **16B Cache-Line 粒度的写合并缓冲（Write Coalescing Buffer）**：将连续 `committed` 且同属一个 16B（或 32-bit 字）Cacheable 行的多个 Store 合并为一个请求下发（`DCache` 原本就存 128-bit 整行，支持整行字节掩码合并写入！），不仅将排空吞吐翻倍，还能在 **16B 全掩码写满（Full-Line Write）** 时通知 `DCache` 直接跳过 4-beat AXI 读回填（Write-Allocate Refill Elision），直接消除 `sv32-dtlb-store-4k` 类负载一半以上的总线流量！

---

## 四、 MMU/PTW、D-Cache 与 AXI 总线子系统优化点

> [!IMPORTANT]
> **当前全系统最大的单一性能失分点**位于 `Mem.scala` 对 PTW（页表遍历）的处理路径：PTW 既绕过了 `DCache`，又通过 `cleanInvalidate` 与在途 `DCache` MSHR 形成了全局串行互斥。

### M1.【核弹级收益 · 中改动】将 PTW 页表读取接入 `DCache`（Cacheable PTW）
- **问题定位**：
  - [MmuBundle.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/mmu/MmuBundle.scala#L50-L62) 中 `MmuMemReq.pteRead` 将 `cacheable` 设为 `false.B`；
  - [Mem.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/mem/Mem.scala#L92-L126) 为了防止软件刚修改的脏页表项还留在写回式 `DCache` 里，对**每一次**前端/后端 PTE 读取都拉高 `dcache.io.cleanInvalidate.valid`；
  - 而 [DCache.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/mem/DCache.scala#L264-L269) 要求 `maintenanceCanInspect = !maintenanceWriteActive && !mshrValid.asUInt.orR && !hitRespValid`，且在 `cleanInvalidate.valid` 期间直接拉低 `dcache.io.req.ready`！
  - **灾难性后果**：
    1. 每次 4KB DTLB Miss 要做 2 次无缓存标量 AXI 读（经 `AxiDataAccess` 再多 +1 拍 `sReadReq`），一级根页表 PTE（总共就几个字！）完全无法被缓存；
    2. 只要 `DCache` 里有任何一个数据 Miss 的 MSHR 在跑（例如 `strided-4k` / `random-4k`），后续指令触发的非阻塞 DTLB PTW 请求就会被死死卡在 `Mem.io.dmemReq` 入口，顺带把 LSU `outbound` 队列堵死！这直接解释了为什么引入非阻塞 DTLB 后 `sv32-dtlb-strided-4k` 仍高达 11.48M 拍。
- **优化方案**：
  - 对于 `!MemAddress.isDevice(pteAddr)` 的常规内存页表项，**直接设置 `cacheable = true.B` 并路由进 PIPT `DCache`**（主流处理器如 Rocket / BOOM / 香山的标准做法）！
  - **一致性天然成立**：因为软件修改 PTE 的 Store 提交后本就写入同一个物理索引的 `DCache`，PTW 直接读 `DCache` 天然能读到最新脏数据，**完全不再需要 `cleanInvalidate`**！
  - **收益**：根页表（L1 PTE）命中率接近 100%（1 拍返回），叶页表（L0 PTE）每 4 个相邻页共享同一 16B Cache Line（75% 空间局部性命中），且 PTW 可在 DCache MSHR 期间自由并发 Hit-Under-Miss！

### M2.【高收益 · 中改动】`DCache` 回填尾拍直通（或关键字段优先）与合并 Waiter 快速消解
- **问题定位**：
  1. **尾拍无直通**：对比 ICache 的 [AxiReadRefill.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/mem/AxiReadRefill.scala#L28-L37) 在 `finalBeat` 当拍即通过 `bypassResponse` 给出数据，[DCache.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/mem/DCache.scala#L508-L516) 在收到最后 1 拍 AXI 数据（`refillLast`）时只写数组并转入 `mshrResponding`，必须多等 1 拍才响应第 0 个 Waiter。
  2. **合并写 Waiter 逐拍串行**：在 `sv32-dtlb-store-4k` 中有 198,004 次访问合并进了 MSHR。回填完成后，`mshrResponding` 花 **4 个周期**逐个处理 4 个 Waiter，期间前 3 拍 `DCache.io.req.ready` 持续为低（[DCache.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/mem/DCache.scala#L298-L314)）。
- **优化方案**：
  1. 在 `refillLast && !hasResponding && !hitRespValid` 当拍直接用 `completedLine` 旁路响应 `mshrWaiters(0)`，若 `mshrWaiterCount === 1`（最常见单 Load Miss）直接释放 MSHR，每次 Miss 稳定立省 **1 拍**（若进一步支持请求字所在 Beat 到达即提前唤醒 Load，即 Early Restart，可省 **1~3 拍**）；
  2. 当 MSHR 内聚集的都是已提交 Store Waiter 时，可在 `refillLast` 将该 MSHR 内所有有效写 Waiter 的掩码一次性组合折叠进 `completedLine` 写入 `dataArray`。

### M3.【高收益 · 中改动】拆分 `AxiMaster` 独立读写通道，实现脏行写回与新行预取并行
- **问题定位**：
  - [AxiXbar.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/bus/AxiXbar.scala#L62-L128) 与 AXI4 协议本身的读（AR/R）、写（AW/W/B）通道是完全独立的；
  - 但 [AxiMaster.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/mem/AxiMaster.scala#L27-L38) 用单个 `state` + `isWrite` 把读写串行化，且 [Mem.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/mem/Mem.scala#L194-L200) 在 `writeSelected` 时屏蔽所有读请求；同时 [DCache.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/mem/DCache.scala#L307) 规定 `!hasEvicting` 才能分配第二个 MSHR。
  - 结果：一旦发生脏行替换（Dirty Miss），必须先串行跑完 `1 拍握手 + 4 拍 W + B 响应`（约 6~8 拍），然后才能发出新 Cache Line 的 `AR` 读请求！
- **优化方案**：
  - `DCache` 在分配 Miss 当拍**已经把脏行完整快照进了 `mshrEvictData`**（[DCache.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/mem/DCache.scala#L478-L479)）！
  - 将 `AxiMaster` 拆分为独立的 `AxiReadMaster` 与 `AxiWriteMaster`（并将脏行快照抽成独立的 1~2 项 **Writeback Buffer**）：发生 Dirty Miss 时，脏行丢进 Writeback Buffer 走 AW/W/B 后台慢写，**同一拍 MSHR 直接走 AR/R 发起新行读回填**！每次脏行冲突 Miss 可直接砍掉 **~45% 的等待周期**，同时解除第 2 个 MSHR 的分配限制，连 ICache 取指也不会再被 DCache 脏写回卡住。

### M4.【中高收益 · 参数调优】提升 Cache 容量与行宽
- 当前 `DCache` 仅 **1 KB**（`sets=32, ways=2, lineBytes=16`），`ICache` 仅 **512 B**（`sets=64, ways=1, lineBytes=8`）。在进入 Linux boot 与综合面积允许范围内，将 `DCache` 提升至 **4 KB（`lineBytes=32, sets=64, ways=2` 或 `ways=4`）**、`ICache` 提升至 **2~4 KB（`ways=2, lineBytes=16/32`）**，对 `qsort`、`matrix-mul` 等工作集超过 1KB 的程序会有立竿见影的命中率跃升。

---

## 五、 超标量流水线整体优化点（前端交接、派发与窗口）

### P1.【极高收益 · 极低改动】解除 `Dispatch` 对普通控制流指令（CFI）的双路截断
- **问题定位**：查看 [Dispatch.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/dispatch/Dispatch.scala#L32-L83)：
  ```scala
  private def isDispatchBoundary(decode: DecodePacket): Bool =
    decode.valid && (decode.isRetireOnly || (decode.cfi =/= CfiType.none))
  ```
  当 Lane 0 是一条普通分支或跳转（`beq / bne / jal / jalr`）时，`isDispatchBoundary` 强制将 `laneAllowed(1)` 拉低！
  然而前端 [FetchQueue.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/frontend/FetchQueue.scala#L79-L102) 已经是解耦的平坦指令队列：
  - 若分支预测**不跳**，`insts(1)` 就是紧随其后的有效指令；
  - 若分支预测**跳转**（如循环末尾 `bne`），`FetchQueue` 已经把下一轮循环开头的目标指令紧挨着放在了 `insts(1)`！
  - 且后端 [RecoveryUnit.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/RecoveryUnit.scala#L44-L45) 早已支持基于 `RobAge` 的精确边界恢复（若 Lane 0 分支预测错误，`recover.robIdx = robIdx(0)` 会自动冲刷同拍派发的 `robIdx(1)`）。
  - 更糟的是，Lane 1 被截断后，[Backend.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/Backend.scala#L109-L195) 的 `slotIdx` 变成 `1`，导致**下一拍 `laneInRange(1)` 为假，又强制变成单发射**！也就是说，**每一次循环末尾的分支都会无故制造连续两拍的单发射气泡**！
- **优化方案**：将 `isDispatchBoundary` 简化为仅保留真正的架构串行指令 `decode.valid && decode.isRetireOnly`（CSR 写若需串行也可保留，但普通 `branch / jal / jalr` 完全无需截断！）。这是全核改动最小（仅 1 行代码 + 验证同包 CFI 恢复）、对循环密集型程序 IPC 提升最直接的优化点！

### P2.【中高收益 · 低改动】消除 `Backend.fetchReg` 的半包对齐气泡
- **问题定位**：[Backend.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/Backend.scala#L101-L195) 用单寄存器 `fetchReg` + `slotIdx` 接收 `FetchQueue` 的双指令包。一旦某一拍只消费了 Slot 0（例如 ROB/IQ/SQ 恰好只剩 1 个空位），下一拍 `slotIdx = 1` 只能孤零零派发剩余的 Slot 1，无法从 `FetchQueue` 补齐第 2 条指令。
- **优化方案**：`FetchQueue` 本身就是按 `readPtr + 1` 或 `+ 2` 推进的环形队列（[FetchQueue.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/frontend/FetchQueue.scala#L104-L109)）。将 `Backend` 入口改为容量为 4 项（支持每拍入 2、出 0/1/2）的小型指令滑动缓冲（Skid Ring Buffer），即可在任何单槽停顿后下一拍立即恢复满血双发射。

### P3.【高收益 · 低改动】适度放大 ROB 与 IssueQueue 乱序窗口
- **问题定位**：当前 `robEntries = 16`、`issueQueueEntries = 8`（[config.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/config.scala#L271-L274)）。在双发射 + 6 拍 Load 延迟下，ROB 只需 8 拍就会填满，单次约 12~15 拍的 DCache Miss 足以将 ROB 与 IQ 完全塞满（`106.qsort` 中 `backend blocked` 达 76.7 万拍），使处理器无法继续向前探查独立的后续 Load（损失 MLP）或整数指令。
- **优化方案**：将 `robEntries` 提升至 **32**、`issueQueueEntries` 提升至 **12 或 16**（注意评估下节 IQ 选择树的面积与时序）。

---

## 六、 电路综合时序（Fmax / STA 关键路径）预警与重构建议

> [!WARNING]
> 在使用 `make syn-sta`（Yosys + iEDA @ 500MHz Nangate45）评估频率时，做周期优化切忌盲目把多级组合逻辑叠进同一拍。以下是当前代码中最容易成为 **Setup Violation（WNS 负裕量）** 的 4 条硬件组合路径：

1. **[StoreQueue.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/lsu/StoreQueue.scala#L178-L216) 的 16 级串行字节转发链 + `order` 压缩网络**
   - **现状**：第 178~199 行通过 `for (position <- 0 until 16)` 按程序序从老到新遍历 `order(position)`，每一级都做间接索引 `addr(order(position))`、字地址比较，并用 16 层**串行级联 `Mux`** 逐级覆盖 `selectedData`；随后还要做移位、`extendLoad`、再广播到 `IssueQueue` 8 个表项的 16 个源操作数比较器！同时第 296~303 行的 `nextOrder` 对 16×16 矩阵做前缀 `PopCount` 比较。
   - **时序重构（零周期损失、大幅提频）**：对每个字节通道 `byte ∈ 0..3`，先并行算出 16 个 `position` 的布尔命中向量 `hitVec(position)`，然后**从最高位（最年轻位置）向最低位做一次反向 `PriorityEncoderOH`** 直接选出唯一最年轻命中位置，最后用单级 `Mux1H` 选出数据！这能把 **16 级串行数据 MUX 树压缩为 $\log_2(16)$ 级布尔优先树 + 1 级单热码选择**，逻辑级数立减一半以上。
2. **`LSU S3 -> Outbound Fallthrough -> Mem -> DCache` 跨四模块长组合链**
   - **现状**：S3 `tValid` 查完 `StoreQueue` 确认非 `fullForward` 后，同拍走 `bypassLoadCandidate` $\rightarrow$ [RecoverableDmemQueue.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/mem/RecoverableDmemQueue.scala#L62) `fallthroughValid` $\rightarrow$ `Mem` 地址范围判断 $\rightarrow$ `DCache` Tag 比较 + 128-bit 读选择/写合并。
   - **建议**：跑 `make syn-sta` 检查该路径 Slack；若卡在 `DCache` 端，可将 `RecoverableDmemQueue` 的 `fallthrough` 仅保留给 Load（Store Drain 不敏感可寄存），或在后续将 `DCache` 8KB 寄存器阵列（`Reg(Vec(32, Vec(2, UInt(128.W))))`）替换为同步 SRAM 宏时顺势切分为 **S1 Tag/Data 并行同步读 $\rightarrow$ S2 Way Hit 选择返回** 的标准两级流水 Cache。
3. **`IssueQueue` 8×8 年龄矩阵选择 $\rightarrow$ 0 周期 `ALU/BRU/CSR` $\rightarrow$ 写回唤醒闭环**
   - **现状**：`IssueQueue` 计算 `RobAge`、跑两路串行端口互斥的 `IssueSelect`（Port 0 结果决定 Port 1 的 `!usedByEarlierPort`，见 [IssueQueue.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/issue/IssueQueue.scala#L110-L117)）、`Mux1H` 读出大位宽 `IssuePacket`、直接穿过组合 `ALU/BRU/CSR` 再广播回 `IssueQueue`！
   - **建议**：
     - Port 0（`aluMulDiv`）与 Port 1（`aluBjuCsr`）对非 ALU 指令天生正交，对于双 ALU 选择，可用“最老 + 次老（Oldest-2）”并行查找替代串行级联的 `usedByEarlierPort`；
     - 保持 [IntExeUnit.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/exu/IntExeUnit.scala#L298) 中 `resolveReg` 打拍的决策（它有效隔离了 `IQ -> BRU -> RecoveryUnit -> 全核 recover` 的超长路径）；未来按 README 规划将 ALU 改为 1 拍流水 FU 时，记得同步在 IQ 加入**单周期指令投机唤醒（Issue 当拍广播 tag，EX 级结果直接 Bypass 到 FU 输入）**，否则背靠背整数依赖会从 1 拍退化为 2 拍。

---

## 七、 推荐优化实施路线图（按投入产出比排序）

| 优先级 | 编号 | 优化项 | 预期收益 | 改动复杂度 | 涉及核心文件 |
| :---: | :---: | :--- | :--- | :---: | :--- |
| **P0** | **P1** | 移除 `Dispatch` 对普通分支/跳转（`cfi != none`）的双发射截断 | 循环与控制流密集程序双发射率显著提升 | 极低（~5 行） | [Dispatch.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/dispatch/Dispatch.scala#L32-L34) |
| **P0** | **L1** | 扩充 `loadTxnEntries` 至 4（或扩 `slotWidth=3` 至 8 项） | 消除 `LoadTxn full stall`，激活 DCache 2-MSHR 与 Hit-Under-Miss | 极低 | [config.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/config.scala#L275)、[CoreBundle.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/bundle/CoreBundle.scala#L53) |
| **P0** | **L2** | 移除 `Core.bufferedDmemResp` 对 DCache 路径的 +1 拍寄存（移入 `AxiDataAccess`） | **所有 L1 Load 命中、MSHR 返回、Store 排空立省 1 拍** | 低 | [Core.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/Core.scala#L213)、[AxiDataAccess.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/mem/AxiDataAccess.scala#L74-L86) |
| **P0** | **L4** | 消除 Store 完成写回对 `LoadTxnQueue.allowComplete` 的端口抢占 | 消除读写混合循环中 Load 唤醒的随机 +1 拍抖动 | 低 | [LSU.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/lsu/LSU.scala#L844)、[ROB.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/ROB.scala#L53) |
| **P1** | **M1** | **PTW 页表读取走 `DCache`（Cacheable PTW），移除 `cleanInvalidate` 锁** | **Sv32 4KB 页表负载（如 `strided-4k`/`random-4k`）大幅提速** | 中 | [MmuBundle.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/mmu/MmuBundle.scala#L59)、[Mem.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/mem/Mem.scala#L82-L126) |
| **P1** | **S1** | 放宽 `IssueQueue` 的 `loadOrderBlocked`（预留槽位即可提前翻译），进阶拆分 STA/STD | 大幅削减 `qsort` 等程序中 14%+ 的 `older store` 阻塞 | 低 $\rightarrow$ 中 | [IssueQueue.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/issue/IssueQueue.scala#L76-L82)、[StoreQueue.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/lsu/StoreQueue.scala#L19-L27) |
| **P1** | **L3** | LSU `TranslationQueue` 空队列 S0$\rightarrow$S2 直通查找 | L1 Load-to-Use 再减 1 拍（配合 L2 从 **6 拍压至 4 拍**） | 中 | [LSU.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/lsu/LSU.scala#L277-L337)、[TranslationQueue.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/lsu/TranslationQueue.scala#L139-L145) |
| **P1** | **Fmax** | 重构 `StoreQueue` 16 级串行转发 MUX 为反向优先编码 + `Mux1H` | 缩短 LSU S3 到 IQ 唤醒的综合关键路径，提升最高主频 | 低 | [StoreQueue.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/lsu/StoreQueue.scala#L178-L210) |
| **P2** | **M2/M3** | `DCache` 回填尾拍直通 + 拆分 `AxiMaster` 读写通道并行脏写回与预取 | 脏行冲突 Miss 延迟减半，单次 Miss 省 1~8 拍 | 中 | [DCache.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/mem/DCache.scala#L307-L560)、[AxiMaster.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/mem/AxiMaster.scala#L27-L38) |
| **P2** | **S2** | `StoreDrainEngine` 空载直通 + 同行写合并（及全行写免读回填） | 消除 `store-4k` / `memset` 中近半数的 `StoreQueue` 满停顿 | 中 | [StoreDrainEngine.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/lsu/StoreDrainEngine.scala#L75-L100)、[DCache.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/mem/DCache.scala#L467-L560) |
| **P2** | **P2/P3** | `Backend` 入口滑动缓冲消除 `slotIdx=1` 半包气泡 + 扩大 ROB(32)/IQ(16) | 提高前端供指利用率与 Cache Miss 下的乱序前瞻能力 | 低 $\rightarrow$ 中 | [Backend.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/core/backend/Backend.scala#L101-L195)、[config.scala](file:///home/cinder/Code/project/ysyx-workbench/dissue/playground/src/config.scala#L271-L274) |
