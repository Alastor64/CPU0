package CDB
import chisel3._
import chisel3.util._

class CDB extends Bundle{
    val valid = Bool()
    val id = UInt(32.W)
    val dest = SInt(32.W)
    val value = UInt(32.W)
}
