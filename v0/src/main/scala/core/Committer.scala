package Committer

import Config.CPUConfig._
import ROB._
import CDB._
import Predictor._
import chisel3._
import chisel3.util._

class Committer extends Module{
  val io = IO(new Bundle {
    val valid_num = Input(UInt(32.W))
    val in_robs = Input(Vec(issueWidth,new ROB))
    val cdbs = Input(Vec(ALU_NUM+2, new CDB))

    val clear_valid = Input(Bool())

    val store_received = Input(Bool())
    val out_store_valid = Output(Bool())
    val out_store_addr = Output(UInt(32.W))
    val out_store_value = Output(UInt(32.W))
    val out_store_mask = Output(UInt(4.W))

    // Lanes are ordered oldest to youngest, including non-register instructions.
    val out_reg_valid = Output(Vec(issueWidth,Bool()))
    val out_reg_id = Output(Vec(issueWidth,UInt(5.W)))
    val out_reg_val = Output(Vec(issueWidth,UInt(32.W)))
    val out_reg_prod = Output(Vec(issueWidth,UInt(32.W)))
    val out_commit_num = Output(UInt(log2Ceil(issueWidth+1).W))

    val out_flush = Output(Bool())
    val out_flushval = Output(UInt(32.W))
    val out_newaddr = Output(UInt(32.W))
    val out_l = Output(UInt(4.W))
    val out_r = Output(UInt(4.W))
    val out_space = Output(UInt(32.W))
    val out_robs= Output(Vec(ROBWidth,new ROB))

    val out_halt=Output(Bool())

    val predictor_space = Input(UInt(32.W))
    val out_predictor = Output(Vec(issueWidth,new PredictorUpdate))
  })
  val l = RegInit(0.U(4.W))
  val r = RegInit(0.U(4.W))
  val cur_rb = Reg(new ROB)
  val init = Wire(new ROB)
  init.id := 0.U
  init.dest := 0.S
  init.value := 0.U
  init.type_ := 0.S
  init.ready  := false.B
  val robs = RegInit(VecInit(Seq.fill(ROBWidth)(init)))
  // Reuse the CDB writeback mux for same-cycle retirement of a ready prefix.
  // Newly enqueued entries are still registered before they become visible.
  val completed=WireDefault(robs)
  robs:=completed
  // Mispredictions redirect at writeback, but still train/retire in ROB order.
  val recovered = RegInit(VecInit(Seq.fill(ROBWidth)(false.B)))
  val recovery_index = WireDefault(l)
  io.out_l:=l
  io.out_r:=r
  io.out_space:=(ROBWidth-1).U-(r-l)
  io.out_robs:=robs
  io.out_reg_valid.foreach(_:=false.B)
  io.out_store_valid:=false.B
  io.out_halt:=false.B
  io.out_predictor.foreach { update =>
    update.valid:=false.B
    update.pc:=0.U
    update.globalHistory:=0.U
    update.localHistory:=0.U
    update.usedGshare:=false.B
    update.predictorsDiffer:=false.B
    update.predictedTaken:=false.B
    update.mispredicted:=false.B
  }

  io.out_store_addr:=0.U
  io.out_store_value:=0.U
  io.out_store_mask:=0.U
  io.out_reg_id.foreach(_:=0.U)
  io.out_reg_val.foreach(_:=0.U)
  io.out_reg_prod.foreach(_:=0.U)
  io.out_flush:=false.B
  io.out_flushval:=0.U
  io.out_newaddr:=0.U
  val waiting=RegInit(false.B)
  val retired=WireInit(VecInit(Seq.fill(issueWidth)(false.B)))
  val proceed=Wire(Vec(issueWidth+1,Bool()))
  proceed(0):= !io.clear_valid
  for(i<-0 until issueWidth){
    proceed(i+1):=false.B
  }
  io.out_commit_num:=PopCount(retired)
  // Reserve enough room for every lane so branch retirement has no combinational
  // path back through the variable number of updates emitted in this cycle.
  val branchRetireAllowed=io.predictor_space>=issueWidth.U

  when (io.clear_valid===true.B){//flush
    l:=0.U
    r:=0.U
    waiting:=false.B
    for(i<-0 until ROBWidth){robs(i).ready:=false.B;recovered(i):=false.B}
  }.otherwise{
    for (i<-0 until ALU_NUM+2)//receive CDBs
    {
      for (j<-0 until ROBWidth)
      {
        when ((j.U(4.W)-l)<(r-l)&&io.cdbs(i).valid&&robs(j).id===io.cdbs(i).id&&robs(j).ready===false.B)
        {
            when (io.cdbs(i).dest=/=(-2).S)//-2 is for branch operations, -1 is for halt
            {
                completed(j).dest:=io.cdbs(i).dest
                completed(j).value:=io.cdbs(i).value
            }.otherwise{
                completed(j).value:=Cat(
                  robs(j).value(PredictionBits.btbApplied),
                  io.cdbs(i).value(0),
                  robs(j).value(29,0)
                )
            }
            completed(j).ready:=true.B
        }
      }
    }
    for (i<-0 until issueWidth)//receiving ROBs
    {
      when (i.U<io.valid_num){
        robs(ringIndex(r,i.U)):=io.in_robs(i)
        recovered(ringIndex(r,i.U)):=false.B
      }
    }
    r:=r+io.valid_num
    for(i<-0 until issueWidth){
        val index=ringIndex(l,i.U)
        when (proceed(i) && i.U<(r-l) && completed(index).ready){//commit a ready prefix
            val rb = Wire(new ROB)
            rb:=completed(index)
            if(i==0){when(waiting){rb:=cur_rb}}
            when (rb.type_ > 0.S)//store
            {
                // Keep the existing single store transaction. Even on ACK,
                // stop this group here (in particular at the exit MMIO store).
                io.out_store_valid:=true.B
                io.out_store_addr:=rb.dest.asUInt
                io.out_store_value:=rb.value
                io.out_store_mask:=Mux(rb.type_ === 1.S, 1.U, Mux(rb.type_ === 2.S, 3.U, 15.U))
                cur_rb:=rb
                when(io.store_received){
                  retired(i):=true.B;waiting:=false.B
                }.otherwise{waiting:=true.B}
            }.elsewhen (rb.type_ === 0.S)//alu
            {
                retired(i):=true.B
                when (rb.dest===(-1).S){//halt
                    io.out_halt:=true.B
                }.otherwise{//change register
                    proceed(i+1):=true.B
                    io.out_reg_valid(i):=rb.dest=/=0.S
                    io.out_reg_id(i):=rb.dest.asUInt
                    io.out_reg_val(i):=rb.value
                    io.out_reg_prod(i):=rb.id
                }
            }.elsewhen(branchRetireAllowed)
            {
                retired(i):=true.B
                val mispredicted=rb.value(PredictionBits.mispredicted)
                proceed(i+1):= !mispredicted || recovered(index)
                when (mispredicted && !recovered(index))
                {
                    io.out_flush:=true.B
                    io.out_flushval:=rb.id
                    io.out_newaddr:=rb.dest.asUInt
                    recovery_index:=index
                }
                io.out_predictor(i).valid:=true.B
                io.out_predictor(i).pc:= ~(rb.type_.asUInt)
                io.out_predictor(i).globalHistory:=rb.value(
                  PredictionBits.globalHistoryLsb+PBIT-1,PredictionBits.globalHistoryLsb)
                io.out_predictor(i).localHistory:=rb.value(
                  PredictionBits.localHistoryLsb+KBIT-1,PredictionBits.localHistoryLsb)
                io.out_predictor(i).usedGshare:=rb.value(PredictionBits.usedGshare)
                io.out_predictor(i).predictorsDiffer:=rb.value(PredictionBits.predictorsDiffer)
                io.out_predictor(i).predictedTaken:=rb.value(PredictionBits.predictedTaken)
                io.out_predictor(i).mispredicted:=mispredicted
            }
        }
        when(retired(i)){robs(index).ready:=false.B}
    }
    l:=l+io.out_commit_num
    // The BRU broadcasts through the registered CDB. Only live, unresolved ROB
    // entries may redirect; a stale result from a squashed branch is ignored.
    // There is one BRU result port and at most one live entry with this id.
    // Physical indexing avoids a bank of rotating ROB muxes in this scan.
    val branch_result=io.cdbs(ALU_NUM+1)
    for(index<-0 until ROBWidth){
        when((index.U(4.W)-l)<(r-l) && !robs(index).ready && robs(index).type_ < 0.S &&
          branch_result.valid && branch_result.dest===(-2).S &&
          branch_result.id===robs(index).id && branch_result.value(0)){
          io.out_flush:=true.B
          io.out_flushval:=robs(index).id
          io.out_newaddr:=robs(index).dest.asUInt
          recovery_index:=index.U
        }
    }
    when(io.out_flush){
      // Keep the branch and its predecessors. Older retirement/CDB updates above
      // remain effective; only the younger suffix is removed from the window.
      r:=recovery_index+1.U
      recovered(recovery_index):=true.B
      for(index<-0 until ROBWidth){
        val age=index.U(4.W)-l
        when(age<(r-l) && age>(recovery_index-l)){
          robs(index).ready:=false.B
          recovered(index):=false.B
        }
      }
    }
  }
}
