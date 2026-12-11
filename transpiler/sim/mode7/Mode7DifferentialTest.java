package sim.mode7;

import sim.*;
import java.nio.file.*;
import java.util.*;

/** Differential allocated-renderer validation at identical cameras. */
public final class Mode7DifferentialTest {
    record Result(byte[] tiles, long cycles, int instructions) {}
    static Map<String,Integer> symbols(Path path) throws Exception {
        Map<String,Integer> out = new HashMap<>();
        for (String raw : Files.readAllLines(path)) {
            String[] p = raw.strip().split("\\s+");
            if (p.length >= 3 && p[0].startsWith("_") && p[1].equals("Int"))
                out.put(p[0], Integer.parseInt(p[2],16));
        }
        return out;
    }
    static Result run(Path root, int x, int y, int angle) throws Exception {
        return run(root, x, y, angle, false);
    }
    static Result run(Path root, int x, int y, int angle, boolean injectAtGuard) throws Exception {
        Map<String,Integer> sym = symbols(root.resolve("MODE7.map"));
        NgpLoader.NgpRom rom = NgpLoader.load(root.resolve("MODE7.ngp").toString());
        Memory mem = new Memory(rom.data);
        Registers reg = new Registers();
        Cpu cpu = new Cpu(mem,reg);
        long[] instructions = {0};
        mem.setIoDevice(new Memory.IoDevice() {
            public int read(int a) {
                if(a==0x6f82) return 0;
                if(a==0x6f87) return 1;
                if(a==0xbc) return 0;
                if(a==0x70de) return (int)instructions[0]&255;
                return -1;
            }
            public void write(int a,int v) {}
        });
        cpu.setSwiHandler((n,r,m)->true);
        NgpLoader.init(rom,mem,reg);
        int update = sym.get("_UPDATE");
        while(reg.getPC()!=update && instructions[0]<2000000) {
            if(reg.getPC()==sym.get("_SL_SOUNDINIT") || reg.getPC()==sym.get("_SL_PLAYBGM")) {
                reg.setPC(mem.readDword(reg.getXSP())&0xffffff);
                reg.setXSP(reg.getXSP()+4);
            } else { cpu.step(); instructions[0]++; }
        }
        if(reg.getPC()!=update) throw new AssertionError("boot");
        mem.writeDword(sym.get("_WORLDX"),x);
        mem.writeDword(sym.get("_WORLDY"),y);
        mem.writeWord(sym.get("_TETA"),angle);
        int ret = mem.readDword(reg.getXSP())&0xffffff;
        int stack = reg.getXSP();
        int[][] banks = new int[4][4];
        for(int b=0;b<4;b++) for(int p=0;p<4;p++) banks[b][p]=reg.getBankGP32(b,p);
        int ix=reg.getXIX(),iy=reg.getXIY(),iz=reg.getXIZ();
        long start=cpu.getCycles();
        int count=0;
        Integer guard = sym.get("_UPDATE.LBB_UPDATE_ALLOC_GGUARD");
        Integer fast = sym.get("_RENDERSCANLINEFAST");
        boolean timedInterrupts = injectAtGuard && guard == null && fast == null
            && Boolean.getBoolean("ngpc.mode7TimedInterrupts");
        int injected = 0;
        while(reg.getPC()!=ret && count<2000000) {
            if (injectAtGuard && injected < 4 && (guard != null && reg.getPC() == guard
                    || fast != null && reg.getPC() == fast
                    || timedInterrupts && count >= (injected+1)*10000)) {
                int sp = reg.getXSP();
                mem.writeWord(sp - 2, reg.getSR());
                mem.writeDword(sp - 6, reg.getPC());
                reg.setXSP(sp - 6);
                reg.setPC(sym.get("_MYVBLINTERRUPT"));
                injected++;
            }
            cpu.step();count++;
        }
        if (injectAtGuard && injected != 4) throw new AssertionError("guard interrupt coverage");
        if(reg.getPC()!=ret || reg.getXSP()!=stack+4) throw new AssertionError("return/stack");
        for(int b=0;b<4;b++) for(int p=0;p<4;p++) {
            if(b==0 && (p==0 || p==3)) continue; // declared void scratch XWA/XHL
            if(reg.getBankGP32(b,p)!=banks[b][p]) throw new AssertionError("saved bank register");
        }
        if(reg.getXIX()!=ix || reg.getXIY()!=iy || reg.getXIZ()!=iz) throw new AssertionError("saved index");
        byte[] tiles=new byte[8192];
        for(int i=0;i<tiles.length;i++) tiles[i]=(byte)mem.readByte(0xa000+i);
        return new Result(tiles,cpu.getCycles()-start,count);
    }
    public static void main(String[] args) throws Exception {
        Path before=Path.of(args[0]),after=Path.of(args[1]);
        int[][] cameras={{0,0},{1,1},{511,511},{512,512},{1023,1023},{1024,1024},
            {-1,512},{512,-1},{1025,512},{512,1025},{960,768},{512,512}};
        int checks=0;
        long oldCycles=0,newCycles=0;
        double worst=-100,best=100;
        List<int[]> states = new ArrayList<>();
        for(int[] camera:cameras) for(int angle:new int[]{0,64,128,192,256,320,384,448})
            states.add(new int[]{camera[0],camera[1],angle});
        Random random = new Random(9008);
        for(int i=0;i<128;i++) {
            int x = i%2==0 ? random.nextInt(1025) : random.nextInt(3073)-1024;
            int y = i%2==0 ? random.nextInt(1025) : random.nextInt(3073)-1024;
            states.add(new int[]{x,y,random.nextInt(512)});
        }
        int faster=0;
        for(int[] camera:states) {
            int angle=camera[2];
            Result a=run(before,camera[0],camera[1],angle),b=run(after,camera[0],camera[1],angle);
            if(!Arrays.equals(a.tiles,b.tiles)) throw new AssertionError("tile mismatch "+Arrays.toString(camera)+" angle "+angle);
            double change=100.0*(b.cycles-a.cycles)/a.cycles;
            worst=Math.max(worst,change);best=Math.min(best,change);
            if(change<0) faster++;
            oldCycles+=a.cycles;newCycles+=b.cycles;checks++;
        }
        System.out.printf("Differential: PASS (%d cameras; %d renderer executions; full 8192-byte tile RAM and saved-register/stack checks; %d cameras faster)%n",checks,2*checks,faster);
        System.out.printf("Identical-camera cycles: before=%d after=%d change=%.3f%%; per-camera change range %.3f%% to %.3f%%%n",
            oldCycles,newCycles,100.0*(newCycles-oldCycles)/oldCycles,best,worst);
        for (int angle : new int[]{0, 128, 256, 384}) {
            Result control = run(after, 512, 512, angle);
            Result interrupted = run(after, 512, 512, angle, true);
            if (!Arrays.equals(control.tiles, interrupted.tiles)) throw new AssertionError("guard interrupt tile mismatch");
        }
        System.out.println("Renderer interrupt checks: PASS (8 renderer executions; 16 VBL injections; guard or explicit timed fallback)");
    }
}
