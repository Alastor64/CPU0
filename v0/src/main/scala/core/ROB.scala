package ROB
import chisel3._
import Config.CPUConfig.tagBits
import chisel3.util._

class ROB extends Bundle{
    val id = UInt(tagBits.W)
    val value = UInt(32.W)
    val dest = SInt(32.W)
    val type_ = SInt(32.W)//if store memory: type=1/2/4; if branch: type<0 ;otherwise type=0
    val ready = Bool()
}
