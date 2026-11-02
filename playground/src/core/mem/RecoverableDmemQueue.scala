package top.core.mem

import chisel3._
import chisel3.util.{Decoupled, Mux1H, PopCount, Valid}
import top.core.bundle.{DataMemTxn, OwnedDataMemReq, RobAge, RobRecovery}

/** Small FIFO that can discard requests belonging to a recovered speculative path.
  *
  * A recovery pauses both sides for one cycle, then compacts retained requests. Committed stores use an owner with
  * `squashable = false` and therefore remain ordered with the older requests that precede them.
  */
class RecoverableDmemQueue(
  addrWidth:   Int,
  dataWidth:   Int,
  robIdxWidth: Int,
  robEntries:  Int,
  depth:       Int)
    extends Module {
  require(depth > 0, "RecoverableDmemQueue depth must be positive")

  private val countWidth    = math.max(chisel3.util.log2Ceil(depth + 1), 1)
  private val entryIdxWidth = math.max(chisel3.util.log2Ceil(depth), 1)

  val io = IO(new Bundle {
    val enq = Flipped(Decoupled(new OwnedDataMemReq(addrWidth, dataWidth, robIdxWidth)))
    val deq = Decoupled(new OwnedDataMemReq(addrWidth, dataWidth, robIdxWidth))

    val flush   = Input(Bool())
    val recover = Input(new RobRecovery(robIdxWidth))
    val robHead = Input(UInt(robIdxWidth.W))
    val cancel  = Output(Vec(depth, Valid(UInt(DataMemTxn.width.W))))
    val empty   = Output(Bool())
  })

  private val entries    = Reg(Vec(depth, new OwnedDataMemReq(addrWidth, dataWidth, robIdxWidth)))
  private val count      = RegInit(0.U(countWidth.W))
  private val squash     = io.flush || io.recover.valid
  private val headLocked = RegInit(false.B)

  private val storedValid = count =/= 0.U
  private val revokeHead  = squash && storedValid && discard(entries(0))

  // A retained stalled head stays stable across recovery. A discarded speculative head is explicitly revoked instead;
  // its transaction owner observes the matching cancel below, and no lower-memory state exists before deq.fire.
  private val storedDeqValid = storedValid && (!squash || (headLocked && !revokeHead))
  // Do not let global flush influence ready: retirement may need to enqueue an older committed store in the same cycle
  // that produces the flush. Recovery itself already blocks all backend producers.
  io.enq.ready := count < depth.U && !io.recover.valid

  private def discard(entry: OwnedDataMemReq): Bool =
    entry.owner.squashable && (io.flush ||
      (io.recover.valid && RobAge.isYounger(
        entry.owner.robIdx,
        io.recover.robIdx,
        io.robHead,
        robEntries,
        robIdxWidth
      )))

  // Core registers every response before it can influence a new request, so the fall-through path cannot close an AXI
  // response -> request -> response loop.
  private val fallthroughValid = !storedValid && io.enq.fire && !discard(io.enq.bits)
  io.deq.valid := storedDeqValid || fallthroughValid
  io.deq.bits  := Mux(fallthroughValid, io.enq.bits, entries(0))
  io.empty     := !storedValid && !fallthroughValid

  private val storedDeqFire   = storedDeqValid && io.deq.ready
  private val fallthroughFire = fallthroughValid && io.deq.ready
  private val enqueueStored   = io.enq.fire && !fallthroughFire

  private val keep = Wire(Vec(depth, Bool()))
  for (index <- 0 until depth) {
    val dequeuedHead = if (index == 0) storedDeqFire else false.B
    keep(index)            := index.U < count && !discard(entries(index)) && !dequeuedHead
    io.cancel(index).valid := squash && index.U < count && discard(entries(index))
    io.cancel(index).bits  := entries(index).request.txnId
  }

  private val compacted = Wire(Vec(depth, new OwnedDataMemReq(addrWidth, dataWidth, robIdxWidth)))
  for (destination <- 0 until depth) {
    val sourceOH = Wire(Vec(depth, Bool()))
    for (source <- 0 until depth) {
      sourceOH(source) := keep(source) && PopCount(keep.take(source)) === destination.U
    }
    compacted(destination) := Mux1H(sourceOH, entries)
  }

  private val squashNext = Wire(Vec(depth, new OwnedDataMemReq(addrWidth, dataWidth, robIdxWidth)))
  for (index <- 0 until depth) {
    squashNext(index) := compacted(index)
  }
  private val retainedCount = PopCount(keep)
  private val squashEnqueue      = enqueueStored && !discard(io.enq.bits)
  private val squashEnqueueIndex = Wire(UInt(entryIdxWidth.W))
  squashEnqueueIndex := retainedCount(entryIdxWidth - 1, 0)
  when(squashEnqueue) {
    squashNext(squashEnqueueIndex) := io.enq.bits
  }

  private val afterDequeue = Wire(Vec(depth, new OwnedDataMemReq(addrWidth, dataWidth, robIdxWidth)))
  for (index <- 0 until depth) {
    afterDequeue(index) := (if (index == depth - 1) 0.U.asTypeOf(entries(index)) else entries(index + 1))
  }

  private val normalNext = Wire(Vec(depth, new OwnedDataMemReq(addrWidth, dataWidth, robIdxWidth)))
  for (index <- 0 until depth) {
    normalNext(index) := Mux(storedDeqFire, afterDequeue(index), entries(index))
  }
  private val enqueueIndex = Wire(UInt(entryIdxWidth.W))
  private val enqueuePosition = Mux(storedDeqFire, count - 1.U, count)
  enqueueIndex := enqueuePosition(entryIdxWidth - 1, 0)
  when(enqueueStored) {
    normalNext(enqueueIndex) := io.enq.bits
  }

  when(squash) {
    entries := squashNext
    count   := retainedCount + squashEnqueue
  }.otherwise {
    entries := normalNext
    when(enqueueStored && !storedDeqFire) {
      count := count + 1.U
    }.elsewhen(storedDeqFire && !enqueueStored) {
      count := count - 1.U
    }
  }

  when(io.deq.fire || revokeHead) {
    headLocked := false.B
  }.elsewhen(io.deq.valid && !io.deq.ready) {
    headLocked := true.B
  }
}
