package top.core.mem

import chisel3.simulator.EphemeralSimulator._
import top.config.{DCacheConfig, MemConfig}

object DCacheHitTurnoverSpec {
  private val cacheCfg = DCacheConfig(
    lineBytes = 8,
    sets = 2,
    ways = 2,
    mshrEntries = 2,
    waitersPerMshr = 2
  )
  private val memCfg   = MemConfig(dcache = cacheCfg)

  def main(args: Array[String]): Unit = {
    simulate(new DCache(cacheCfg, memCfg, robEntries = 8)) { dut =>
      def driveRequest(
        valid: Boolean,
        addr:  BigInt = 0,
        txnId: Int = 0,
        write: Boolean = false,
        wdata: BigInt = 0
      ): Unit = {
        dut.io.req.valid.poke(valid)
        dut.io.req.bits.request.addr.poke(addr)
        dut.io.req.bits.request.write.poke(write)
        dut.io.req.bits.request.size.poke(2)
        dut.io.req.bits.request.unsigned.poke(true)
        dut.io.req.bits.request.wdata.poke(wdata)
        dut.io.req.bits.request.wmask.poke(0xf)
        dut.io.req.bits.request.txnId.poke(txnId)
        dut.io.req.bits.request.cacheable.poke(true)
        dut.io.req.bits.request.kind.poke(0)
        dut.io.req.bits.owner.squashable.poke(false)
        dut.io.req.bits.owner.robIdx.poke(0)
      }

      def driveReadBeat(valid: Boolean, data: BigInt = 0, last: Boolean = false): Unit = {
        dut.io.axiReadResp.valid.poke(valid)
        dut.io.axiReadResp.bits.data.poke(data)
        dut.io.axiReadResp.bits.id.poke(2)
        dut.io.axiReadResp.bits.resp.poke(0)
        dut.io.axiReadResp.bits.last.poke(last)
      }

      def launchRefill(): Unit = {
        dut.io.axiReadReq.valid.expect(true)
        dut.clock.step()
      }

      def finishRefill(low: BigInt, high: BigInt): Unit = {
        driveReadBeat(valid = true, data = low, last = false)
        dut.clock.step()
        driveReadBeat(valid = true, data = high, last = true)
        dut.clock.step()
        driveReadBeat(valid = false)
      }

      driveRequest(valid = false)
      driveReadBeat(valid = false)
      dut.io.resp.ready.poke(true)
      dut.io.flush.poke(false)
      dut.io.recover.valid.poke(false)
      dut.io.recover.robIdx.poke(0)
      dut.io.robHead.poke(0)
      dut.io.cleanInvalidate.valid.poke(false)
      dut.io.cleanInvalidate.bits.poke(0)
      dut.io.cleanAll.valid.poke(false)
      dut.io.cleanAll.bits.poke(false)
      dut.io.axiReadReq.ready.poke(true)
      dut.io.axiWriteReq.ready.poke(true)
      dut.io.axiWriteResp.valid.poke(false)
      dut.io.axiWriteResp.bits.id.poke(0)
      dut.io.axiWriteResp.bits.resp.poke(0)
      dut.reset.poke(true)
      dut.clock.step(2)
      dut.reset.poke(false)

      driveRequest(valid = true, addr = 0x1000, txnId = 0)
      dut.io.req.ready.expect(true)
      dut.clock.step()
      driveRequest(valid = false)
      launchRefill()
      finishRefill(0x11111111, 0x22222222)
      dut.io.resp.valid.expect(true)
      dut.io.resp.bits.txnId.expect(0)
      dut.clock.step()

      driveRequest(valid = true, addr = 0x1000, txnId = 1)
      dut.io.req.ready.expect(true)
      dut.clock.step()

      driveRequest(valid = true, addr = 0x1004, txnId = 2)
      dut.io.req.ready.expect(true)
      dut.io.resp.valid.expect(true)
      dut.io.resp.bits.txnId.expect(1)
      dut.io.resp.bits.data.expect(0x11111111)
      dut.clock.step()

      driveRequest(valid = true, addr = 0x1000, txnId = 3)
      dut.io.req.ready.expect(true)
      dut.io.resp.valid.expect(true)
      dut.io.resp.bits.txnId.expect(2)
      dut.io.resp.bits.data.expect(0x22222222)
      dut.clock.step()

      driveRequest(valid = false)
      dut.io.resp.valid.expect(true)
      dut.io.resp.bits.txnId.expect(3)
      dut.io.resp.bits.data.expect(0x11111111)
      dut.clock.step()
      dut.io.resp.valid.expect(false)

      driveRequest(valid = true, addr = 0x1004, txnId = 4)
      dut.io.req.ready.expect(true)
      dut.clock.step()
      driveRequest(valid = true, addr = 0x1000, txnId = 5)
      dut.io.resp.ready.poke(false)
      dut.io.resp.valid.expect(true)
      dut.io.resp.bits.txnId.expect(4)
      dut.io.req.ready.expect(false)
      dut.clock.step(2)
      dut.io.resp.valid.expect(true)
      dut.io.resp.bits.txnId.expect(4)
      dut.io.resp.bits.data.expect(0x22222222)
      dut.io.req.ready.expect(false)
      dut.io.resp.ready.poke(true)
      dut.io.req.ready.expect(true)
      dut.clock.step()
      driveRequest(valid = false)
      dut.io.resp.valid.expect(true)
      dut.io.resp.bits.txnId.expect(5)
      dut.clock.step()

      driveRequest(valid = true, addr = 0x2000, txnId = 4, write = true, wdata = 0xdeadbeefL)
      dut.io.req.ready.expect(true)
      dut.clock.step()
      driveRequest(valid = false)
      launchRefill()
      finishRefill(0x33333333, 0x44444444)
      driveRequest(valid = true, addr = 0x2000, txnId = 6)
      dut.io.resp.valid.expect(true)
      dut.io.resp.bits.txnId.expect(4)
      dut.io.req.ready.expect(false)
      dut.clock.step()
      dut.io.req.ready.expect(true)
      dut.clock.step()
      driveRequest(valid = false)
      dut.io.resp.valid.expect(true)
      dut.io.resp.bits.txnId.expect(6)
      dut.io.resp.bits.data.expect(0xdeadbeefL)
      dut.clock.step()
    }

    println("DCacheHitTurnoverSpec: PASS")
  }
}
