package RS
import Op._
import chisel3._
import Config.CPUConfig.{tagBits, prodBits}
import chisel3.util._

class RS extends Bundle{
    val type_ = OP_TYPE()
    val v1 = UInt(32.W)
    val v2 = UInt(32.W)
    val q1 = SInt(prodBits.W)
    val q2 = SInt(prodBits.W)
    val dest = SInt(32.W)
    val id = UInt(tagBits.W)
    val is_halt = Bool()
}
