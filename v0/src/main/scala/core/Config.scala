package Config
import chisel3._
import chisel3.util._

object CPUConfig {
  // Use the pointer width for wraparound before indexing a packed Vec.
  def ringIndex(ptr: UInt, step: UInt): UInt = {
    val index = Wire(UInt(ptr.getWidth.W))
    index := ptr + step
    dontTouch(index)
    index
  }

  val issueWidth: Int = 4
  require(issueWidth >= 1 && isPow2(issueWidth),
    "issueWidth must be a positive power of two")
  val issueWidthBits = log2Ceil(issueWidth)
  val fetchWordBits = math.max(1, issueWidthBits)
  val iCacheOffsetBits = log2Ceil(issueWidth * 4)
  // Each issue lane may track one outstanding load and one buffered store.
  val loadConcurrency: Int = issueWidth
  require(loadConcurrency >= 1)
  val storeBufferWidth: Int = issueWidth
  require(storeBufferWidth >= 1)
  // Keep four full issue packets in flight to absorb dependencies, cache
  // misses, and branch recovery without immediately stopping fetch.
  val ROBWidth: Int = 4 * issueWidth
  val RSWidth: Int = math.max(4, issueWidth)
  // Each issue lane has one integer pipe. Multiplication and division are
  // deliberately absent from this scaling: CPU instantiates one shared unit
  // of each for every issue width.
  val ALU_NUM: Int = issueWidth
  val issuerBufferWidth: Int = math.max(16, 2 * issueWidth)

  require(isPow2(ROBWidth) && ROBWidth > issueWidth)
  require(isPow2(issuerBufferWidth) && issuerBufferWidth > issueWidth)
  require(isPow2(RSWidth) && RSWidth >= issueWidth)
  require(isPow2(ALU_NUM) && ALU_NUM >= 1)
  val robBits = log2Ceil(ROBWidth)
  val issuePtrBits = log2Ceil(issuerBufferWidth)
  val rsBits = log2Ceil(RSWidth)
  val aluBits = math.max(1, log2Ceil(ALU_NUM))

  // Live tags form one contiguous range, even across redirect and wrap.
  // The signed difference is unambiguous within half the tag space.
  val tagBits = math.max(6, log2Ceil(ROBWidth) + 1)
  val prodBits = tagBits + 1 // nonnegative tag or -1 for a ready operand
  require(ROBWidth <= (1 << (tagBits - 1)))
  def older(a: UInt, b: UInt): Bool = (a - b)(tagBits - 1)

  //for Predictor
  val PBIT: Int = 7
  val PSIZE: Int = (1<<PBIT)
  val HISTORY_MASK: Int = (1<<PBIT)-1
  val KBIT: Int = 3
  val KSIZE: Int = (1<<(PBIT+KBIT))
  val BTB_SETS: Int = 32
  require(BTB_SETS >= 2 && isPow2(BTB_SETS))

  //for Cache
  val iCacheSets: Int = 64
  val dCacheSets: Int = 256
  require(isPow2(iCacheSets) && isPow2(dCacheSets))
  val lineNum: Int = 4
}
