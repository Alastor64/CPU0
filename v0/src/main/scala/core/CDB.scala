package CDB
import chisel3._
import Config.CPUConfig.tagBits
import chisel3.util._

class CDB extends Bundle{
    val valid = Bool()
    val id = UInt(tagBits.W)
    val dest = SInt(32.W)
    val value = UInt(32.W)
}
