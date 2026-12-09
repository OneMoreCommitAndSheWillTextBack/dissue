package top.core.backend.issue

import chisel3._
import top.core.backend.bundle.IssueControl
import top.config.BackendConfig

class IssueSelect(cfg: BackendConfig = BackendConfig()) extends Module {
  val io = IO(new IssueControl(cfg))

  for (i <- 0 until cfg.issueQueueEntries) {
    val hasOlder = (0 until cfg.issueQueueEntries).map { j =>
      val olderAge = io.age(j) < io.age(i)
      val tieBreak = if (j < i) io.age(j) === io.age(i) else false.B
      io.request(j) && (olderAge || tieBreak)
    }.reduce(_ || _)

    io.grantOH(i) := io.request(i) && !hasOlder
  }
}
