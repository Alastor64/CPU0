// CPU 包使用独立的首字母大写名称，避免在 Windows 的大小写不敏感文件系统上
// 与 generate.Generate 生成目录冲突。
package CpuCore
import Config.CPUConfig._
import Op._
import CDB._
import RS._
import ROB._
import Cache._
import Decoder._
import Executer._
import Committer._
import Predictor._
import Register._
import Issuer._

import chisel3._
import chisel3.util._

import Config.CPUConfig.issueWidth

class CPU extends Module{
    val io=IO(new Bundle{
        val araddr  = Output(UInt(32.W))
        val arvalid = Output(Bool())
        val arready = Input(Bool())

        val rdata   = Input(UInt(32.W))
        val rresp   = Input(UInt(2.W))
        val rvalid  = Input(Bool())
        val rready  = Output(Bool())

        val awaddr  = Output(UInt(32.W))
        val awvalid = Output(Bool())
        val awready = Input(Bool())

        val wdata   = Output(UInt(32.W))
        val wstrb   = Output(UInt(4.W))
        val wvalid  = Output(Bool())
        val wready  = Input(Bool())

        val bresp   = Input(UInt(2.W))
        val bvalid  = Input(Bool())
        val bready  = Output(Bool())

        val flush_valid = Input(Bool())
    })
    val init = Wire(new Register())
    init.value := 0.U(32.W)
    init.prod  := -1.S
    val regs = RegInit(VecInit(Seq.fill(32)(init)))
    val pc = RegInit(init)

    val clk=RegInit(0.U(32.W))
    val halt=RegInit(false.B)
    val waiting_val=Reg(UInt(32.W))

    val flush=Wire(Bool())
    val flush_val=Wire(UInt(tagBits.W))
    val newaddr=Wire(UInt(32.W))

    def fetchBlockWordOffset(addr: UInt): UInt = {
      if(issueWidth==1) 0.U(fetchWordBits.W)
      else addr(issueWidthBits+1,2)
    }

    regs(0).value:=0.U(32.W)
    regs(0).prod:=(-1).S

    val Icache=Seq.tabulate(issueWidth) { _ =>
      Module(new Cache(iCacheOffsetBits,iCacheSets))
    }
    val Dcache=Module(new Cache(2,dCacheSets))
    val committer=Module(new Committer)
    val alus = Seq.tabulate(ALU_NUM) { i =>Module(new ALU(i))}
    val lsu=Module(new LSU)
    val bru=Module(new BRU)
    val mult  = Module(new Mult)
    val div  = Module(new Divider)
    val issuer = Module(new Issuer)
    val decoder = Module(new Decoder)
    val predictor = Module(new Predictor)

    // Prefetch owners share the existing ordered read FIFO. A prefetch does
    // not take an LSU slot or modify Cache until an actual load uses the word.
    val prefetchDepth=4
    val loadStorageWidth=math.max(2,loadConcurrency)
    val storeStorageWidth=math.max(2,storeBufferWidth)
    val loadIndexWidth=math.max(1,log2Ceil(loadConcurrency))
    val readDepth=issueWidth+loadConcurrency
    val readPtrWidth=math.max(1,log2Ceil(readDepth))
    val storeReadOwner=issueWidth+loadConcurrency
    val prefetchReadOwner=storeReadOwner+1
    val readOwnerWidth=math.max(1,log2Ceil(prefetchReadOwner+prefetchDepth))
    val read_busy=RegInit(VecInit(Seq.fill(prefetchReadOwner+prefetchDepth)(false.B)))
    val prefetch_valid=RegInit(VecInit(Seq.fill(prefetchDepth)(false.B)))
    val prefetch_addr=Reg(Vec(prefetchDepth,UInt(30.W)))
    val prefetch_data=Reg(Vec(prefetchDepth,UInt(32.W)))
    val prefetch_waiters=RegInit(VecInit(Seq.fill(prefetchDepth)(0.U(loadConcurrency.W))))
    val prefetch_next=RegInit(0.U(log2Ceil(prefetchDepth).W))
    val prefetch_hint_valid=RegInit(false.B)
    val prefetch_hint=Reg(UInt(30.W))
    val read_pending=RegInit(false.B)
    val read_addr=Reg(UInt(32.W))
    val held_owner=Reg(UInt(readOwnerWidth.W))
    val read_discard=RegInit(false.B)
    val read_owners=Reg(Vec(readDepth,UInt(readOwnerWidth.W)))
    val read_discards=RegInit(VecInit(Seq.fill(readDepth)(false.B)))
    val read_head=RegInit(0.U(readPtrWidth.W))
    val read_tail=RegInit(0.U(readPtrWidth.W))
    val read_count=RegInit(0.U(log2Ceil(readDepth+1).W))
    // Narrow load tables cannot safely hold the prefetch waiter bookkeeping
    // alongside a demand fill; retain prefetch for the original 4+ slot setup.
    val disable_prefetch=(!isPow2(readDepth) || loadConcurrency<4).B
    // Keep accepted victims until their ordered B responses. AW/W for the
    // next entry can proceed while earlier entries wait for their responses.
    val writeDepth=4
    val writePtrWidth=log2Ceil(writeDepth)
    val write_addrs=Reg(Vec(writeDepth,UInt(32.W)))
    val write_datas=Reg(Vec(writeDepth,UInt(32.W)))
    val write_masks=Reg(Vec(writeDepth,UInt(4.W)))
    val write_mmios=Reg(Vec(writeDepth,Bool()))
    val write_head=RegInit(0.U(writePtrWidth.W))
    val write_tail=RegInit(0.U(writePtrWidth.W))
    val write_send=RegInit(0.U(writePtrWidth.W))
    val write_count=RegInit(0.U(log2Ceil(writeDepth+1).W))
    val write_pending_count=RegInit(0.U(log2Ceil(writeDepth+1).W))
    val write_exit_queued=RegInit(false.B)
    val aw_sent=RegInit(false.B);val w_sent=RegInit(false.B)
    val load_valid=RegInit(VecInit(Seq.fill(loadStorageWidth)(false.B)))
    val load_returned=RegInit(VecInit(Seq.fill(loadStorageWidth)(false.B)))
    val load_stage=Reg(Vec(loadStorageWidth,UInt(2.W))) // 0 lookup, 1 R, 2 replay ready, 3 replaying
    val load_addr=Reg(Vec(loadStorageWidth,UInt(32.W)))
    val load_data=Reg(Vec(loadStorageWidth,UInt(32.W)))
    val load_dcache_active=RegInit(false.B)
    val load_dcache_slot=Reg(UInt(loadIndexWidth.W))
    val load_cancel=RegInit(false.B)
    val storePtrWidth=math.max(1,log2Ceil(storeBufferWidth))
    val store_buffer_addr=Reg(Vec(storeStorageWidth,UInt(32.W)))
    val store_buffer_value=Reg(Vec(storeStorageWidth,UInt(32.W)))
    val store_buffer_mask=Reg(Vec(storeStorageWidth,UInt(4.W)))
    val store_head=RegInit(0.U(storePtrWidth.W))
    val store_tail=RegInit(0.U(storePtrWidth.W))
    val store_count=RegInit(0.U(log2Ceil(storeBufferWidth+1).W))
    val committer_waiting=RegInit(false.B)
    val store_retire_pending=RegInit(false.B)
    val fetch_active=RegInit(false.B)
    val fetch_done=RegInit(VecInit(Seq.fill(issueWidth)(false.B)))
    val fetch_data=Reg(Vec(issueWidth,UInt(32.W)))
    val fetch_predictor=Reg(Vec(issueWidth,UInt(32.W)))
    val decode_predictor=WireInit(VecInit(Seq.fill(issueWidth)(0.U(32.W))))
    val fetch_next_pc=Reg(UInt(32.W))
    val fetch_group_num=RegInit(issueWidth.U(32.W))
    // Issuer has already dropped the queued suffix. Keep the next fetch
    // off the issue path, and suppress the obsolete group on the way in.
    val issueRedirect=RegNext(issuer.io.out_pc_val_changed && !flush && !io.flush_valid,false.B)
    val issueTarget=RegEnable(issuer.io.out_new_pc_val,issuer.io.out_pc_val_changed)
    val redirect=flush || issueRedirect || io.flush_valid
    val redirect_addr=Mux(flush || io.flush_valid,newaddr,issueTarget)

    val read_selected=WireDefault(false.B)
    val read_selected_owner=WireDefault(0.U(readOwnerWidth.W))
    val read_selected_addr=WireDefault(0.U(32.W))
    // With a free FIFO entry, present an unblocked request immediately.
    // Under backpressure the holding register preserves both owner and address.
    val read_bypass=Wire(Bool())
    val read_owner=Mux(read_pending,held_owner,read_selected_owner)
    io.arvalid:=read_pending || read_bypass
    io.araddr:=Mux(read_pending,read_addr,read_selected_addr)
    io.rready:=read_count=/=0.U
    val read_ar_fire=io.arvalid&&io.arready
    val read_r_fire=io.rvalid&&io.rready
    val write_sending=write_pending_count=/=0.U
    io.awvalid:=write_sending && !aw_sent;io.awaddr:=write_addrs(write_send)
    io.wvalid:=write_sending && !w_sent
    io.wdata:=write_datas(write_send);io.wstrb:=write_masks(write_send)
    io.bready:=write_count>write_pending_count
    val write_b_fire=io.bvalid && io.bready
    val write_send_done=write_sending && (aw_sent || io.awready) && (w_sent || io.wready)
    halt:=halt|committer.io.out_halt
    // Only the BRU can resolve a branch. A squash suppresses BRU issue,
    // so the registered redirect always names a live branch. Carry the
    // recovery PC beside that result instead of selecting it from the ROB.
    flush:=RegNext(bru.io.out_cdb.valid && bru.io.out_cdb.value(0) && !io.flush_valid,false.B)
    flush_val:=RegNext(bru.io.out_cdb.id)
    newaddr:=RegNext(bru.recoveryPC)
    clk:=clk+1.U
    val executers=alus.toSeq ++ Seq(lsu,bru)
    val cdbs=RegInit(VecInit(Seq.fill(ALU_NUM+2)(0.U.asTypeOf(new CDB))))
    for(i<-0 until ALU_NUM+2){
      cdbs(i):=executers(i).io.out_cdb
      executers(i).io.cdbs:=cdbs
      executers(i).io.clear_valid:=io.flush_valid
      executers(i).io.squash_valid:=flush
      executers(i).io.clear_id:=flush_val.zext
      executers(i).io.rs.foreach(_:=0.U.asTypeOf(new RS))
    }
    committer.io.cdbs:=cdbs
    committer.io.clear_valid:=io.flush_valid
    committer.io.store_received:=false.B
    issuer.io.restartTag:=Mux(io.flush_valid,0.U,flush_val+1.U)
    issuer.io.clear_valid:=flush || io.flush_valid
    issuer.io.clear_pc:=newaddr
    issuer.io.valid_num:=decoder.io.out_num
    issuer.io.id:=decoder.io.out_id
    issuer.io.cur_op:=decoder.io.out_op
    issuer.io.predictor_result:=decode_predictor
    issuer.io.robs:=committer.io.out_robs
    issuer.io.committer_space:=(ROBWidth-1).U-(committer.io.out_r-committer.io.out_l)
    for(i<-0 until ALU_NUM+2){issuer.io.executer_space(i):=executers(i).io.out_space}
    // The retiring producer is still visible in completed this cycle.
    // Tagged reads therefore get its value through the ROB, and untagged
    // reads can use the registered file without a second commit bypass.
    issuer.io.reg:=regs
    decoder.io.clear_valid:=redirect
    decoder.io.valid_num:=0.U
    decoder.io.id.foreach(_:=0.U);decoder.io.opcode.foreach(_:=0.U)
    predictor.io.uvalid:=RegNext(committer.io.out_predictor_valid,false.B)
    predictor.io.uaddr:=RegNext(committer.io.out_predictor_addr)
    predictor.io.ures:=RegNext(committer.io.out_predictor_res)
    mult.io.a:=0.U;mult.io.b:=0.U;mult.io.op:=false.B;mult.io.valid:=0.U
    div.io.a:=0.U;div.io.b:=0.U;div.io.op:=false.B;div.io.valid:=0.U
    mult.io.clear_valid:=io.flush_valid;div.io.clear_valid:=io.flush_valid
    lsu.lsuIO.store_hint:=committer.io.out_store_hint
    lsu.lsuIO.l:=committer.io.out_l;lsu.lsuIO.live:=committer.io.out_live;lsu.lsuIO.robs:=committer.io.out_stores
    lsu.lsuIO.addr_received:=false.B;lsu.lsuIO.addr_received_id:=0.U
    val store_view_valid=Wire(Vec(storeBufferWidth,Bool()))
    val store_view_addr=Wire(Vec(storeBufferWidth,UInt(32.W)))
    val store_view_value=Wire(Vec(storeBufferWidth,UInt(32.W)))
    val store_view_mask=Wire(Vec(storeBufferWidth,UInt(4.W)))
    for(i<-0 until storeBufferWidth){
      val raw_index=store_head+&i.U
      val index=Wire(UInt(storePtrWidth.W))
      index:=Mux(raw_index>=storeBufferWidth.U,raw_index-storeBufferWidth.U,raw_index)
      store_view_valid(i):=i.U<store_count
      store_view_addr(i):=store_buffer_addr(index)
      store_view_value(i):=store_buffer_value(index)
      store_view_mask(i):=store_buffer_mask(index)
      lsu.lsuIO.store_valid(i):=store_view_valid(i)
      lsu.lsuIO.store_addr(i):=store_view_addr(i)
      lsu.lsuIO.store_value(i):=store_view_value(i)
      lsu.lsuIO.store_mask(i):=store_view_mask(i)
    }
    val store_head_hazard=VecInit((0 until loadConcurrency).map{load=>
      load_valid(load) && VecInit((0 until 4).map{byte=>
        store_buffer_mask(store_head)(byte) &&
          ((store_buffer_addr(store_head)+byte.U)&"hfffffffc".U)===(load_addr(load)&"hfffffffc".U)
      }).asUInt.orR
    }).asUInt.orR
    val store_complete=Dcache.io.out_done && committer_waiting
    val store_pop=(store_complete || store_retire_pending) && !store_head_hazard
    val store_push=committer.io.out_store_valid && committer.io.out_store_addr=/="h80000000".U &&
      (store_count<storeBufferWidth.U || store_pop) && !flush && !io.flush_valid
    for(cache<-Icache.toSeq :+ Dcache){
      cache.io.load_valid:=false.B;cache.io.store_valid:=false.B;cache.io.need_load:=true.B
      cache.io.addr:=0.U;cache.io.wdata:=0.U;cache.io.wmask:=0.U
      cache.io.new_valid:=false.B;cache.io.new_data:=io.rdata
      cache.io.store_received:=false.B;cache.io.clear_status:=false.B
    }

    // Route a lane to its nth slot using the number of earlier requests.
    // The ALUs are striped across lanes and each accepts at most one here.
    val num=issuer.io.out_valid
    for (unit<-0 until ALU_NUM+2){
      val targets=issuer.io.out_executer_type.map(_===unit.U)
      val accepted=(0 until issueWidth).map(i=>issuer.io.out_fired(i) && targets(i))
      val ports=if(unit<ALU_NUM) (issueWidth+ALU_NUM-1)/ALU_NUM else issueWidth
      executers(unit).io.valid_num:=PopCount(accepted)
      for(port<-0 until ports){
        val pick=(0 until issueWidth).map{i=>
          val offset=if(i==0) 0.U else PopCount(targets.take(i))
          targets(i) && offset===port.U
        }
        executers(unit).io.rs(port):=Mux1H(pick,issuer.io.out_executer_RS)
      }
    }
    committer.io.valid_num:=num
    committer.io.in_robs:=issuer.io.out_ROB

    // Architectural writeback and rename must not clear a younger producer.
    for(i<-1 until 32){
      when(issuer.io.out_prod_valid(i)){regs(i).prod:=issuer.io.out_prod(i)}
      for(lane<-0 until issueWidth){
        when(committer.io.out_reg_valid(lane) && committer.io.out_reg_id(lane)===i.U){
          regs(i).value:=committer.io.out_reg_val(lane)
          when(regs(i).prod.asUInt===committer.io.out_reg_prod(lane) && !issuer.io.out_prod_valid(i)){regs(i).prod:=(-1).S}
        }
      }
    }
                //handling executer output
                //mult,div
                val mult_used=Wire(Vec(ALU_NUM+1,Bool()))
                val div_used=Wire(Vec(ALU_NUM+1,Bool()))
                mult_used(0):=false.B
                div_used(0):=false.B
                for(i<-0 until ALU_NUM){
                    alus(i).aluIO.mult_valid:=mult.io.ready
                    alus(i).aluIO.mult_res:=mult.io.c
                    alus(i).aluIO.mult_low_nonzero:=mult.io.low_nonzero
                    alus(i).aluIO.mult_received:=mult.io.received
                    alus(i).aluIO.div_valid:=div.io.ready
                    alus(i).aluIO.div_res:=div.io.c
                    alus(i).aluIO.div_received:=div.io.received

                    mult_used(i+1):=mult_used(i)
                    div_used(i+1):=div_used(i)
                    when (alus(i).aluIO.out_mult_valid===true.B&&mult_used(i)===false.B){
                        mult.io.a:=alus(i).aluIO.out_mult_a
                        mult.io.b:=alus(i).aluIO.out_mult_b
                        mult.io.op:=alus(i).aluIO.out_mult_op
                        mult.io.valid:=(i+1).U
                        mult_used(i+1):=true.B
                    }
                    when (alus(i).aluIO.out_div_valid===true.B&&div_used(i)===false.B){
                        div.io.a:=alus(i).aluIO.out_div_a
                        div.io.b:=alus(i).aluIO.out_div_b
                        div.io.op:=alus(i).aluIO.out_div_op
                        div.io.valid:=(i+1).U
                        div_used(i+1):=true.B
                    }
                }


    // Predict direction and target at fetch, then carry metadata with the group.
    val fetch_space=issuer.io.out_space>=issueWidth.U
    val all_hits=VecInit((0 until issueWidth).map(i=>fetch_done(i)||Icache(i).io.out_hit)).asUInt.andR
    val fetch_complete=fetch_active && all_hits && !redirect && fetch_space
    // Redirect cancels the old lookup in every bank. Query the target at
    // the same edge, with exactly the same PC used for BTB and bank selection.
    val fetch_start = !halt && !io.flush_valid && Icache.map(_.io.out_ready).reduce(_ && _) &&
      (redirect || (fetch_space && (!fetch_active || fetch_complete)))
    // An active group can start its successor only when it completes.
    // Present the next PC early and gate the request, not the adders.
    val fetch_pc=Mux(redirect,redirect_addr,Mux(fetch_active,fetch_next_pc,pc.value))
    val btb_applied=Wire(Vec(issueWidth,Bool()))
    for(i<-0 until issueWidth){
      predictor.io.qaddrs(i):=fetch_pc+(4*i).U
      btb_applied(i):=predictor.io.btb_hit(i) &&
        (predictor.io.btb_unconditional(i) || predictor.io.out(i)(0))
      predictor.io.btb_write_valid(i):=false.B
      predictor.io.btb_write_addr(i):=0.U
      predictor.io.btb_write_target(i):=0.U
      predictor.io.btb_write_unconditional(i):=false.B
    }
    val btb_hit=btb_applied.asUInt.orR
    val btb_lane=PriorityEncoder(btb_applied.asUInt)
    val btb_next_pc=Mux(btb_hit,predictor.io.btb_target(btb_lane),fetch_pc+(4*issueWidth).U)
    val btb_group_num=Mux(btb_hit,btb_lane.pad(32)+1.U,issueWidth.U(32.W))
    for(i<-0 until issueWidth){
      when(fetch_active && Icache(i).io.out_hit){fetch_done(i):=true.B;fetch_data(i):=Icache(i).io.out_rdata}
    }
    locally {
      val pcWordOffset=fetchBlockWordOffset(pc.value)
      for(start<-0 until issueWidth){when(pcWordOffset===start.U){
        for(i<-0 until issueWidth){
          val bank=(start+i)%issueWidth
          decoder.io.id(i):=pc.value+(4*i).U
          decoder.io.opcode(i):=Mux(fetch_done(bank),fetch_data(bank),Icache(bank).io.out_rdata)
          decode_predictor(i):=fetch_predictor(bank)
        }
      }}
    }
    when(fetch_complete){
      decoder.io.valid_num:=fetch_group_num
      pc.value:=fetch_next_pc
      fetch_active:=false.B
    }
    // B and J targets are static in the instruction encoding. Allocation may be
    // speculative, but a matching PC always installs the same architectural target.
    for(i<-0 until issueWidth){
      val op=decoder.io.opcode(i)
      val instruction_pc=decoder.io.id(i)
      val is_conditional=op(6,0)==="b1100011".U
      val is_jal=op(6,0)==="b1101111".U
      val b_imm=Cat(Fill(19,op(31)),op(31),op(7),op(30,25),op(11,8),0.U(1.W))
      val j_imm=Cat(Fill(11,op(31)),op(31),op(19,12),op(20),op(30,21),0.U(1.W))
      predictor.io.btb_write_valid(i):=fetch_complete && i.U<fetch_group_num && (is_conditional || is_jal)
      predictor.io.btb_write_addr(i):=instruction_pc
      predictor.io.btb_write_target(i):=instruction_pc+Mux(is_jal,j_imm,b_imm)
      predictor.io.btb_write_unconditional(i):=is_jal
    }
    // Stage the indirect update before arbitrating for the shared BTB port.
    val jalrWrite=RegNext(issuer.io.out_jalr_valid && !flush && !io.flush_valid,false.B)
    val jalrPC=RegNext(issuer.io.out_jalr_pc)
    val jalrDest=RegNext(issuer.io.out_jalr_target)
    when(jalrWrite && !io.flush_valid){
      predictor.io.btb_write_valid(0):=true.B
      predictor.io.btb_write_addr(0):=jalrPC
      predictor.io.btb_write_target(0):=jalrDest
      predictor.io.btb_write_unconditional(0):=true.B
    }
    when(fetch_start){
      fetch_active:=true.B
      fetch_next_pc:=btb_next_pc
      fetch_group_num:=btb_group_num
      val fetchWordOffset=fetchBlockWordOffset(fetch_pc)
      for(start<-0 until issueWidth){when(fetchWordOffset===start.U){
        for(i<-0 until issueWidth){
          val bank=(start+i)%issueWidth
          fetch_predictor(bank):=Cat(btb_applied(i),predictor.io.out(i)(30,0))
        }
      }}
      fetch_done.foreach(_:=false.B)
    }
    if(issueWidth==1){
      Icache(0).io.addr:=fetch_pc
      Icache(0).io.load_valid:=fetch_start
    }else{
      val fetchWordOffset=fetchBlockWordOffset(fetch_pc)
      for(bank<-0 until issueWidth){
        val crosses=bank.U(issueWidthBits.W)<fetchWordOffset
        val block=fetch_pc(31,issueWidthBits+2)+crosses
        Icache(bank).io.addr:=Cat(block,bank.U(issueWidthBits.W),fetch_pc(1,0))
        Icache(bank).io.load_valid:=fetch_start
      }
    }

    // Snoop the registered FIFO insertion. At the enqueue edge the store
    // has not touched SRAM yet and the LSU already forwards its live ROB
    // bytes. Invalidate before the FIFO can write the cache, including any
    // prefetch reserved concurrently with that insertion.
    val snoopValid=RegNext(store_push,false.B)
    val snoopWord=RegNext(committer.io.out_store_addr(31,2))
    val prefetch_busy=VecInit((0 until prefetchDepth).map(i=>read_busy(prefetchReadOwner+i)))
    val prefetch_invalidate=VecInit((0 until prefetchDepth).map{i=>
      (snoopValid && snoopWord===prefetch_addr(i)) ||
        (Dcache.io.out_wvalid && Dcache.io.out_waddr(31,2)===prefetch_addr(i))
    })
    val demand_lookup=load_dcache_active && load_stage(load_dcache_slot)===0.U
    val prefetch_matches=VecInit((0 until prefetchDepth).map{i=>
      demand_lookup && prefetch_valid(i) && !prefetch_invalidate(i) &&
        prefetch_addr(i)===Dcache.io.out_addr(31,2)
    })
    val buffered=prefetch_matches.asUInt & ~prefetch_busy.asUInt
    val pending=prefetch_matches.asUInt & prefetch_busy.asUInt
    val prefetch_hit=buffered.orR
    when(prefetch_hit){
      // Only a load miss consumes the data. Cache hits still use SRAM.
      Dcache.io.need_load:=false.B
      Dcache.io.new_data:=Mux1H(buffered,prefetch_data)
    }

    // Replay reuses the existing Cache allocation and dirty-writeback path.
    load_cancel:=false.B
    when(load_cancel){Dcache.io.clear_status:=true.B}
    when(load_dcache_active && load_stage(load_dcache_slot)===3.U){
      Dcache.io.need_load:=false.B
      val replay_bytes=Wire(Vec(4,UInt(8.W)))
      for(byte<-0 until 4){replay_bytes(byte):=load_data(load_dcache_slot)(8*byte+7,8*byte)}
      // Committed stores are older than the replaying load. Apply them in FIFO
      // age order so the youngest store wins each byte of the old memory word.
      for(k<-0 until storeBufferWidth){
        for(byte<-0 until 4){
          val byte_addr=store_view_addr(k)+byte.U
          when(store_view_valid(k) && store_view_mask(k)(byte) &&
            (byte_addr&"hfffffffc".U)===(load_addr(load_dcache_slot)&"hfffffffc".U)){
            replay_bytes(byte_addr(1,0)):=store_view_value(k)(8*byte+7,8*byte)
          }
        }
      }
      Dcache.io.new_data:=replay_bytes.asUInt
    }
    val replay_slots=WireInit(VecInit((0 until loadConcurrency).map{i=>
      load_valid(i)&&load_stage(i)===2.U
    }))
    val replay_slot=PriorityEncoder(replay_slots.asUInt)
    val cache_response=Dcache.io.out_done && !committer_waiting && load_dcache_active &&
      !load_returned(load_dcache_slot)
    val replay_available= !committer_waiting && Dcache.io.out_ready && !flush && !io.flush_valid &&
      replay_slots.asUInt.orR && !load_returned(replay_slot)
    val replay_response=replay_available && !cache_response
    when(Dcache.io.out_done){
      when(committer_waiting){
        committer_waiting:=false.B
        when(store_head_hazard){store_retire_pending:=true.B}
      }.elsewhen(load_dcache_active){
        load_valid(load_dcache_slot):=false.B
        load_dcache_active:=false.B
      }
    }
    // A new query may follow a load hit immediately; its active assignment must
    // take priority over the completing query above.
    // Start pending loads while committed stores still have buffering space.
    // A full store FIFO drains first so retirement can continue.
    val drainStore= !store_retire_pending && store_count=/=0.U &&
      (!lsu.lsuIO.out_valid || store_count===storeBufferWidth.U)
    val candidateAddr=Mux(replay_slots.asUInt.orR,load_addr(replay_slot),
      Mux(drainStore,store_buffer_addr(store_head),lsu.lsuIO.out_addr))
    Dcache.io.addr:=Cat(candidateAddr(31,2),0.U(2.W))
    when(!committer_waiting && Dcache.io.out_ready && !flush && !io.flush_valid){
      when(replay_slots.asUInt.orR){
        Dcache.io.load_valid:=true.B
        load_dcache_active:=true.B
        load_dcache_slot:=replay_slot
        load_stage(replay_slot):=3.U
        when(replay_response){
          load_returned(replay_slot):=true.B
        }
      }.elsewhen(drainStore){
        Dcache.io.store_valid:=true.B
        Dcache.io.wdata:=store_buffer_value(store_head) << Cat(store_buffer_addr(store_head)(1,0),0.U(3.W))
        Dcache.io.wmask:=store_buffer_mask(store_head) << store_buffer_addr(store_head)(1,0)
        committer_waiting:=true.B
      }.elsewhen(lsu.lsuIO.out_valid){
        Dcache.io.load_valid:=true.B
        load_valid(lsu.lsuIO.out_id):=true.B
        load_returned(lsu.lsuIO.out_id):=false.B
        load_stage(lsu.lsuIO.out_id):=0.U
        load_addr(lsu.lsuIO.out_id):=lsu.lsuIO.out_addr
        load_dcache_active:=true.B
        load_dcache_slot:=lsu.lsuIO.out_id
        lsu.lsuIO.addr_received:=true.B
        lsu.lsuIO.addr_received_id:=lsu.lsuIO.out_id
      }
    }

    // Committed entries survive redirects. Normal-store ACK means FIFO push;
    // only the final MMIO B response acknowledges the exit store separately.
    when(store_push){
      committer.io.store_received:=true.B
      store_buffer_addr(store_tail):=committer.io.out_store_addr
      store_buffer_value(store_tail):=committer.io.out_store_value
      store_buffer_mask(store_tail):=committer.io.out_store_mask
      store_tail:=Mux(store_tail===(storeBufferWidth-1).U,0.U,store_tail+1.U)
    }
    when(store_pop){
      store_head:=Mux(store_head===(storeBufferWidth-1).U,0.U,store_head+1.U)
      store_retire_pending:=false.B
    }
    when(store_push=/=store_pop){
      store_count:=Mux(store_push,store_count+1.U,store_count-1.U)
    }

    // AXI-Lite responses return in AR order and name their original requester.
    for(i<-0 until issueWidth){
      Icache(i).io.new_valid:=read_r_fire && read_owners(read_head)===i.U &&
        !read_discards(read_head) && !redirect
    }
    val returning_owner=read_owners(read_head)
    Dcache.io.new_valid:=(read_r_fire && returning_owner===storeReadOwner.U) || prefetch_hit
    val joined_return=WireDefault(0.U(loadConcurrency.W))
    val prefetch_join=pending.orR && Dcache.io.out_neednew
    for(i<-0 until prefetchDepth){
      val returning=read_r_fire && returning_owner===(prefetchReadOwner+i).U
      val joining=prefetch_join && pending(i)
      val waiters=prefetch_waiters(i) | Mux(joining,UIntToOH(load_dcache_slot,loadConcurrency),0.U)
      when(joining){
        // AR is already reserved. Leave Cache just as for an ordinary load miss.
        load_stage(load_dcache_slot):=1.U
        load_dcache_active:=false.B
        load_cancel:=true.B
        prefetch_waiters(i):=waiters
      }
      when(returning){
        // Include a miss joining on the return cycle. An invalidation prevents
        // future joins but cannot revoke a load that has already claimed its R.
        joined_return:=waiters
        prefetch_waiters(i):=0.U
        prefetch_data(i):=io.rdata
      }
      when(prefetch_invalidate(i) || buffered(i) || (returning && waiters.orR)){
        prefetch_valid(i):=false.B
      }
    }
    val load_returns=VecInit((0 until loadConcurrency).map{i=>
      joined_return(i) || (read_r_fire && returning_owner===(issueWidth+i).U &&
        load_valid(i) && load_stage(i)===1.U)
    })
    // Compute all response candidates independently. The cache wins over
    // replay and the AXI bus. Report availability before selecting the data.
    val early_slot=PriorityEncoder(load_returns.asUInt)
    val bus_available=load_returns.asUInt.orR && !load_returned(early_slot)
    def aligned(data:UInt,slot:UInt):UInt=data >> Cat(load_addr(slot)(1,0),0.U(3.W))
    lsu.lsuIO.addr_valid:=cache_response || replay_available || bus_available
    lsu.lsuIO.addr_id:=Mux(cache_response,load_dcache_slot,Mux(replay_available,replay_slot,early_slot))
    lsu.lsuIO.addr_value:=Mux(cache_response,aligned(Dcache.io.out_rdata,load_dcache_slot),
      Mux(replay_available,aligned(load_data(replay_slot),replay_slot),aligned(io.rdata,early_slot)))
    for(i<-0 until loadConcurrency){
      when(load_returns(i)){
        load_data(i):=io.rdata
        load_stage(i):=2.U
        // One LSU port. Other loads sharing this R complete during replay.
        when(early_slot===i.U && !cache_response && !replay_available && !load_returned(i)){
          load_returned(i):=true.B
        }
      }
    }

    // Redirects only discard instruction reads. Loads drain to their LSU slots.
    when(redirect){
      read_discards.foreach(_:=true.B)
      when(read_pending && read_owner<issueWidth.U){read_discard:=true.B}
    }
    when(read_ar_fire){
      read_owners(read_tail):=read_owner
      read_discards(read_tail):=(read_pending && read_discard) || (redirect && read_owner<issueWidth.U)
      read_tail:=Mux(read_tail===(readDepth-1).U,0.U,read_tail+1.U)
      read_pending:=false.B
    }
    when(read_r_fire){
      read_busy(read_owners(read_head)):=false.B
      read_head:=Mux(read_head===(readDepth-1).U,0.U,read_head+1.U)
    }
    when(read_ar_fire=/=read_r_fire){
      read_count:=Mux(read_ar_fire,read_count+1.U,read_count-1.U)
    }

    // D-cache first, then the lowest numbered I-cache bank. Each load slot has
    // its own busy bit, so independent D-cache misses can share the read FIFO.
    val prefetch_available= ~prefetch_busy.asUInt
    val prefetch_slot=Mux(prefetch_busy(prefetch_next),PriorityEncoder(prefetch_available),prefetch_next)
    val duplicate_hint=VecInit((0 until prefetchDepth).map{i=>
      (prefetch_valid(i) || prefetch_busy(i)) && prefetch_addr(i)===prefetch_hint
    }).asUInt.orR || VecInit((0 until loadConcurrency).map{i=>
      load_valid(i) && load_addr(i)(31,2)===prefetch_hint
    }).asUInt.orR
    val stored_hint=VecInit((0 until storeBufferWidth).map{i=>
      store_view_valid(i) && store_view_addr(i)(31,2)===prefetch_hint
    }).asUInt.orR
    when(duplicate_hint){prefetch_hint_valid:=false.B}
    // The demand selectors below override this hint. A prefetch uses the same
    // read credits, writeback interlock and stable AR register as a demand.
    when(!disable_prefetch && prefetch_hint_valid && !prefetch_busy.asUInt.andR && !duplicate_hint &&
      !stored_hint && !redirect){
      read_selected:=true.B
      read_selected_owner:=prefetchReadOwner.U+prefetch_slot
      read_selected_addr:=Cat(prefetch_hint,0.U(2.W))
    }
    for(i<-(issueWidth-1) to 0 by -1){
      when(fetch_active && Icache(i).io.out_neednew && !read_busy(i) && !redirect){
        read_selected:=true.B
        read_selected_owner:=i.U
        read_selected_addr:=Icache(i).io.out_addr
      }
    }
    val load_read_owner=Wire(UInt(readOwnerWidth.W))
    load_read_owner:=issueWidth.U(readOwnerWidth.W)+load_dcache_slot
    when(demand_lookup && Dcache.io.out_neednew && !prefetch_matches.asUInt.orR &&
      !read_busy(load_read_owner)){
      read_selected:=true.B
      read_selected_owner:=load_read_owner
      read_selected_addr:=Dcache.io.out_addr
    }
    when(committer_waiting && Dcache.io.out_neednew && !read_busy(storeReadOwner)){
      read_selected:=true.B
      read_selected_owner:=storeReadOwner.U
      read_selected_addr:=Dcache.io.out_addr
    }

    // Reserving AR also reserves a credit. A load miss leaves Cache waiting only
    // after its address is safely held; replay later installs the returned word.
    val read_credit_available=(read_count+&read_pending.asUInt)<readDepth.U || read_r_fire
    val readBlockedByWrite=VecInit((0 until writeDepth).map{i=>
      (i.U(writePtrWidth.W)-write_head)<write_count &&
        read_selected_addr(31,2)===write_addrs(i)(31,2)
    }).asUInt.orR || (Dcache.io.out_wvalid &&
      read_selected_addr(31,2)===Dcache.io.out_waddr(31,2))
    val eligible_read=read_selected && !readBlockedByWrite
    read_bypass:=read_count<readDepth.U && eligible_read
    when((!read_pending || read_ar_fire) && read_credit_available && eligible_read){
      // If the old AR fired or the credit came from R this cycle, retain the
      // new address. Only a direct handshake needs no holding register.
      read_pending:=read_pending || !read_ar_fire
      read_addr:=read_selected_addr
      held_owner:=read_selected_owner
      read_discard:=false.B
      read_busy(read_selected_owner):=true.B
      when(read_selected_owner>=prefetchReadOwner.U){
        prefetch_addr(prefetch_slot):=prefetch_hint
        prefetch_valid(prefetch_slot):=true.B
        prefetch_next:=prefetch_slot+1.U
        prefetch_hint_valid:=false.B
      }
      when(demand_lookup && read_selected_owner===load_read_owner){
        load_stage(load_dcache_slot):=1.U
        load_dcache_active:=false.B
        load_cancel:=true.B
      }
    }

    // Continue a stream on a demand miss or on use of a prefetched word.
    when(demand_lookup && (Dcache.io.out_neednew || prefetch_hit)){
      prefetch_hint:=Dcache.io.out_addr(31,2)+2.U
      prefetch_hint_valid:=Dcache.io.out_addr<"h0ffffff8".U
    }

    // MMIO is queued only once and retires only on its own ordered B response.
    val write_push=WireDefault(false.B)
    when(write_count<writeDepth.U || write_b_fire){
      when(Dcache.io.out_wvalid){
        write_push:=true.B
        write_addrs(write_tail):=Dcache.io.out_waddr
        write_datas(write_tail):=Dcache.io.out_wdata
        write_masks(write_tail):=15.U;write_mmios(write_tail):=false.B
        Dcache.io.store_received:=true.B
      }.elsewhen(committer.io.out_store_valid && committer.io.out_store_addr==="h80000000".U &&
        !write_exit_queued && !committer_waiting && !load_valid.asUInt.orR &&
        store_count===0.U && !flush && !io.flush_valid){
        write_push:=true.B
        write_addrs(write_tail):=committer.io.out_store_addr
        write_datas(write_tail):=committer.io.out_store_value
        write_masks(write_tail):=committer.io.out_store_mask
        write_mmios(write_tail):=true.B;write_exit_queued:=true.B
      }
    }
    when(write_push){write_tail:=write_tail+1.U}
    when(io.awvalid && io.awready){aw_sent:=true.B}
    when(io.wvalid && io.wready){w_sent:=true.B}
    when(write_send_done){
      write_send:=write_send+1.U;aw_sent:=false.B;w_sent:=false.B
    }
    when(write_b_fire){
      write_head:=write_head+1.U
      when(write_mmios(write_head)){
        committer.io.store_received:=true.B;halt:=true.B;write_exit_queued:=false.B
      }
    }
    when(write_push=/=write_b_fire){write_count:=Mux(write_push,write_count+1.U,write_count-1.U)}
    when(write_push=/=write_send_done){
      write_pending_count:=Mux(write_push,write_pending_count+1.U,write_pending_count-1.U)
    }

    when(redirect){
      pc.value:=redirect_addr
      fetch_active:=fetch_start;fetch_done.foreach(_:=false.B)
      Icache.foreach(_.io.clear_status:=true.B)
    }
    when(flush){
      // Select the youngest surviving writer using the allocated destination.
      // A retiring winner has no younger surviving producer. Clear that tag
      // after priority selection so writeback cannot delay the encoder.
      val head=committer.io.out_l
      val entries=committer.io.out_stores
      val writing=VecInit((0 until ROBWidth).map{slot=>
        (0 until issueWidth).map(i=>
          committer.io.out_reg_valid(i) && ringIndex(head,i.U)===slot.U).reduce(_||_)
      }).asUInt
      val keep=VecInit((0 until ROBWidth).map { slot =>
        val rb=entries(slot)
        committer.io.out_live(slot) && !older(flush_val,rb.id) && rb.type_ === 0.S
      }).asUInt
      val prefix=VecInit((0 until ROBWidth).map(j=>j.U<head)).asUInt
      for(reg<-1 until 32){
        val hits=keep & VecInit(entries.map(_.dest===reg.S)).asUInt
        val wrapped=hits & prefix
        def youngest(mask:UInt)=Reverse(PriorityEncoderOH(Reverse(mask)))
        val pick=Mux(wrapped.orR,youngest(wrapped),youngest(hits))
        val active=hits.orR && !(pick & writing).orR
        regs(reg).prod:=Mux(active,Mux1H(pick,entries.map(_.id)).zext,(-1).S)
      }
    }
    when(io.flush_valid){
      cdbs.foreach(_:=0.U.asTypeOf(new CDB))
      for(i<-0 until 32){regs(i).prod:=(-1).S}
    }
}
