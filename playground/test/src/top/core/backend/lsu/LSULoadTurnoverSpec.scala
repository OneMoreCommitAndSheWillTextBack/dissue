package top.core.backend.lsu

import chisel3.simulator.EphemeralSimulator._
import top.config.BackendConfig
import top.core.backend.csr.PrivMode
import top.core.backend.decoder.{LsuOp, MemSize}

object LSULoadTurnoverSpec {
  private val cfg = BackendConfig(
    robEntries = 8,
    issueQueueEntries = 2,
    loadTxnEntries = 4,
    storeQueueEntries = 4,
    storeTxnEntries = 2,
    dmemQueueEntries = 4,
    recoveryCancelPorts = 1
  )

  private def initialize(dut: LSU): Unit = {
    dut.io.in.valid.poke(false)
    dut.io.in.bits.robIdx.poke(0)
    dut.io.in.bits.sqIdx.poke(0)
    dut.io.in.bits.imm.poke(0)
    dut.io.in.bits.src1.data.poke(0)
    dut.io.in.bits.src2.data.poke(0)
    dut.io.in.bits.fuOp.poke(0)
    dut.io.in.bits.isAmo.poke(false)
    dut.io.in.bits.memSize.poke(MemSize.word)
    dut.io.in.bits.memUnsigned.poke(true)
    for (lane   <- dut.io.storeAlloc.indices) {
      dut.io.storeAlloc(lane).valid.poke(false)
      dut.io.storeAlloc(lane).robIdx.poke(0)
    }
    for (lane   <- dut.io.storeCommit.indices) {
      dut.io.storeCommit(lane).valid.poke(false)
      dut.io.storeCommit(lane).sqIdx.poke(0)
      dut.io.storeCommit(lane).robIdx.poke(0)
    }
    dut.io.serializedStore.valid.poke(false)
    dut.io.serializedStore.bits.sqIdx.poke(0)
    dut.io.serializedStore.bits.robIdx.poke(0)
    dut.io.dmemReq.ready.poke(true)
    dut.io.dmemResp.valid.poke(false)
    dut.io.dmemResp.bits.data.poke(0)
    dut.io.dmemResp.bits.fault.poke(false)
    dut.io.dmemResp.bits.txnId.poke(0)
    for (cancel <- dut.io.dmemCancel) {
      cancel.valid.poke(false)
      cancel.bits.poke(0)
    }
    dut.io.flush.poke(false)
    dut.io.recover.valid.poke(false)
    dut.io.recover.robIdx.poke(0)
    dut.io.robHead.poke(0)
    dut.io.csrStatus.priv.mode.poke(PrivMode.M)
    dut.io.csrStatus.mstatus.poke(0)
    dut.io.csrStatus.satp.poke(0)
    dut.io.sfence.valid.poke(false)
    dut.io.sfence.bits.useVaddr.poke(false)
    dut.io.sfence.bits.useAsid.poke(false)
    dut.io.sfence.bits.vaddr.poke(0)
  }

  private def reset(dut: LSU): Unit = {
    initialize(dut)
    dut.reset.poke(true)
    dut.clock.step(2)
    dut.reset.poke(false)
  }

  private def issueLoad(dut: LSU, robIdx: Int, addr: BigInt): Unit = {
    dut.io.in.bits.robIdx.poke(robIdx)
    dut.io.in.bits.src1.data.poke(addr)
    dut.io.in.bits.fuOp.poke(LsuOp.load.litValue)
    dut.io.in.valid.poke(true)
    dut.io.in.ready.expect(true)
    dut.clock.step()
    dut.io.in.valid.poke(false)
  }

  private def waitUntil(dut: LSU, maxSteps: Int = 16)(cond: => Boolean): Unit = {
    var steps = 0
    while (!cond && steps < maxSteps) {
      dut.clock.step()
      steps += 1
    }
    require(cond, s"condition not met after $maxSteps cycles")
  }

  private def expectLoad(dut: LSU, addr: BigInt, txnId: Int): Unit = {
    dut.io.dmemReq.valid.expect(true)
    dut.io.dmemReq.bits.request.write.expect(false)
    dut.io.dmemReq.bits.request.addr.expect(addr)
    dut.io.dmemReq.bits.request.txnId.expect(txnId)
  }

  def main(args: Array[String]): Unit = {
    simulate(new LSU(cfg)) { dut =>
      reset(dut)

      issueLoad(dut, robIdx = 0, addr = 0x1000)
      issueLoad(dut, robIdx = 1, addr = 0x1004)
      issueLoad(dut, robIdx = 2, addr = 0x1008)

      waitUntil(dut)(dut.io.dmemReq.valid.peek().litToBoolean)
      expectLoad(dut, addr = 0x1000, txnId = 0)
      dut.clock.step()
      expectLoad(dut, addr = 0x1004, txnId = 1)
      dut.clock.step()
      expectLoad(dut, addr = 0x1008, txnId = 2)
      dut.clock.step()
      dut.io.dmemReq.valid.expect(false)
      dut.io.loadTxnOccupancy.expect(3)

      for (txn <- 0 until 3) {
        dut.io.dmemResp.valid.poke(true)
        dut.io.dmemResp.bits.txnId.poke(txn)
        dut.io.dmemResp.bits.data.poke(0x100 + txn)
        dut.io.dmemResp.ready.expect(true)
        dut.io.writeback.valid.expect(true)
        dut.io.writeback.bits.robIdx.expect(txn)
        dut.io.writeback.bits.result.expect(0x100 + txn)
        dut.clock.step()
      }
      dut.io.dmemResp.valid.poke(false)
      dut.io.loadTxnOccupancy.expect(0)

      issueLoad(dut, robIdx = 3, addr = 0x2000)
      waitUntil(dut)(dut.io.dmemReq.valid.peek().litToBoolean)
      dut.io.dmemReq.ready.poke(false)
      expectLoad(dut, addr = 0x2000, txnId = 0)
      dut.clock.step(2)
      expectLoad(dut, addr = 0x2000, txnId = 0)
      dut.io.recover.valid.poke(true)
      dut.io.recover.robIdx.poke(0)
      dut.clock.step()
      dut.io.recover.valid.poke(false)
      dut.io.dmemReq.ready.poke(true)
      dut.io.loadTxnOccupancy.expect(0)
      dut.io.dmemReq.valid.expect(false)

      issueLoad(dut, robIdx = 4, addr = 0x3000)
      waitUntil(dut)(dut.io.dmemReq.valid.peek().litToBoolean)
      dut.io.dmemReq.ready.poke(false)
      dut.io.flush.poke(true)
      dut.clock.step()
      dut.io.flush.poke(false)
      dut.io.dmemReq.ready.poke(true)
      dut.io.loadTxnOccupancy.expect(0)
      dut.io.dmemReq.valid.expect(false)
    }

    simulate(new LSU(cfg.copy(dmemQueueEntries = 1))) { dut =>
      reset(dut)
      dut.io.dmemReq.ready.poke(false)
      issueLoad(dut, robIdx = 5, addr = 0x3800)
      dut.clock.step(3)
      expectLoad(dut, addr = 0x3800, txnId = 0)
      dut.io.loadTxnOccupancy.expect(1)
      dut.clock.step(2)
      expectLoad(dut, addr = 0x3800, txnId = 0)
      dut.io.recover.valid.poke(true)
      dut.io.recover.robIdx.poke(0)
      dut.clock.step()
      dut.io.recover.valid.poke(false)
      dut.io.loadTxnOccupancy.expect(0)
      dut.io.dmemReq.valid.expect(false)

      issueLoad(dut, robIdx = 1, addr = 0x4000)
      issueLoad(dut, robIdx = 2, addr = 0x4004)
      waitUntil(dut)(dut.io.dmemReq.valid.peek().litToBoolean)
      expectLoad(dut, addr = 0x4000, txnId = 0)
      dut.clock.step(4)
      expectLoad(dut, addr = 0x4000, txnId = 0)
      dut.io.loadTxnOccupancy.expect(2)
      dut.io.dmemReq.ready.poke(true)
      dut.clock.step()
      waitUntil(dut)(dut.io.dmemReq.valid.peek().litToBoolean)
      expectLoad(dut, addr = 0x4004, txnId = 1)
    }

    println("LSULoadTurnoverSpec: PASS")
  }
}
