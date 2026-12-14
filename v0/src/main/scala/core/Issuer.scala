package Issuer
import Register._
import RS._
import ROB._
import CDB._
import Op._
import Config.CPUConfig._
import chisel3._
import chisel3.util._
import Config.CPUConfig.issuerBufferWidth
import Config.CPUConfig.issueWidth

class Issuer extends Module{
  val io = IO(new Bundle {
    val clear_valid = Input(Bool())
    val clear_pc = Input(UInt(32.W))
    val restartTag = Input(UInt(tagBits.W))
    val out_space = Output(UInt(32.W))
    val valid_num = Input(UInt(32.W))
    val id = Input(Vec(issueWidth,UInt(32.W)))
    val cur_op = Input(Vec(issueWidth,new Op))
    val executer_space = Input(Vec(ALU_NUM+2,UInt(32.W)))
    val committer_space = Input(UInt(32.W))

    val reg= Input(Vec(32,new Register))
    val robs = Input(Vec(ROBWidth,new ROB))

    val predictor_result = Input(Vec(issueWidth,UInt(32.W)))

    val out_executer_RS = Output(Vec(issueWidth,new RS))
    val out_executer_type = Output(Vec(issueWidth, UInt(32.W)))//0 for nothing, 1-ALU_NUM for alus, ALU_NUM+1 for LSU, ALU_NUM+2 for BRU
    val out_ROB = Output(Vec(issueWidth,new ROB))
    val out_prod = Output(Vec(32,SInt(prodBits.W)))
    val out_prod_valid = Output(Vec(32,Bool()))
    val out_valid = Output(UInt(32.W))
    val out_fired = Output(Vec(issueWidth,Bool()))
    val out_new_pc_val= Output(UInt(32.W))
    val out_pc_val_changed = Output(Bool())
    val out_jalr_valid = Output(Bool())
    val out_jalr_pc = Output(UInt(32.W))
    val out_jalr_target = Output(UInt(32.W))
  })
  //the buffer queue
  // Each accepted instruction consumes one tag. Its low bits are the ROB
  // slot. A redirect puts the tail immediately after the surviving branch.
  val nextTag=RegInit(0.U(tagBits.W))
  val nex_want=RegInit(0.U(32.W))
  nextTag:=Mux(io.clear_valid,io.restartTag,nextTag+io.out_valid)
  val op_buffer=Reg(Vec(issuerBufferWidth, new Op))
  val id_buffer=Reg(Vec(issuerBufferWidth,UInt(32.W)))
  val jalrTarget=WireInit(VecInit(Seq.fill(issueWidth)(0.U(32.W))))
  val r=RegInit(0.U(issuePtrBits.W))
  val startALU=RegInit(0.U(aluBits.W))//the first alu to select
  io.out_space := (issuerBufferWidth-1).U - r
  val predictor_buffer=Reg(Vec(issuerBufferWidth,UInt(32.W)))
  val consume=Wire(UInt((issueWidth+1).W))

  // Append at the registered occupancy, then consume the issued prefix.
  // The four oldest instructions are always in fixed slots at cycle start.
  val accepted=Mux(io.out_space<io.valid_num,io.out_space,io.valid_num)
  val packet=op_buffer.take(issueWidth)
  val packetPC=id_buffer.take(issueWidth)
  val predictions=predictor_buffer.take(issueWidth)
  def advance[T <: Data](entries: Vec[T], incoming: Vec[T]): Unit = {
    val appended=WireDefault(entries)
    for(i<-0 until issueWidth){
      when(i.U<accepted){appended(ringIndex(r,i.U)):=incoming(i)}
    }
    for(j<-0 until issuerBufferWidth){
      val span=math.min(issueWidth+1,issuerBufferWidth-j)
      entries(j):=Mux1H(consume(span-1,0),appended.slice(j,j+span))
    }
  }
  advance(op_buffer,io.cur_op)
  advance(id_buffer,io.id)
  advance(predictor_buffer,io.predictor_result)
  r:=r+accepted-io.out_valid
  val isMem=packet.map(op=>Seq(OP_TYPE.OP_LB,OP_TYPE.OP_LBU,OP_TYPE.OP_LH,
    OP_TYPE.OP_LHU,OP_TYPE.OP_LW,OP_TYPE.OP_SB,OP_TYPE.OP_SH,OP_TYPE.OP_SW)
    .map(x=>op.type_ === x).reduce(_||_))
  val isBranch=packet.map(op=>Seq(OP_TYPE.OP_BEQ,OP_TYPE.OP_BNE,OP_TYPE.OP_BLT,
    OP_TYPE.OP_BGE,OP_TYPE.OP_BLTU,OP_TYPE.OP_BGEU)
    .map(x=>op.type_ === x).reduce(_||_))
  // A valid prefix only needs adjacent PC comparisons. Calculate each
  // successor independently, then select the last accepted instruction.
  val nextPC=(0 until issueWidth).map { i =>
    val op=packet(i)
    val pc=packetPC(i)
    val fallthrough=pc+4.U
    val direct=pc+op.r1(20,0).asSInt.pad(32).asUInt
    val taken=pc+op.rd(12,0).asSInt.pad(32).asUInt
    Mux(op.type_ === OP_TYPE.OP_JAL,direct,
      Mux(isBranch(i) && predictions(i)(0),taken,fallthrough))
  }
  // Space checks are independent of earlier operand and PC checks. Only a
  // prefix can issue, so all earlier requests count when testing lane i.
  def earlier(requests:Seq[Bool],i:Int):UInt =
    if(i==0) 0.U else PopCount(requests.take(i))
  // With one ALU the rotation index must stay on the only valid lane.
  if (ALU_NUM == 1) {
    startALU:=0.U
  } else {
    startALU:=startALU+io.out_valid
  }
  val writesReg=packet.map { op =>
    !Seq(OP_TYPE.OP_NONE,OP_TYPE.OP_SB,OP_TYPE.OP_SH,OP_TYPE.OP_SW,
      OP_TYPE.OP_BEQ,OP_TYPE.OP_BNE,OP_TYPE.OP_BLT,OP_TYPE.OP_BGE,
      OP_TYPE.OP_BLTU,OP_TYPE.OP_BGEU).map(x=>op.type_ === x).reduce(_||_)
  }
  val fires=Wire(Vec(issueWidth,Bool()))
  val passes=Wire(Vec(issueWidth,Bool()))
  val redirects=Wire(Vec(issueWidth,Bool()))
  val indirect=Wire(Vec(issueWidth,Bool()))
  val resume=Wire(Vec(issueWidth,UInt(32.W)))

  // Form lane payloads even when a preceding lane stalls. Only the prefix
  // enables ROB, rename and RS writes. An earlier lane that defines a source
  // therefore always wins over the register file and the previous ROB owner.
  for(i<-0 until issueWidth){
    val op=packet(i)
    val code=op.type_
    val pc=packetPC(i)
    val tag=nextTag+i.U
    val alu=(startALU+i.U)(aluBits-1,0)
    val jal=code===OP_TYPE.OP_JAL
    val jalr=code===OP_TYPE.OP_JALR
    val store=isMem(i) && !writesReg(i)
    val imm=Seq(OP_TYPE.OP_ADDI,OP_TYPE.OP_ANDI,OP_TYPE.OP_ORI,OP_TYPE.OP_XORI,
      OP_TYPE.OP_SLLI,OP_TYPE.OP_SRLI,OP_TYPE.OP_SRAI,OP_TYPE.OP_SLTI,OP_TYPE.OP_SLTIU).map(code===_).reduce(_||_)
    val use1= !jal && !jalr && code=/=OP_TYPE.OP_AUIPC && code=/=OP_TYPE.OP_LUI
    val use2=use1 && !imm && (!isMem(i) || store)
    def source(index:UInt):(SInt,UInt)={
      val reg=io.reg(index)
      val owner=reg.prod
      val src=io.robs(owner.asUInt(robBits-1,0))
      val file=index===0.U || owner===(-1).S
      val dep=WireDefault(Mux(file || (src.ready && src.id.zext===owner),(-1).S,owner))
      for(j<-0 until i){
        when(index=/=0.U && writesReg(j) && packet(j).rd(4,0)===index){
          dep:=(nextTag+j.U).zext
        }
      }
      (dep,Mux(file,reg.value,src.value))
    }
    val (q1,v1)=source(op.r1(4,0))
    val (q2,v2)=source(op.r2(4,0))
    val link=pc+4.U
    val predicted=predictions(i)(0)
    val correction=Mux(predicted,link,pc+op.rd(12,0).asSInt.pad(32).asUInt)
    val rs=io.out_executer_RS(i)
    rs.type_ :=code
    rs.id:=tag
    rs.q1:=Mux(use1,q1,(-1).S)
    rs.q2:=Mux(use2,q2,(-1).S)
    rs.v1:=Mux(use1,v1,Mux(jal || jalr,link,Mux(code===OP_TYPE.OP_AUIPC,pc+op.r1,op.r1)))
    rs.v2:=Mux(use2,v2,op.r2)
    rs.dest:=Mux(isBranch(i),Cat(correction(31,1),predicted).asSInt,op.rd.asSInt)
    rs.is_halt:=false.B
    val rob=io.out_ROB(i)
    rob.id:=tag
    rob.ready:=false.B
    rob.dest:=Mux(isBranch(i),correction.asSInt,Mux(store,0.S,op.rd.asSInt))
    rob.value:=Mux(isBranch(i),predictions(i),0.U)
    rob.type_ :=Mux(isBranch(i),(~pc).asSInt,Mux(store,
      Mux(code===OP_TYPE.OP_SB,1.S,Mux(code===OP_TYPE.OP_SH,2.S,4.S)),0.S))
    io.out_executer_type(i):=Mux(isMem(i),ALU_NUM.U,Mux(isBranch(i),(ALU_NUM+1).U,alu))

    val room=Mux(isMem(i),earlier(isMem,i)<io.executer_space(ALU_NUM),
      Mux(isBranch(i),earlier(isBranch,i)<io.executer_space(ALU_NUM+1),io.executer_space(alu.pad(log2Ceil(ALU_NUM+2)))=/=0.U))
    val matchPC=pc===(if(i==0) nex_want else nextPC(i-1))
    val exists=i.U<r && i.U<io.committer_space
    val runnable=room && code=/=OP_TYPE.OP_NONE && (!jalr || q1===(-1).S)
    val jump=(jal || jalr || (isBranch(i) && predicted)) && !predictions(i)(31)
    val prefix=passes.take(i).foldLeft(!io.clear_valid)(_&&_)
    passes(i):=exists && matchPC && runnable && !jump && !jalr
    fires(i):=prefix && exists && matchPC && runnable
    redirects(i):=prefix && exists && (!matchPC || (runnable && jump))
    indirect(i):=fires(i) && jalr
    jalrTarget(i):=(v1+op.r2(11,0).asSInt.pad(32).asUInt)&"hfffffffe".U
    resume(i):=Mux(jalr,jalrTarget(i),nextPC(i))
  }
  for(j<-0 until 32){
    io.out_prod(j):=io.reg(j).prod
    io.out_prod_valid(j):=false.B
    if(j!=0){
      for(i<-0 until issueWidth){
        when(fires(i) && writesReg(i) && packet(i).rd(4,0)===j.U){
          io.out_prod(j):=(nextTag+i.U).zext
          io.out_prod_valid(j):=true.B
        }
      }
    }
  }
  val last=VecInit(fires.indices.map(i=>if(i==issueWidth-1) fires(i) else fires(i) && !fires(i+1)))
  consume:=Cat(last.asUInt,!fires(0))
  io.out_fired:=fires
  io.out_valid:=OHToUInt(consume)
  io.out_jalr_valid:=indirect.asUInt.orR
  io.out_jalr_pc:=Mux1H(indirect,packetPC)
  io.out_jalr_target:=Mux1H(indirect,jalrTarget)
  io.out_new_pc_val:=Mux(fires(0),Mux1H(last,resume),nex_want)
  io.out_pc_val_changed:=redirects.asUInt.orR
  nex_want:=Mux(io.clear_valid,io.clear_pc,io.out_new_pc_val)
  when(io.clear_valid || io.out_pc_val_changed){r:=0.U}
}
