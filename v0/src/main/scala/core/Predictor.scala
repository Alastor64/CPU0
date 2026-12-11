package Predictor


import Op._
import RS._
import CDB._
import Config.CPUConfig._
import chisel3._
import chisel3.util._

import Config.CPUConfig.issueWidth

class Predictor extends Module {//0 cycle
  val io = IO(new Bundle {
    val qaddrs = Input(Vec(issueWidth,UInt(32.W)))
    val uvalid = Input(Bool())
    val uaddr = Input(UInt(32.W))
    val ures = Input(UInt(32.W))
    val out = Output(Vec(issueWidth,UInt(32.W)))
    val btb_hit = Output(Vec(issueWidth,Bool()))
    val btb_target = Output(Vec(issueWidth,UInt(32.W)))
    val btb_unconditional = Output(Vec(issueWidth,Bool()))
    val btb_write_valid = Input(Vec(issueWidth,Bool()))
    val btb_write_addr = Input(Vec(issueWidth,UInt(32.W)))
    val btb_write_target = Input(Vec(issueWidth,UInt(32.W)))
    val btb_write_unconditional = Input(Vec(issueWidth,Bool()))
  })
  val PHT = RegInit(VecInit(Seq.fill(KSIZE)(1.U(2.W))))//2 bit saturate predictor,used for local prediction
  val LHT = RegInit(VecInit(Seq.fill(PSIZE)(0.U(KBIT.W))))//k-bit LOCAL HISTORY
  val Gshare_status = RegInit(VecInit(Seq.fill(PSIZE)(1.U(2.W))))//used for global prediction,00:strongly not taken, 01: weakly not taken, 02: weakly taken, 03: strongly taken
  val score = RegInit(VecInit(Seq.fill(PSIZE)(1.U(2.W))))//if score>=2,use Gshare, otherwise use BHT
  val history = RegInit(0.U(PBIT.W))//PBIT bits of committed actual branch outcomes
  val btbIndexWidth=log2Ceil(BTB_SETS)
  val btbTagWidth=32-btbIndexWidth-2
  val btb_valid=RegInit(VecInit(Seq.fill(BTB_SETS)(false.B)))
  val btb_tags=Reg(Vec(BTB_SETS,UInt(btbTagWidth.W)))
  val btb_targets=Reg(Vec(BTB_SETS,UInt(32.W)))
  val btb_types=Reg(Vec(BTB_SETS,Bool()))

//query
  for (i<-0 until issueWidth)
  {
    val subaddr = Wire(UInt(PBIT.W))
    val gshare_res = Wire(Bool())
    val pht_res = Wire(Bool())
    val res = Wire(Bool())
    val used = Wire(Bool())
    val different_result = Wire(Bool())
    val localhistory = Wire(UInt(KBIT.W))
    val btb_index=io.qaddrs(i)(btbIndexWidth+1,2)

    subaddr := io.qaddrs(i)(PBIT+1,2)
    localhistory := LHT(subaddr)
    gshare_res := Gshare_status(subaddr^history)>=2.U
    pht_res := PHT(Cat(subaddr,localhistory))>=2.U
    used:= score(subaddr)>=2.U
    different_result := (gshare_res=/=pht_res)
    res := Mux(used,gshare_res,pht_res)
    io.out(i) := Cat(localhistory,history,different_result,used,res)
    io.btb_hit(i):=btb_valid(btb_index) && btb_tags(btb_index)===io.qaddrs(i)(31,btbIndexWidth+2)
    io.btb_target(i):=btb_targets(btb_index)
    io.btb_unconditional(i):=btb_types(btb_index)
  }
  for(i<-0 until issueWidth){
    when(io.btb_write_valid(i)){
      val index=io.btb_write_addr(i)(btbIndexWidth+1,2)
      btb_valid(index):=true.B
      btb_tags(index):=io.btb_write_addr(i)(31,btbIndexWidth+2)
      btb_targets(index):=io.btb_write_target(i)
      btb_types(index):=io.btb_write_unconditional(i)
    }
  }

//update
    when (io.uvalid===true.B){
        val _subaddr = Wire(UInt(PBIT.W))
        val _localhistory = Wire(UInt(KBIT.W))
        val globalhistory = Wire(UInt(PBIT.W))
        val reverted = Wire(Bool())
        val taken = Wire(Bool())
        val _used = Wire(Bool())
        val _different_result = Wire(Bool())
        _subaddr := io.uaddr(PBIT+1,2)
        _localhistory := io.ures(PBIT+KBIT+3,PBIT+4)
        globalhistory := io.ures(PBIT+3,4)
        reverted := io.ures(0)
        taken := io.ures(1)
        _used := io.ures(2)
        _different_result := io.ures(3)
        when (reverted===true.B){
            when(_different_result===true.B){
                score(_subaddr):=Mux(_used,Mux(score(_subaddr)===0.U,0.U,score(_subaddr)-1.U),Mux(score(_subaddr)===3.U,3.U,score(_subaddr)+1.U))
            }
        }.otherwise{
            when(_different_result===true.B){
                score(_subaddr):=Mux(_used,Mux(score(_subaddr)===3.U,3.U,score(_subaddr)+1.U),Mux(score(_subaddr)===0.U,0.U,score(_subaddr)-1.U))
            }
        }
        val tkrev = Wire(Bool())
        tkrev := taken^reverted
        val temp = Wire(UInt(2.W))
        temp := Gshare_status(_subaddr^globalhistory)
        Gshare_status(_subaddr^globalhistory) := Mux(tkrev,Mux(temp===3.U,3.U,temp+1.U),Mux(temp===0.U,0.U,temp-1.U))
        val temp2=Wire(UInt(2.W))
        temp2 := PHT(Cat(_subaddr,_localhistory))
        PHT(Cat(_subaddr,_localhistory)):=  Mux(tkrev,Mux(temp2===3.U,3.U,temp2+1.U),Mux(temp2===0.U,0.U,temp2-1.U))
        history:= Cat(history(PBIT-2,0),tkrev)
        LHT(_subaddr) := Cat(LHT(_subaddr)(KBIT-2,0),tkrev)
    }
}
