package Committer

import Config.CPUConfig._
import ROB._
import CDB._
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
    val out_reg_prod = Output(Vec(issueWidth,UInt(tagBits.W)))
    val out_commit_num = Output(UInt(log2Ceil(issueWidth+1).W))

    val out_flush = Output(Bool())
    val out_flushval = Output(UInt(tagBits.W))
    val out_newaddr = Output(UInt(32.W))
    val out_l = Output(UInt(robBits.W))
    val out_r = Output(UInt(robBits.W))
    val out_space = Output(UInt(32.W))
    val out_robs= Output(Vec(ROBWidth,new ROB))

    val out_halt=Output(Bool())

    val out_predictor_valid = Output(Bool())
    val out_predictor_addr = Output(UInt(32.W))
    val out_predictor_res = Output(UInt(32.W))
  })
  val l = RegInit(0.U(robBits.W))
  val r = RegInit(0.U(robBits.W))
  // Keep the one-hot retirement selector in step with the binary head.
  // This removes four independently indexed wide reads from the head path.
  val headOH=RegInit(1.U(ROBWidth.W))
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
  // Issuer may use slots released at this edge. Enqueue wins on reuse.
  io.out_space:=(ROBWidth-1).U-(r-l)+io.out_commit_num
  // Share the retirement bypass with LSU forwarding. A store leaving
  // the RS is visible until the store FIFO takes over at the next edge.
  io.out_robs:=completed
  io.out_reg_valid.foreach(_:=false.B)
  io.out_store_valid:=false.B
  io.out_halt:=false.B
  io.out_predictor_valid:=false.B

  io.out_store_addr:=0.U
  io.out_store_value:=0.U
  io.out_store_mask:=0.U
  io.out_reg_id.foreach(_:=0.U)
  io.out_reg_val.foreach(_:=0.U)
  io.out_reg_prod.foreach(_:=0.U)
  io.out_flush:=false.B
  io.out_flushval:=0.U
  io.out_newaddr:=0.U
  io.out_predictor_addr:=0.U
  io.out_predictor_res:=0.U
  val waiting=RegInit(false.B)
  val retired=WireInit(VecInit(Seq.fill(issueWidth)(false.B)))
  val proceed=Wire(Vec(issueWidth+1,Bool()))
  val branch_used=Wire(Vec(issueWidth+1,Bool()))
  proceed(0):= !io.clear_valid
  branch_used(0):=false.B
  for(i<-0 until issueWidth){
    proceed(i+1):=false.B
    branch_used(i+1):=branch_used(i)
  }
  io.out_commit_num:=PopCount(retired)

  when (io.clear_valid===true.B){//flush
    headOH:=1.U
    l:=0.U
    r:=0.U
    waiting:=false.B
    for(i<-0 until ROBWidth){robs(i).ready:=false.B;recovered(i):=false.B}
  }.otherwise{
    // A live tag names exactly one operation, hence at most one CDB.
    // Select the payload in parallel with the slot liveness check.
    for(j<-0 until ROBWidth){
      val hits=io.cdbs.map(c=>c.valid && c.id===robs(j).id)
      val reply=Mux1H(hits,io.cdbs)
      when((j.U(robBits.W)-l)<(r-l) && !robs(j).ready && hits.reduce(_||_)){
        completed(j).ready:=true.B
        when(reply.dest===(-2).S){
          completed(j).value:=robs(j).value+robs(j).value+reply.value
        }.otherwise{
          completed(j).dest:=reply.dest
          completed(j).value:=reply.value
        }
      }
    }
    for(i<-0 until issueWidth){
        val index=ringIndex(l,i.U)
        val pick=headOH.rotateLeft(i)
        val entry=Mux1H(pick,completed)
        val hasRecovered=Mux1H(pick,recovered)
        when (proceed(i) && i.U<(r-l) && entry.ready){//commit a ready prefix
            val rb = Wire(new ROB)
            rb:=entry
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
            }.elsewhen(!branch_used(i))//one predictor update port
            {
                retired(i):=true.B
                branch_used(i+1):=true.B
                proceed(i+1):= !rb.value(0) || hasRecovered
                when (rb.value(0)===1.U && !hasRecovered)
                {
                    io.out_flush:=true.B
                    io.out_flushval:=rb.id
                    io.out_newaddr:=rb.dest.asUInt
                    recovery_index:=index
                }
                io.out_predictor_valid := true.B
                io.out_predictor_addr := ~(rb.type_.asUInt)
                io.out_predictor_res :=  rb.value
            }
        }
        when(retired(i)){robs(index).ready:=false.B}
    }
    for (i<-0 until issueWidth)//receiving ROBs
    {
      when (i.U<io.valid_num){
        robs(ringIndex(r,i.U)):=io.in_robs(i)
        recovered(ringIndex(r,i.U)):=false.B
      }
    }
    r:=r+io.valid_num
    l:=l+io.out_commit_num
    headOH:=UIntToOH(l+io.out_commit_num,ROBWidth)
    // The BRU broadcasts through the registered CDB. Only live, unresolved ROB
    // entries may redirect; a stale result from a squashed branch is ignored.
    // There is one BRU result port and at most one live entry with this id.
    // Physical indexing avoids a bank of rotating ROB muxes in this scan.
    val branch_result=io.cdbs(ALU_NUM+1)
    for(index<-0 until ROBWidth){
        when((index.U(robBits.W)-l)<(r-l) && !robs(index).ready && robs(index).type_ < 0.S &&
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
        val age=index.U(robBits.W)-l
        when(age<(r-l) && age>(recovery_index-l)){
          robs(index).ready:=false.B
          recovered(index):=false.B
        }
      }
    }
  }
}
