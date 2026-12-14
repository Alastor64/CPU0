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
  val prods=Wire(Vec(32*(issueWidth+1),SInt(prodBits.W)))
  val should_break=Wire(Vec(issueWidth+1,Bool()))
  val out_num=Wire(Vec(issueWidth+1,UInt(32.W)))
  val out_pc_val=Wire(Vec(issueWidth+1,UInt(32.W)))
  val l=RegInit(0.U(issuePtrBits.W))
  val r=RegInit(0.U(issuePtrBits.W))
  val startALU=RegInit(0.U(aluBits.W))//the first alu to select
  io.out_pc_val_changed:=false.B
  io.out_jalr_valid:=false.B;io.out_jalr_pc:=0.U;io.out_jalr_target:=0.U
  io.out_space := (issuerBufferWidth-1).U - (r-l)
  io.out_valid:=0.U
  io.out_new_pc_val:=nex_want
  val predictor_buffer=Reg(Vec(issuerBufferWidth,UInt(32.W)))
  for(i<-0 until issueWidth){
    io.out_executer_RS(i):=0.U.asTypeOf(new RS)
    io.out_executer_type(i):=0.U
    io.out_ROB(i):=0.U.asTypeOf(new ROB)
    for(j<-0 until 32){prods((i+1)*32+j):=prods(i*32+j)}
    should_break(i+1):=should_break(i)
    out_num(i+1):=out_num(i)
    out_pc_val(i+1):=out_pc_val(i)
  }
  for(j<-0 until 32){ io.out_prod(j):=io.reg(j).prod }


  // Clip the count once. Each physical slot has one write path even
  // when only a prefix of the decode group fits in the queue.
  val accepted=Mux(io.out_space<io.valid_num,io.out_space,io.valid_num)
  for(i<-0 until issueWidth){
    val slot=ringIndex(r,i.U)
    when(i.U<accepted){
      op_buffer(slot):=io.cur_op(i)
      id_buffer(slot):=io.id(i)
      predictor_buffer(slot):=io.predictor_result(i)
    }
  }
  r:=r+accepted

  out_pc_val(0):=nex_want
  should_break(0):=false.B
  out_num(0):=0.U(32.W)
  for (j<-0 until 32){
    prods(j):=Mux(j.U===0.U,(-1).S,io.reg(j).prod)
    io.out_prod_valid(j):=false.B
  }
//multi issuing
  // A redirect cancels queued instructions as well as the incoming group.
  // Always read the current queue head. No associative scan for a target PC.
  val startingPoint=l
  val headOH=RegInit(1.U(issuerBufferWidth.W))
  val select=(0 until issueWidth).map(i=>headOH.rotateLeft(i))
  val packet=select.map(sel=>Mux1H(sel,op_buffer))
  val packetPC=select.map(sel=>Mux1H(sel,id_buffer))
  val predictions=select.map(sel=>Mux1H(sel,predictor_buffer))
  val isMem=packet.map(op=>Seq(OP_TYPE.OP_LB,OP_TYPE.OP_LBU,OP_TYPE.OP_LH,
    OP_TYPE.OP_LHU,OP_TYPE.OP_LW,OP_TYPE.OP_SB,OP_TYPE.OP_SH,OP_TYPE.OP_SW)
    .map(x=>op.type_ === x).reduce(_||_))
  val isBranch=packet.map(op=>Seq(OP_TYPE.OP_BEQ,OP_TYPE.OP_BNE,OP_TYPE.OP_BLT,
    OP_TYPE.OP_BGE,OP_TYPE.OP_BLTU,OP_TYPE.OP_BGEU)
    .map(x=>op.type_ === x).reduce(_||_))
  // Space checks are independent of earlier operand and PC checks. Only a
  // prefix can issue, so all earlier requests count when testing lane i.
  def earlier(requests:Seq[Bool],i:Int):UInt =
    if(i==0) 0.U else PopCount(requests.take(i))
  headOH:=Mux(io.out_pc_val_changed || io.clear_valid,1.U,
    UIntToOH(l+io.out_valid(issuePtrBits-1,0),issuerBufferWidth))
  startALU:=startALU+io.out_valid
  val writesReg=packet.map { op =>
    !Seq(OP_TYPE.OP_NONE,OP_TYPE.OP_SB,OP_TYPE.OP_SH,OP_TYPE.OP_SW,
      OP_TYPE.OP_BEQ,OP_TYPE.OP_BNE,OP_TYPE.OP_BLT,OP_TYPE.OP_BGE,
      OP_TYPE.OP_BLTU,OP_TYPE.OP_BGEU).map(x=>op.type_ === x).reduce(_||_)
  }
  locally {
    for (i<-0 until issueWidth){
            for (j<-0 until 32){
                prods((i+1)*32+j):=prods(i*32+j)
            }

            should_break(i+1):=should_break(i)
            out_num(i+1):=out_num(i)
            out_pc_val(i+1):=out_pc_val(i)
            val lanePC=packetPC(i)
            when (should_break(i)===false.B &&i.U < (r-startingPoint)&&i.U<io.committer_space){
                when (lanePC=/=out_pc_val(i))//needs to change pc val
                {
                    io.out_pc_val_changed:=true.B
                    should_break(i+1):=true.B
                }.otherwise
                {
                    val halt=Wire(UInt(2.W))//0 ok, 1 no space halt, 2 jump triggered
                    halt:=0.U
                    val rs=WireDefault(0.U.asTypeOf(new RS))
                    val rob=Wire(new ROB)
                    rs.type_ := packet(i).type_
                    val tag=nextTag+i.U
                    rs.id:=tag
                    rs.q1:= (-1).S
                    rs.q2:= (-1).S
                    rs.dest:= (-1).S
                    rs.is_halt:=false.B
                    rob.id:=0.U
                    rob.value:= 0.U
                    rob.dest:= 0.S
                    rob.type_ := 0.S
                    rob.ready := false.B
                    val rd=Wire(UInt(32.W))
                    val r1=Wire(UInt(32.W))
                    val r2=Wire(UInt(32.W))
                    val value=Wire(UInt(32.W))
                    val temp1=WireDefault(0.U(32.W))
                    val temp2=WireDefault(0.U(32.W))
                    val has_temp1=Wire(Bool())
                    val has_temp2=Wire(Bool())
                    val executer_type=WireDefault(0.U(32.W))
                    rd:=packet(i).rd
                    r1:=packet(i).r1
                    r2:=packet(i).r2
                    // Only a prefix issues. Earlier producers can therefore be
                    // resolved in parallel with space and PC checks.
                    def producer(reg:UInt): SInt = {
                      val result=WireDefault(io.reg(reg).prod)
                      for(prev<-0 until i){
                        when(reg=/=0.U && writesReg(prev) && packet(prev).rd===reg){
                          result:=(nextTag+prev.U).zext
                        }
                      }
                      Mux(reg===0.U,(-1).S,result)
                    }
                    // Committer exposes the same-cycle CDB result in completed.
                    // Check the full tag: an earlier lane can rename a retiring slot.
                    val prod1=producer(r1(4,0))
                    val prod2=producer(r2(4,0))
                    val src1=io.robs(prod1.asUInt(robBits-1,0))
                    val src2=io.robs(prod2.asUInt(robBits-1,0))
                    has_temp1:=src1.ready && src1.id.zext===prod1
                    has_temp2:=src2.ready && src2.id.zext===prod2
                    temp1:=src1.value
                    temp2:=src2.value
                    value:=0.U(32.W)

                    val alu_id=(startALU+i.U)(aluBits-1,0)
                    val priorAlus=(0 until i).filter(j=>(i-j)%ALU_NUM==0)
                    val reserved=if(priorAlus.isEmpty) 0.U else
                      PopCount(priorAlus.map(j=> !isMem(j) && !isBranch(j)))
                    val aluFull=reserved>=io.executer_space.take(ALU_NUM).zipWithIndex
                      .map{case (space,j)=>Mux(alu_id===j.U,space,0.U)}.reduce(_|_)
                    switch (rs.type_){
                        is(OP_TYPE.OP_NONE){halt:=1.U}
                        is(OP_TYPE.OP_ADD, OP_TYPE.OP_SUB, OP_TYPE.OP_AND, OP_TYPE.OP_OR, OP_TYPE.OP_XOR,
                        OP_TYPE.OP_SLL, OP_TYPE.OP_SRL, OP_TYPE.OP_SRA, OP_TYPE.OP_SLT,OP_TYPE.OP_SLTU,
                        OP_TYPE.OP_MUL,OP_TYPE.OP_MULH,OP_TYPE.OP_MULHSU,OP_TYPE.OP_MULHU,OP_TYPE.OP_DIV,OP_TYPE.OP_DIVU,OP_TYPE.OP_REM,OP_TYPE.OP_REMU){
                            when (aluFull){//full alu
                                halt:=1.U
                            }.otherwise{
                                when (prod1=== (-1).S){
                                    rs.v1:=io.reg(r1(4,0)).value
                                }.otherwise{
                                    when (has_temp1===true.B){
                                        rs.v1:=temp1
                                    }.otherwise{
                                        rs.q1:=prod1
                                    }
                                }
                                when (prod2=== (-1).S){
                                    rs.v2:=io.reg(r2(4,0)).value
                                }.otherwise{
                                    when (has_temp2===true.B){
                                        rs.v2:=temp2
                                    }.otherwise{
                                        rs.q2:=prod2
                                    }
                                }
                                rs.dest:=rd.asSInt
                                for(j<-1 until 32){ when(rd===j.U){ prods((i+1)*32+j):=tag.zext;io.out_prod_valid(j):=true.B } }

                                executer_type:=alu_id
                                rob.id:=tag
                                rob.dest:=rd.asSInt
                                out_pc_val(i+1):=lanePC+4.U
                            }
                        }
                        is(OP_TYPE.OP_ADDI, OP_TYPE.OP_ANDI, OP_TYPE.OP_ORI, OP_TYPE.OP_XORI, OP_TYPE.OP_SLLI,
                        OP_TYPE.OP_SRLI, OP_TYPE.OP_SRAI, OP_TYPE.OP_SLTI,OP_TYPE.OP_SLTIU){
                            when (aluFull){//full alu
                                halt:=1.U
                            }.otherwise{
                                when (prod1=== (-1).S){
                                    rs.v1:=io.reg(r1(4,0)).value
                                }.otherwise{
                                    when (has_temp1===true.B){
                                        rs.v1:=temp1
                                    }.otherwise{
                                        rs.q1:=prod1
                                    }
                                }
                                rs.v2:=r2
                                rs.dest:=rd.asSInt
                                rs.is_halt:=false.B // ADDI a0,x0,255 is an ordinary instruction.
                                for(j<-1 until 32){ when(rd===j.U){ prods((i+1)*32+j):=tag.zext;io.out_prod_valid(j):=true.B } }

                                executer_type:=alu_id
                                rob.id:=tag
                                rob.dest:=rd.asSInt
                                out_pc_val(i+1):=lanePC+4.U
                            }
                        }
                        is(OP_TYPE.OP_LB, OP_TYPE.OP_LBU, OP_TYPE.OP_LH, OP_TYPE.OP_LHU, OP_TYPE.OP_LW){
                            when (earlier(isMem,i)>=io.executer_space(ALU_NUM)){
                                halt:=1.U
                            }.otherwise{
                                when (prod1=== (-1).S){
                                    rs.v1:=io.reg(r1(4,0)).value
                                }.otherwise{
                                    when (has_temp1===true.B){
                                        rs.v1:=temp1
                                    }.otherwise{
                                        rs.q1:=prod1
                                    }
                                }
                                rs.v2:=r2
                                rs.dest:=rd.asSInt
                                for(j<-1 until 32){ when(rd===j.U){ prods((i+1)*32+j):=tag.zext;io.out_prod_valid(j):=true.B } }

                                executer_type:=ALU_NUM.U//lsu
                                rob.id:=tag
                                rob.dest:=rd.asSInt
                                out_pc_val(i+1):=lanePC+4.U
                            }
                        }
                        is(OP_TYPE.OP_SB, OP_TYPE.OP_SH, OP_TYPE.OP_SW){
                            when (earlier(isMem,i)>=io.executer_space(ALU_NUM)){
                                halt:=1.U
                            }.otherwise{
                                when (prod1=== (-1).S){
                                    rs.v1:=io.reg(r1(4,0)).value
                                }.otherwise{
                                    when (has_temp1===true.B){
                                        rs.v1:=temp1
                                    }.otherwise{
                                        rs.q1:=prod1
                                    }
                                }
                                when (prod2=== (-1).S){
                                    rs.v2:=io.reg(r2(4,0)).value
                                }.otherwise{
                                    when (has_temp2===true.B){
                                        rs.v2:=temp2
                                    }.otherwise{
                                        rs.q2:=prod2
                                    }
                                }
                                rs.dest:=rd.asSInt
                                executer_type:=ALU_NUM.U//lsu
                                rob.id:=tag
                                rob.type_ := Mux(rs.type_ === OP_TYPE.OP_SB,1.S,Mux(rs.type_ === OP_TYPE.OP_SH,2.S,4.S))
                                out_pc_val(i+1):=lanePC+4.U
                            }
                        }
                        is(OP_TYPE.OP_BEQ, OP_TYPE.OP_BGE, OP_TYPE.OP_BGEU,OP_TYPE.OP_BLT, OP_TYPE.OP_BLTU, OP_TYPE.OP_BNE){
                            when (earlier(isBranch,i)>=io.executer_space(ALU_NUM+1)){//bru_full
                                halt:=1.U
                            }.otherwise{
                                when (prod1=== (-1).S){
                                    rs.v1:=io.reg(r1(4,0)).value
                                }.otherwise{
                                    when (has_temp1===true.B){
                                        rs.v1:=temp1
                                    }.otherwise{
                                        rs.q1:=prod1
                                    }
                                }
                                when (prod2=== (-1).S){
                                    rs.v2:=io.reg(r2(4,0)).value
                                }.otherwise{
                                    when (has_temp2===true.B){
                                        rs.v2:=temp2
                                    }.otherwise{
                                        rs.q2:=prod2
                                    }
                                }
                                rs.dest:=predictions(i)(0).asUInt.zext
                                val btb_applied=predictions(i)(31)
                                executer_type:=(ALU_NUM+1).U//bru
                                rob.id:=tag
                                rob.dest:=Mux(rs.dest=/=0.S,lanePC+4.U,(lanePC.asSInt+rd(12, 0).asSInt).asUInt).asSInt
                                rob.type_ := (~lanePC).asSInt
                                rob.value:=predictions(i)
                                out_pc_val(i+1):=Mux(rs.dest=/=0.S,(lanePC.asSInt+rd(12,0).asSInt).asUInt,lanePC+4.U)
                                halt := Mux(rs.dest =/= 0.S && !btb_applied, 2.U, 0.U)
                            }
                        }
                        is(OP_TYPE.OP_JAL){
                            when (aluFull){//full alu
                                halt:=1.U
                            }.otherwise{
                                rs.v1:=lanePC+4.U
                                rs.dest:=rd.asSInt
                                for(j<-1 until 32){ when(rd===j.U){ prods((i+1)*32+j):=tag.zext;io.out_prod_valid(j):=true.B } }

                                executer_type:=alu_id
                                rob.id:=tag
                                rob.dest:=rd.asSInt
                                out_pc_val(i+1):=(lanePC.asSInt+r1(20,0).asSInt).asUInt
                                val btb_applied=predictions(i)(31)
                                halt:=Mux(btb_applied,0.U,2.U)
                            }
                        }
                        is(OP_TYPE.OP_JALR){
                            when (aluFull||(prod1=/=(-1).S&&has_temp1===false.B)){//full alu or not clear rs1
                                halt:=1.U
                            }.otherwise{
                                rs.v1:=lanePC+4.U
                                rs.dest:=rd.asSInt
                                for(j<-1 until 32){ when(rd===j.U){ prods((i+1)*32+j):=tag.zext;io.out_prod_valid(j):=true.B } }

                                executer_type:=alu_id
                                rob.id:=tag
                                rob.dest:=rd.asSInt
                                val base=Mux(prod1===(-1).S,io.reg(r1(4,0)).value,temp1)
                                val target=(base+r2(11,0).asSInt.pad(32).asUInt)&"hfffffffe".U
                                out_pc_val(i+1):=target
                                io.out_jalr_valid:=true.B
                                io.out_jalr_pc:=lanePC
                                io.out_jalr_target:=target
                                // The next buffered PC is checked against this resolved
                                // target before issue, including stale BTB predictions.
                                val btb_applied=predictions(i)(31)
                                halt:=Mux(btb_applied,0.U,2.U)
                            }
                        }
                        is(OP_TYPE.OP_AUIPC){
                            when (aluFull){//full alu
                                halt:=1.U
                            }.otherwise{
                                rs.v1:=lanePC+r1
                                rs.dest:=rd.asSInt
                                for(j<-1 until 32){ when(rd===j.U){ prods((i+1)*32+j):=tag.zext;io.out_prod_valid(j):=true.B } }

                                executer_type:=alu_id
                                rob.id:=tag
                                rob.dest:=rd.asSInt
                                out_pc_val(i+1):=lanePC+4.U
                            }
                        }
                        is(OP_TYPE.OP_LUI){
                            when (aluFull){//full alu
                                halt:=1.U
                            }.otherwise{
                                rs.v1:=r1
                                rs.dest:=rd.asSInt
                                for(j<-1 until 32){ when(rd===j.U){ prods((i+1)*32+j):=tag.zext;io.out_prod_valid(j):=true.B } }

                                executer_type:=alu_id
                                rob.id:=tag
                                rob.dest:=rd.asSInt
                                out_pc_val(i+1):=lanePC+4.U
                            }
                        }
                    }
                    io.out_executer_type(i):=executer_type
                    io.out_executer_RS(i):=rs
                    io.out_ROB(i):=rob
                    when (halt=/=1.U){
                        out_num(i+1):=(i+1).U
                    }
                    when(halt===2.U){io.out_pc_val_changed:=true.B}
                    when (halt=/=0.U){
                        should_break(i+1):=true.B
                    }
                }
            }
        }
        //output and update
        io.out_valid:=out_num(issueWidth)
        l:=startingPoint+out_num(issueWidth)
        io.out_new_pc_val:=out_pc_val(issueWidth)
        nex_want:=out_pc_val(issueWidth)
        for (i<-0 until 32){
            io.out_prod(i):=prods(32*issueWidth+i)
        }
    }
    when(io.out_pc_val_changed){
      l:=0.U
      r:=0.U
    }
    when(io.clear_valid){
      l:=0.U;r:=0.U;nex_want:=io.clear_pc
      io.out_valid:=0.U;io.out_pc_val_changed:=false.B
      io.out_prod_valid.foreach(_:=false.B)
    }

}
