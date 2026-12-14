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

  // Read outcomes for a PC as one row. The local history then selects
  // one bit from that row instead of driving every PHT entry.
  val rows=PHT.grouped(1<<KBIT).toSeq
  val directions=rows.map(row=>VecInit(row.map(_(1))).asUInt)
  val globalDirections=Gshare_status.map(_(1))
  val choices=score.map(_(1))

  // Query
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
    val select=UIntToOH(subaddr,PSIZE)
    val globalSelect=UIntToOH(subaddr^history,PSIZE)
    val btbSelect=UIntToOH(btb_index,BTB_SETS)
    localhistory := Mux1H(select,LHT)
    gshare_res := Mux1H(globalSelect,globalDirections)
    pht_res := Mux1H(select,directions)(localhistory)
    used:= Mux1H(select,choices)
    different_result := (gshare_res=/=pht_res)
    res := Mux(used,gshare_res,pht_res)
    io.out(i) := Cat(localhistory,history,different_result,used,res)
    io.btb_hit(i):=Mux1H(btbSelect,btb_valid) && Mux1H(btbSelect,btb_tags)===io.qaddrs(i)(31,btbIndexWidth+2)
    io.btb_target(i):=Mux1H(btbSelect,btb_targets)
    io.btb_unconditional(i):=Mux1H(btbSelect,btb_types)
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
        val train=UIntToOH(_subaddr,PSIZE)
        val oldScore=Mux1H(train,score)
        val oldHistory=Mux1H(train,LHT)
        when (reverted===true.B){
            when(_different_result===true.B){
                score(_subaddr):=Mux(_used,Mux(oldScore===0.U,0.U,oldScore-1.U),Mux(oldScore===3.U,3.U,oldScore+1.U))
            }
        }.otherwise{
            when(_different_result===true.B){
                score(_subaddr):=Mux(_used,Mux(oldScore===3.U,3.U,oldScore+1.U),Mux(oldScore===0.U,0.U,oldScore-1.U))
            }
        }
        val tkrev = Wire(Bool())
        tkrev := taken^reverted
        val temp = Wire(UInt(2.W))
        temp := Mux1H(UIntToOH(_subaddr^globalhistory,PSIZE),Gshare_status)
        Gshare_status(_subaddr^globalhistory) := Mux(tkrev,Mux(temp===3.U,3.U,temp+1.U),Mux(temp===0.U,0.U,temp-1.U))
        // Train a single counter. A local read and saturating increment
        // per bank avoids one pair of update bits driving the entire PHT.
        val column=UIntToOH(_localhistory,1<<KBIT)
        for(bank<-rows.indices.grouped(4)){
          val old=Mux1H(bank.map(j=>train(j)),bank.map(j=>Mux1H(column,rows(j))))
          val updated=Mux(tkrev,Mux(old===3.U,3.U,old+1.U),Mux(old===0.U,0.U,old-1.U))
          for(row<-bank; bit<-rows(row).indices){
            when(train(row) && column(bit)){rows(row)(bit):=updated}
          }
        }
        history:= Cat(history(PBIT-2,0),tkrev)
        LHT(_subaddr) := Cat(oldHistory(KBIT-2,0),tkrev)
    }
}
