package Config
import chisel3._
import chisel3.util._

object CPUConfig {
  // Keep modulo-16 arithmetic on an explicit four-bit net before indexing the
  // 16-entry instruction/issue buffers. Otherwise Verilator 5.020 can widen an
  // inlined index sum.
  def ringIndex(ptr: UInt, step: UInt): UInt = {
    val index = Wire(UInt(4.W))
    index := ptr + step
    dontTouch(index)
    index
  }

  val issueWidth: Int = 4
  val loadConcurrency: Int = 4
  require(loadConcurrency >= 1)
  val storeBufferWidth: Int = 4
  require(storeBufferWidth >= 1)
  val ROBWidth: Int = 32
  require(ROBWidth >= 2 && isPow2(ROBWidth))
  val robIndexBits: Int = log2Ceil(ROBWidth)

  // ROB indexing is independent from ringIndex: the instruction/issue buffers
  // remain 16 entries while the reorder buffer can be resized independently.
  def robIndex(ptr: UInt, step: UInt): UInt = {
    val index = Wire(UInt(robIndexBits.W))
    index := ptr + step
    dontTouch(index)
    index
  }

  val RSWidth: Int = 16
  val ALU_NUM: Int = 4
  val issuerBufferWidth: Int = 16

  //for Predictor
  val PBIT: Int = 8
  val PSIZE: Int = (1<<PBIT)
  val HISTORY_MASK: Int = (1<<PBIT)-1
  val KBIT: Int = 4
  val KSIZE: Int = (1<<(PBIT+KBIT))
  val BTB_SETS: Int = 64
  require(BTB_SETS >= 2 && isPow2(BTB_SETS))

  //for Cache
  val setSIZE: Int = 256
  val setBIT: Int = 8
  val lineNum: Int = 4
}
