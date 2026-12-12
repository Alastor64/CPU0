package Predictor


import Op._
import RS._
import CDB._
import Config.CPUConfig._
import chisel3._
import chisel3.util._

import Config.CPUConfig.issueWidth

/** Stable bit layout shared by fetch metadata and resolved branch ROB entries. */
object PredictionBits {
  val predictedTaken = 0
  val usedGshare = 1
  val predictorsDiffer = 2
  val globalHistoryLsb = 3
  val localHistoryLsb = globalHistoryLsb + PBIT
  val mispredicted = 30
  val btbApplied = 31
}

/** One committed conditional branch ready for predictor training. */
class PredictorUpdate extends Bundle {
  val valid = Bool()
  val pc = UInt(32.W)
  val globalHistory = UInt(PBIT.W)
  val localHistory = UInt(KBIT.W)
  val usedGshare = Bool()
  val predictorsDiffer = Bool()
  val predictedTaken = Bool()
  val mispredicted = Bool()
}

class Predictor extends Module {//0 cycle
  val io = IO(new Bundle {
    val qaddrs = Input(Vec(issueWidth,UInt(32.W)))
    val updates = Input(Vec(issueWidth,new PredictorUpdate))
    val updateSpace = Output(UInt(log2Ceil(predictorUpdateQueueDepth+1).W))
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

  // Commit may produce up to issueWidth updates per cycle. Keep them in program
  // order and train one branch per cycle in this first implementation stage.
  val updateQueue=RegInit(VecInit(Seq.fill(predictorUpdateQueueDepth)(0.U.asTypeOf(new PredictorUpdate))))
  val updateHead=RegInit(0.U(log2Ceil(predictorUpdateQueueDepth).W))
  val updateTail=RegInit(0.U(log2Ceil(predictorUpdateQueueDepth).W))
  val updateCount=RegInit(0.U(log2Ceil(predictorUpdateQueueDepth+1).W))

  val enqueueValid=VecInit(io.updates.map(_.valid))
  val enqueueCount=PopCount(enqueueValid.asUInt)
  val enqueueOffsets=VecInit((0 until issueWidth).map { i =>
    if (i == 0) 0.U else PopCount(VecInit(io.updates.take(i).map(_.valid)).asUInt)
  })
  val dequeueFire=updateCount=/=0.U
  io.updateSpace:=(predictorUpdateQueueDepth.U-updateCount)

  assert(io.updateSpace>=enqueueCount, "predictor update queue overflow")

  for(i<-0 until issueWidth){
    when(io.updates(i).valid){
      val rawIndex=updateTail+&enqueueOffsets(i)
      val queueIndex=Wire(UInt(log2Ceil(predictorUpdateQueueDepth).W))
      queueIndex:=Mux(rawIndex>=predictorUpdateQueueDepth.U,rawIndex-predictorUpdateQueueDepth.U,rawIndex)
      updateQueue(queueIndex):=io.updates(i)
    }
  }

  val nextUpdateCount=updateCount+enqueueCount-dequeueFire.asUInt
  when(dequeueFire){
    val currentUpdate=updateQueue(updateHead)
    val subaddr=Wire(UInt(PBIT.W))
    val actualTaken=Wire(Bool())
    val phtIndex=Wire(UInt((PBIT+KBIT).W))
    val gshareIndex=Wire(UInt(PBIT.W))
    subaddr:=currentUpdate.pc(PBIT+1,2)
    actualTaken:=currentUpdate.predictedTaken^currentUpdate.mispredicted
    phtIndex:=Cat(subaddr,currentUpdate.localHistory)
    gshareIndex:=subaddr^currentUpdate.globalHistory

    when(currentUpdate.predictorsDiffer){
      score(subaddr):=Mux(!currentUpdate.mispredicted,
        Mux(score(subaddr)===3.U,3.U,score(subaddr)+1.U),
        Mux(score(subaddr)===0.U,0.U,score(subaddr)-1.U))
    }

    val gshareCounter=Gshare_status(gshareIndex)
    Gshare_status(gshareIndex):=Mux(actualTaken,
      Mux(gshareCounter===3.U,3.U,gshareCounter+1.U),
      Mux(gshareCounter===0.U,0.U,gshareCounter-1.U))

    val phtCounter=PHT(phtIndex)
    PHT(phtIndex):=Mux(actualTaken,
      Mux(phtCounter===3.U,3.U,phtCounter+1.U),
      Mux(phtCounter===0.U,0.U,phtCounter-1.U))

    history:=Cat(history(PBIT-2,0),actualTaken)
    LHT(subaddr):=Cat(LHT(subaddr)(KBIT-2,0),actualTaken)
  }

  when(enqueueCount=/=0.U){updateTail:=updateTail+enqueueCount}
  when(dequeueFire){updateHead:=updateHead+1.U}
  updateCount:=nextUpdateCount
}
