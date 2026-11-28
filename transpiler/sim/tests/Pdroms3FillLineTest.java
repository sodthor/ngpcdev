package sim.tests;

import sim.*;
import java.nio.file.*;
import java.util.*;

/** Actual fillLine ROM differential plus independent tile/palette oracle. */
public final class Pdroms3FillLineTest {
    private record Result(List<Integer> state,long cycles) {}
    private static Result run(Path rom,Path map,int row,int n,int seed) throws Exception {
        var symbols=new HashMap<String,Integer>();
        for(String line:Files.readAllLines(map)) {
            String[] p=line.strip().split("\\s+");
            if(p.length>=3&&p[0].startsWith("_")&&p[1].equals("Int"))symbols.put(p[0].toUpperCase(Locale.ROOT),Integer.parseInt(p[2],16));
        }
        var m=new Memory(NgpLoader.load(rom.toString()).data);var r=new Registers();var random=new Random(seed);
        r.setSR(0x800|(seed&255));
        for(int bank=0;bank<4;bank++)for(int pair=0;pair<4;pair++)r.setBankGP32(bank,pair,random.nextInt());
        r.setXIX(random.nextInt());r.setXIY(random.nextInt());r.setXIZ(random.nextInt());
        int[] offsets={37,83};m.writeWord(symbols.get("_T_SCR1"),offsets[0]);m.writeWord(symbols.get("_T_SCR2"),offsets[1]);
        int[][] expected=new int[2][32];
        for(int plane=0;plane<2;plane++) {
            int source=symbols.get(plane==0?"_LVL0_1":"_LVL0_0")+row*64;
            int palette=symbols.get(plane==0?"_PIPES_PALIDX1":"_EARTH0_PALIDX1");
            for(int j=0;j<32;j++) {
                int tile=m.readWord(source+2*j),t=tile&0xfff;
                expected[plane][j]=(tile&0xf000)|(t==0?0:(t+offsets[plane])|(m.readByte(palette+t-1)<<9));
            }
        }
        r.setXSP(0x6b00);m.writeDword(0x6b00,0x20fff0);m.writeWord(0x6b04,n);m.writeWord(0x6b06,row);
        r.setPC(symbols.get("_FILLLINE"));var cpu=new Cpu(m,r);
        int steps=0;while(r.getPC()!=0x20fff0&&steps++<200000)cpu.step();
        if(r.getPC()!=0x20fff0||r.getXSP()!=0x6b04)throw new AssertionError("fillLine return/stack");
        var state=new ArrayList<Integer>();
        // XWA/XHL are void-ABI scratch, all other lanes must match.
        for(int bank=0;bank<4;bank++)for(int pair=0;pair<4;pair++)if(bank!=0||pair!=0&&pair!=3)state.add(r.getBankGP32(bank,pair));
        state.addAll(List.of(r.getXIX(),r.getXIY(),r.getXIZ(),r.getXSP(),r.getSR()));
        for(int plane=0;plane<2;plane++)for(int j=0;j<32;j++) {
            int actual=m.readWord(0x9000+plane*0x800+(n+j)*2);
            if(actual!=(expected[plane][j]&0xffff))throw new AssertionError("tile oracle plane="+plane+" row="+row+" j="+j);
        }
        for(int at=0x9000;at<0xa000;at++)state.add(m.readByte(at));
        for(int at=0x6b00;at<0x6b10;at++)state.add(m.readByte(at));
        return new Result(state,cpu.getCycles());
    }
    public static void main(String[] args) throws Exception {
        if(args.length!=4)throw new IllegalArgumentException("baseline ROM/map candidate ROM/map");
        int cases=0;long beforeCycles=0,afterCycles=0;
        for(int row:new int[]{0,1,19,127,255,511})for(int n:new int[]{0,32,608,992})for(int seed:new int[]{0,1,255,12345}) {
            var before=run(Path.of(args[0]),Path.of(args[1]),row,n,seed);
            var after=run(Path.of(args[2]),Path.of(args[3]),row,n,seed);
            if(!before.state.equals(after.state))throw new AssertionError("fillLine full-state differential "+row+"/"+n+"/"+seed);
            beforeCycles+=before.cycles;afterCycles+=after.cycles;cases++;
        }
        System.out.printf("Pdroms3FillLineTest: PASS (%d cases; tile oracle, full tile RAM, caller lanes/SR/stack); mean modeled cycles %.1f -> %.1f (%+.2f%%)%n",cases,beforeCycles/(double)cases,afterCycles/(double)cases,100.0*(afterCycles-beforeCycles)/beforeCycles);
    }
}