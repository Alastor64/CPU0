package Register
import chisel3._
import chisel3.util._

class Register extends Bundle{
    val value = UInt(32.W)
    val prod = SInt(32.W)//initialized to -1
}
