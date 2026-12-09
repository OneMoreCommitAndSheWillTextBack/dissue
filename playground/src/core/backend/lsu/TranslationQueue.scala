package top.core.backend.lsu

import chisel3._
import chisel3.util.{Decoupled, OHToUInt, PopCount, PriorityEncoderOH}
import top.config.BackendConfig
import top.core.backend.bundle.IssuePacket
import top.core.backend.csr.PrivMode
import top.core.bundle.RobAge
import top.core.mmu.MmuAccessType

/** One accepted LSU memory operation, after AGU and CSR snapshot. */
class TranslationRequest(cfg: BackendConfig = BackendConfig()) extends Bundle {
  val packet        = new IssuePacket(cfg)
  val vaddr         = UInt(cfg.addrWidth.W)
  val access        = UInt(MmuAccessType.width.W)
  val priv          = UInt(PrivMode.width.W)
  val mstatus       = UInt(cfg.dataWidth.W)
  val satp          = UInt(cfg.dataWidth.W)
  val translationId = UInt(cfg.translationIdWidth.W)
}

class TranslationQueueIO(cfg: BackendConfig = BackendConfig()) extends Bundle {
  val enq       = Flipped(Decoupled(new TranslationRequest(cfg)))
  val head      = Output(new TranslationRequest(cfg))
  val headValid = Output(Bool())
  val pop       = Input(Bool())
  val flush     = Input(Bool())
  val recover   = Input(new top.core.bundle.RobRecovery(cfg.robIdxWidth))
  val robHead   = Input(UInt(cfg.robIdxWidth.W))
  val occupancy = Output(UInt(cfg.translationQueueCountWidth.W))
  val full      = Output(Bool())
  val empty     = Output(Bool())
}

/** Arrival-ordered LSU translation queue with per-entry recovery.
  *
  * The queue is the S1 pipeline stage. S0 enqueues in issue order; S2 captures the oldest live entry and pops it.
  * Recovery clears younger valid bits without moving wide payloads, and the head selector skips any holes. The first
  * enqueue into an empty queue realigns head with tail so subsequent arrivals retain FIFO order.
  */
class TranslationQueue(cfg: BackendConfig = BackendConfig()) extends Module {
  private val entryCount = cfg.translationQueueEntries
  private val idxWidth   = cfg.translationQueueIdxWidth
  private val countWidth = cfg.translationQueueCountWidth

  val io = IO(new TranslationQueueIO(cfg))

  private val entries = Reg(Vec(entryCount, new TranslationRequest(cfg)))
  private val valid   = RegInit(VecInit(Seq.fill(entryCount)(false.B)))
  private val head    = RegInit(0.U(idxWidth.W))
  private val tail    = RegInit(0.U(idxWidth.W))
  private val count   = RegInit(0.U(countWidth.W))

  private def idxPlus(base: UInt, offset: UInt): UInt = {
    val width = math.max(base.getWidth, offset.getWidth) + 1
    val sum   = base.pad(width) + offset.pad(width)
    Mux(sum >= entryCount.U, sum - entryCount.U, sum)(idxWidth - 1, 0)
  }

  private def logicalIdx(offset: UInt): UInt = idxPlus(head, offset)

  private val empty       = count === 0.U
  private val full        = count === entryCount.U
  private val recoverFire = io.recover.valid && !io.flush

  private val recoveryAge = RobAge.fromHead(io.recover.robIdx, io.robHead, cfg.robEntries, cfg.robIdxWidth)
  private val kill        = Wire(Vec(entryCount, Bool()))
  for (k <- 0 until entryCount) {
    val entryAge = RobAge.fromHead(entries(k).packet.robIdx, io.robHead, cfg.robEntries, cfg.robIdxWidth)
    kill(k) := valid(k) && entryAge > recoveryAge
  }
  private val keep = VecInit((0 until entryCount).map(k => valid(k) && !kill(k)))
  private val recoverCount = PopCount(keep)

  private val headOH    = PriorityEncoderOH(VecInit((0 until entryCount).map { offset =>
    valid(logicalIdx(offset.U(countWidth.W)))
  }).asUInt)
  private val headValid = headOH.orR
  private val headIdx   = logicalIdx(OHToUInt(headOH))
  private val popFire   = io.pop && headValid && !io.flush && !recoverFire
  private val enqFire   = io.enq.fire && !recoverFire

  private val lastKeepOH     = PriorityEncoderOH(VecInit((0 until entryCount).reverse.map { offset =>
    keep(logicalIdx(offset.U(countWidth.W)))
  }).asUInt)
  private val lastKeepOffset = (entryCount - 1).U(idxWidth.W) - OHToUInt(lastKeepOH)
  private val recoverTail    = Mux(keep.asUInt.orR, idxPlus(head, lastKeepOffset + 1.U), tail)

  // Do not make enqueue readiness depend on the S3 pop: that creates a
  // combinational path from s3CanComplete through tq.enq.ready back into
  // s3CanComplete via the S0 misaligned writeback. A full queue takes one
  // bubble after a pop instead.
  io.enq.ready := !io.flush && !recoverFire && !full
  io.full      := full
  io.empty     := empty
  io.occupancy := count

  private val nextHead  = Mux(
    popFire,
    idxPlus(headIdx, 1.U),
    Mux(enqFire && empty, tail, head)
  )
  private val nextTail  = Mux(
    recoverFire,
    recoverTail,
    Mux(enqFire, idxPlus(tail, 1.U), tail)
  )
  private val nextCount = Mux(recoverFire, recoverCount, count - popFire + enqFire)

  when(io.flush) {
    head  := 0.U
    tail  := 0.U
    count := 0.U
    for (k <- 0 until entryCount) {
      valid(k) := false.B
    }
  }.otherwise {
    when(recoverFire) {
      for (k <- 0 until entryCount) {
        when(kill(k)) {
          valid(k) := false.B
        }
      }
    }.otherwise {
      when(popFire) {
        valid(headIdx) := false.B
      }
      when(enqFire) {
        entries(tail) := io.enq.bits
        valid(tail)   := true.B
      }
    }

    head  := nextHead
    tail  := nextTail
    count := nextCount
  }

  // The queue entry is consumed when S2 captures it. Do not expose a post-pop
  // lookahead here: S2's request in the capture cycle must refer to the same
  // entry that `pop` removes, and a pop-dependent head would close a
  // combinational loop through mmu.req.valid/fire. A request blocked by the MMU
  // leaves the head in place and is retried next cycle.
  io.head      := entries(headIdx)
  io.headValid := headValid
}
