package sim.tests;

import sim.*;
import java.nio.file.*;
import java.lang.reflect.*;
import java.util.*;

/** Seeded actual-ROM stage diagnostics. Optional -Dngpc.fullFrame=true runs
 * all six work stages and dispatches the real VBL handler periodically.
 * The wait is a modeled NOP probe, not the game's polling instruction stream. */
public final class Pdroms3LoadDiagnostic {
    static class CountCpu extends Cpu {
        long instructions;
        final Registers registers;
        boolean profiling;
        boolean interrupts;
        boolean inInterrupt;
        long deadline, interruptCycles, interruptCount;
        Memory memory;
        final Map<Integer,long[]> profile = new TreeMap<>();
        CountCpu(Memory m, Registers r) { super(m,r); registers=r;memory=m; }
        @Override public void step() {
            if(interrupts && !inInterrupt && getCycles()>=deadline) {
                deadline+=NgpcTiming.CYCLES_PER_FRAME;
                int pc=registers.getPC(),sp=registers.getXSP();long start=getCycles();
                Integer handler=Pdroms3ShootTest.symbols.get("_MYVBLINTERRUPT");
                if(handler==null)handler=Pdroms3ShootTest.symbols.get("_MYVBL");
                if(handler==null)throw new AssertionError("missing VBL handler");
                memory.writeWord(sp-2,registers.getSR());memory.writeDword(sp-6,pc);
                registers.setXSP(sp-6);registers.setPC(handler);inInterrupt=true;
                int budget=0;while(registers.getPC()!=pc && budget++<100000)step();
                if(registers.getPC()!=pc||registers.getXSP()!=sp)throw new AssertionError("VBL return");
                inInterrupt=false;interruptCycles+=getCycles()-start;interruptCount++;
            }
            int pc=registers.getPC();long before=getCycles(); instructions++;super.step();
            if(profiling) { long[] n=profile.computeIfAbsent(pc,k->new long[2]);n[0]++;n[1]+=getCycles()-before; }
        }
    }
    record Result(long[] cycles,long[] instructions,byte[][] states) {}
    @SuppressWarnings("unchecked")
    static Result run(Path rom,Path map,int enemies,int bullets) throws Exception {
        Method symbols=Pdroms3CodegenBench.class.getDeclaredMethod("symbols",Path.class);symbols.setAccessible(true);
        Pdroms3ShootTest.symbols.clear();Pdroms3ShootTest.symbols.putAll((Map<String,Integer>)symbols.invoke(null,map));
        byte[] data=NgpLoader.load(rom.toString()).data;
        if(Boolean.getBoolean("ngpc.fullFrame"))data[0xffe0]=0; // private NOP wait probe, outside measured game code
        Memory m=new Memory(data);Registers r=new Registers();r.setSR(0x800);
        CountCpu cpu=new CountCpu(m,r);Pdroms3ShootTest.memory=m;Pdroms3ShootTest.registers=r;Pdroms3ShootTest.cpu=cpu;
        Pdroms3ShootTest.call("loadGfx",0);
        boolean full=Boolean.getBoolean("ngpc.fullFrame");
        if(full)Pdroms3ShootTest.call("initLevel",0);
        int player=Pdroms3ShootTest.address("player"),enemy=Pdroms3ShootTest.address("enmy");
        int enemyStride=Pdroms3TestLayout.enemy(Pdroms3ShootTest.symbols),shootStride=Pdroms3TestLayout.shoot(Pdroms3ShootTest.symbols);
        for(int i=0;i<6;i++)m.writeByte(player+i,0);
        m.writeByte(player,80);m.writeByte(player+1,140);m.writeByte(player+5,31);
        m.writeByte(Pdroms3ShootTest.address("boss"),0);m.writeWord(Pdroms3ShootTest.address("currow"),20);
        m.writeByte(Pdroms3ShootTest.address("scr1_x"),0);m.writeByte(Pdroms3ShootTest.address("curEnmy"),0);
        m.writeByte(Pdroms3ShootTest.address("nbe"),enemies);
        for(int i=0;i<enemies;i++) {
            for(int k=0;k<enemyStride;k++)m.writeByte(enemy+enemyStride*i+k,0);
            m.writeByte(enemy+enemyStride*i,32+i*16);m.writeByte(enemy+enemyStride*i+1,32+i*8);
            m.writeByte(enemy+enemyStride*i+2,24);m.writeByte(enemy+enemyStride*i+5,10);
        }
        int shot=Pdroms3ShootTest.address("sh"),nbs=Pdroms3ShootTest.address("nbs");
        for(int bank=0;bank<2;bank++) {
            m.writeByte(nbs+bank,bullets);
            for(int i=0;i<bullets;i++) {
                int at=shot+(bank*16+i)*shootStride;
                for(int k=0;k<shootStride;k++)m.writeByte(at+k,0);
                m.writeByte(at,20+(i%8)*16);m.writeByte(at+1,100+(i/8)*8);
                m.writeByte(at+2,40);m.writeByte(at+4,bank==0?254:2);m.writeByte(at+5,1);
            }
        }
        String[] stages=full?new String[]{"shootsMove","playerMove","enemiesMove","bonusMove","scrollLevel","showSprites"}
            :new String[]{"shootsMove","enemiesMove","showSprites"};
        long[] cycles=new long[stages.length],instructions=new long[stages.length];byte[][] states=new byte[stages.length][];
        long frameStart=cpu.getCycles(),irqStart=cpu.interruptCycles;
        if(full){cpu.deadline=frameStart+NgpcTiming.CYCLES_PER_FRAME;cpu.interrupts=true;}
        for(int stage=0;stage<stages.length;stage++) {
            cpu.profile.clear();cpu.profiling=System.getProperty("ngpc.loadProfile")!=null && enemies==5 && bullets==12;
            long c=cpu.getCycles(),n=cpu.instructions;Pdroms3ShootTest.call(stages[stage]);
            cycles[stage]=cpu.getCycles()-c;instructions[stage]=cpu.instructions-n;
            if(cpu.profiling) {
                var lines=new ArrayList<String>();lines.add("pc\tinstructions\tcycles");
                for(var e:cpu.profile.entrySet())lines.add(String.format("%06X\t%d\t%d",e.getKey(),e.getValue()[0],e.getValue()[1]));
                Path prefix=Path.of(System.getProperty("ngpc.loadProfile"));Files.createDirectories(prefix);
                String label=rom.toString().contains("enabled")?"enabled":rom.toString().contains("disabled")?"disabled":"cc900";
                Files.write(prefix.resolve(label+"-"+stages[stage]+".tsv"),lines);
            }
            cpu.profiling=false;
            var bytes=new ArrayList<Byte>();
            for(String name:List.of("player","enmy","sh","nbe","nbs","nbx","score")) {
                int size=switch(name){case "player"->6;case "enmy"->enemies*10;case "sh"->192;case "nbs"->2;case "nbx"->3;case "score"->2;default->1;};
                for(int k=0;k<size;k++) {
                    int offset=name.equals("enmy")?(k/10)*enemyStride+k%10
                        :name.equals("sh")?(k/6)*shootStride+k%6:k;
                    bytes.add((byte)m.readByte(Pdroms3ShootTest.address(name)+offset));
                }
            }
            if(stage==stages.length-1)for(int at=0x8800;at<0x8d00;at++)bytes.add((byte)m.readByte(at));
            states[stage]=new byte[bytes.size()];for(int i=0;i<bytes.size();i++)states[stage][i]=bytes.get(i);
        }
        if(full) {
            long work=cpu.getCycles()-frameStart,irq=cpu.interruptCycles-irqStart;
            m.writeByte(Pdroms3ShootTest.address("VBCounter"),0);
            long waitStart=cpu.getCycles();r.setPC(0x20ffe0);
            while(m.readByte(Pdroms3ShootTest.address("VBCounter"))==0){r.setPC(0x20ffe0);cpu.step();}
            long wait=cpu.getCycles()-waitStart;
            System.err.printf(Locale.ROOT,"FRAME,%s,%d,%d,work=%d,irq=%d,wait=%d,total=%d,vbl=%d%n",
                rom,enemies,bullets,work,irq,wait,cpu.getCycles()-frameStart,cpu.interruptCount);
        }
        return new Result(cycles,instructions,states);
    }
    public static void main(String[] args) throws Exception {
        if(args.length!=4)throw new IllegalArgumentException("baseline ROM/map, candidate ROM/map required");
        System.out.println("enemies,shots_per_bank,stage,baseline_cycles,candidate_cycles,change_pct,baseline_instructions,candidate_instructions,state_equal");
        for(int enemies:new int[]{1,4,5,8})for(int bullets:new int[]{0,4,8,12,16}) {
            Result a=run(Path.of(args[0]),Path.of(args[1]),enemies,bullets);
            Result b=run(Path.of(args[2]),Path.of(args[3]),enemies,bullets);
            String[] stages=Boolean.getBoolean("ngpc.fullFrame")?new String[]{"shootsMove","playerMove","enemiesMove","bonusMove","scrollLevel","showSprites"}
                :new String[]{"shootsMove","enemiesMove","showSprites"};
            for(int i=0;i<stages.length;i++)System.out.printf(Locale.ROOT,"%d,%d,%s,%d,%d,%+.2f,%d,%d,%s%n",enemies,bullets,stages[i],
                a.cycles[i],b.cycles[i],100.0*(b.cycles[i]-a.cycles[i])/a.cycles[i],a.instructions[i],b.instructions[i],Arrays.equals(a.states[i],b.states[i]));
            for(int i=0;i<stages.length;i++)if(!Arrays.equals(a.states[i],b.states[i]))
                throw new AssertionError("stage state mismatch "+enemies+"/"+bullets+"/"+stages[i]);
        }
    }
}