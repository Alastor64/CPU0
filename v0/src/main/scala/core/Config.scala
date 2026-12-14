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
  // 取指块固定按 issueWidth 个字对齐。只有 2 的幂次才能让低位截断
  // 等价于对块大小取模，从而使跨块取指和 bank 轮转保持简单且无除法器。
  require(issueWidth >= 1 && isPow2(issueWidth),
    "issueWidth must be a positive power of two")
  val issueWidthBits: Int = log2Ceil(issueWidth)
  // issueWidth = 1 时没有需要保存的块内字偏移，但仍保留 1 bit 以生成合法端口。
  val fetchWordBits: Int = math.max(1, issueWidthBits)
  // 每个 bank 保存取指块中的一个字；行长随取指宽度等比例增长。
  val iCacheOffsetBits: Int = log2Ceil(issueWidth * 4)
  val loadConcurrency: Int = 4
  require(loadConcurrency >= 1)
  val storeBufferWidth: Int = 4
  require(storeBufferWidth >= 1)
  // 保留原 4 发射机器的后端规模下限；更宽发射时自动扩展窗口与保留站。
  val ROBWidth: Int = math.max(16, 2 * issueWidth)
  val RSWidth: Int = math.max(4, issueWidth)
  val ALU_NUM: Int = 4
  val issuerBufferWidth: Int = math.max(16, 2 * issueWidth)

  require(isPow2(ROBWidth) && ROBWidth > issueWidth)
  require(isPow2(issuerBufferWidth) && issuerBufferWidth > issueWidth)
  require(isPow2(RSWidth) && RSWidth >= issueWidth)
  require(isPow2(ALU_NUM) && ALU_NUM >= 2)
  val robBits = log2Ceil(ROBWidth)
  val issuePtrBits = log2Ceil(issuerBufferWidth)
  val rsBits = log2Ceil(RSWidth)
  val aluBits = log2Ceil(ALU_NUM)

  // Live tags form one contiguous range, even across redirect and wrap.
  // The signed difference is unambiguous within half the tag space.
  // 标签环至少要有两倍 ROB 空间，才能用有符号差值判断先后关系。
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
