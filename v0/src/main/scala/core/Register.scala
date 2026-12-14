package Register
import chisel3._
import Config.CPUConfig.prodBits
import chisel3.util._

class Register extends Bundle{
    val value = UInt(32.W)
    val prod = SInt(prodBits.W)//initialized to -1
}
