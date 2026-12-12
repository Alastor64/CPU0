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
  // Direction tables are split into one bank per fetch lane. PHT/LHT/SC use
  // PC[3:2] so branches from the same four-instruction fetch block never conflict.
  // GShare is split by its final index because the global-history XOR can move it
  // to another bank; the batch drain checks both bank sets explicitly.
  val predictorBankBits=log2Ceil(issueWidth)
  // The low bank bits make the logical banks contiguous enough for the
  // synthesizer while keeping one physical write per table per cycle.
  val PHT = RegInit(VecInit(Seq.fill(KSIZE)(1.U(2.W))))
  val LHT = RegInit(VecInit(Seq.fill(PSIZE)(0.U(KBIT.W))))
  val Gshare_status = RegInit(VecInit(Seq.fill(PSIZE)(1.U(2.W))))
  val score = RegInit(VecInit(Seq.fill(PSIZE)(1.U(2.W))))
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
    val bank = Wire(UInt(predictorBankBits.W))
    val bankSubaddr = Wire(UInt((PBIT-predictorBankBits).W))
    val phtAddress = Wire(UInt(log2Ceil(KSIZE/issueWidth).W))
    val phtPhysicalAddress = Wire(UInt(log2Ceil(KSIZE).W))
    val lhtPhysicalAddress = Wire(UInt(PBIT.W))
    val gshareIndex = Wire(UInt(PBIT.W))
    val btb_index=io.qaddrs(i)(btbIndexWidth+1,2)

    subaddr := io.qaddrs(i)(PBIT+1,2)
    bank:=subaddr(predictorBankBits-1,0)
    bankSubaddr:=subaddr(PBIT-1,predictorBankBits)
    gshareIndex:=subaddr^history
    lhtPhysicalAddress:=Cat(bankSubaddr,bank)
    localhistory := LHT(lhtPhysicalAddress)
    phtAddress:=Cat(bankSubaddr,localhistory)
    phtPhysicalAddress:=Cat(phtAddress,bank)
    gshare_res := Gshare_status(Cat(
      gshareIndex(PBIT-1,predictorBankBits),
      gshareIndex(predictorBankBits-1,0)))>=2.U
    pht_res := PHT(phtPhysicalAddress)>=2.U
    used:= score(lhtPhysicalAddress)>=2.U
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

  // Read the FIFO head as a short ordered window, then drain the longest prefix
  // that uses unique PHT/LHT/SC and GShare banks.
  val updateWindow=Wire(Vec(issueWidth,new PredictorUpdate))
  val drainValid=Wire(Vec(issueWidth,Bool()))
  val pcBankMask=Wire(Vec(issueWidth+1,UInt(issueWidth.W)))
  val gshareBankMask=Wire(Vec(issueWidth+1,UInt(issueWidth.W)))
  pcBankMask(0):=0.U
  gshareBankMask(0):=0.U
  for(i<-0 until issueWidth){
    val rawIndex=updateHead+&i.U
    val queueIndex=Wire(UInt(log2Ceil(predictorUpdateQueueDepth).W))
    queueIndex:=Mux(rawIndex>=predictorUpdateQueueDepth.U,rawIndex-predictorUpdateQueueDepth.U,rawIndex)
    updateWindow(i):=updateQueue(queueIndex)

    val pcBank=updateWindow(i).pc(predictorBankBits-1,0)
    val predictionIndex=updateWindow(i).pc(PBIT+1,2)^updateWindow(i).globalHistory
    val gshareBank=predictionIndex(predictorBankBits-1,0)
    val pcBankOneHot=UIntToOH(pcBank,issueWidth)
    val gshareBankOneHot=UIntToOH(gshareBank,issueWidth)
    val hasPrefix=if (i == 0) true.B else drainValid(i-1)
    drainValid(i):=hasPrefix &&
      i.U<updateCount &&
      (pcBankMask(i)&pcBankOneHot)===0.U &&
      (gshareBankMask(i)&gshareBankOneHot)===0.U
    pcBankMask(i+1):=Mux(drainValid(i),pcBankMask(i)|pcBankOneHot,pcBankMask(i))
    gshareBankMask(i+1):=Mux(drainValid(i),gshareBankMask(i)|gshareBankOneHot,gshareBankMask(i))
  }
  val drainCount=PopCount(drainValid.asUInt)

  val historyStages=Wire(Vec(issueWidth+1,UInt(PBIT.W)))
  historyStages(0):=history
  for(i<-0 until issueWidth){
    val actualTaken=updateWindow(i).predictedTaken^updateWindow(i).mispredicted
    historyStages(i+1):=Mux(drainValid(i),
      Cat(historyStages(i)(PBIT-2,0),actualTaken),
      historyStages(i))

    when(drainValid(i)){
      val currentUpdate=updateWindow(i)
      val subaddr=currentUpdate.pc(PBIT+1,2)
      val bank=subaddr(predictorBankBits-1,0)
      val bankSubaddr=subaddr(PBIT-1,predictorBankBits)
      val phtAddress=Cat(bankSubaddr,currentUpdate.localHistory)
      val phtPhysicalAddress=Cat(phtAddress,bank)
      val lhtPhysicalAddress=Cat(bankSubaddr,bank)
      val gshareIndex=subaddr^currentUpdate.globalHistory
      val gshareBank=gshareIndex(predictorBankBits-1,0)
      val gshareBankAddress=gshareIndex(PBIT-1,predictorBankBits)
      val gsharePhysicalAddress=Cat(gshareBankAddress,gshareBank)

      when(currentUpdate.predictorsDiffer){
        val oldScore=score(lhtPhysicalAddress)
        score(lhtPhysicalAddress):=Mux(!currentUpdate.mispredicted,
          Mux(oldScore===3.U,3.U,oldScore+1.U),
          Mux(oldScore===0.U,0.U,oldScore-1.U))
      }

      val gshareCounter=Gshare_status(gsharePhysicalAddress)
      Gshare_status(gsharePhysicalAddress):=Mux(actualTaken,
        Mux(gshareCounter===3.U,3.U,gshareCounter+1.U),
        Mux(gshareCounter===0.U,0.U,gshareCounter-1.U))

      val phtCounter=PHT(phtPhysicalAddress)
      PHT(phtPhysicalAddress):=Mux(actualTaken,
        Mux(phtCounter===3.U,3.U,phtCounter+1.U),
        Mux(phtCounter===0.U,0.U,phtCounter-1.U))

      LHT(lhtPhysicalAddress):=Cat(LHT(lhtPhysicalAddress)(KBIT-2,0),actualTaken)
    }
  }
  history:=historyStages(issueWidth)

  val nextUpdateCount=updateCount+enqueueCount-drainCount
  when(enqueueCount=/=0.U){updateTail:=updateTail+enqueueCount}
  when(drainCount=/=0.U){updateHead:=updateHead+drainCount}
  updateCount:=nextUpdateCount
}
