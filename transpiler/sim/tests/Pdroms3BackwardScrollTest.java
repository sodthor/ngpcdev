package sim.tests;

import sim.*;
import java.nio.file.*;
import java.util.*;

/** Actual backward scrollLevel -> fillLine tile writes, with an independent
 * oracle for both complete scroll planes. No renderer-average timing claim. */
public final class Pdroms3BackwardScrollTest {
    private static Map<String,Integer> symbols(Path map) throws Exception {
        var result=new HashMap<String,Integer>();
        for(String line:Files.readAllLines(map)) {
            String[] p=line.strip().split("\\s+");
            if(p.length>=3&&p[0].startsWith("_")&&p[1].equals("Int"))
                result.put(p[0].toUpperCase(Locale.ROOT),Integer.parseInt(p[2],16));
        }
        return result;
    }
    private static byte[] run(Path rom,Path map,int row,int scrollY,int seed) throws Exception {
        var symbols=symbols(map);var m=new Memory(NgpLoader.load(rom.toString()).data);
        var r=new Registers();var random=new Random(seed);r.setSR(0x800|(seed&255));
        for(int bank=0;bank<4;bank++)for(int pair=0;pair<4;pair++)r.setBankGP32(bank,pair,random.nextInt());
        r.setXIX(random.nextInt());r.setXIY(random.nextInt());r.setXIZ(random.nextInt());
        int currentRow=row+21,player=symbols.get("_PLAYER"),level=symbols.get("_LVL0_1");
        // The backward path checks the player centre at Y+12, before changing
        // scrollY. Choose an actual empty level cell, not a patched ROM asset.
        int playerY=128,x=-1,collisionRow=currentRow-((playerY+12)>>3)-1;
        for(int candidate=16;candidate<240;candidate+=8)
            if(m.readWord(level+collisionRow*64+(candidate>>3)*2)==0){x=candidate;break;}
        if(x<0)throw new AssertionError("fixture has no empty backward collision cell row="+collisionRow);
        m.writeByte(player,x);m.writeByte(player+1,playerY);
        m.writeWord(symbols.get("_CURROW"),currentRow);m.writeByte(symbols.get("_BOSS"),0);
        m.writeByte(symbols.get("_GOBACK"),1);m.writeByte(0x8035,scrollY);
        m.writeByte(0x8033,scrollY);
        int[] offsets={37,83};m.writeWord(symbols.get("_T_SCR1"),offsets[0]);m.writeWord(symbols.get("_T_SCR2"),offsets[1]);
        byte[] expected=new byte[0x1000];
        for(int i=0;i<expected.length;i++){expected[i]=(byte)random.nextInt(256);m.writeByte(0x9000+i,expected[i]&255);}
        int n=(scrollY+160)*4;
        for(int plane=0;plane<2;plane++) {
            int source=symbols.get(plane==0?"_LVL0_1":"_LVL0_0")+row*64;
            int palette=symbols.get(plane==0?"_PIPES_PALIDX1":"_EARTH0_PALIDX1");
            for(int j=0;j<32;j++) {
                int tile=m.readWord(source+2*j),t=tile&0xfff;
                int value=(tile&0xf000)|(t==0?0:(t+offsets[plane])|(m.readByte(palette+t-1)<<9));
                int at=plane*0x800+(n+j)*2;
                expected[at]=(byte)value;expected[at+1]=(byte)(value>>8);
            }
        }
        r.setXSP(0x6b00);m.writeDword(0x6b00,0x20fff0);r.setPC(symbols.get("_SCROLLLEVEL"));
        Cpu cpu=new Cpu(m,r);int steps=0;
        while(r.getPC()!=0x20fff0&&steps++<500000)cpu.step();
        if(r.getPC()!=0x20fff0||r.getXSP()!=0x6b04)throw new AssertionError("backward return/stack");
        if(m.readByte(0x8035)!=scrollY+1||m.readWord(symbols.get("_CURROW"))!=currentRow-1)
            throw new AssertionError("backward row-fill path was not executed");
        byte[] actual=new byte[expected.length];
        for(int i=0;i<actual.length;i++) {
            actual[i]=(byte)m.readByte(0x9000+i);
            if(actual[i]!=expected[i])throw new AssertionError(String.format(Locale.ROOT,
                "backward tile oracle row=%d y=%d seed=%d address=%04X expected=%02X actual=%02X",row,scrollY,seed,0x9000+i,expected[i]&255,actual[i]&255));
        }
        return actual;
    }
    public static void main(String[] args) throws Exception {
        if(args.length!=2&&args.length!=4)throw new IllegalArgumentException("ROM/map [candidate ROM/map]");
        int cases=0;
        for(int row:new int[]{19,79,234,479})for(int y:new int[]{0,8,32,64})for(int seed:new int[]{0,1,255,12345}) {
            byte[] a=run(Path.of(args[0]),Path.of(args[1]),row,y,seed);
            if(args.length==4&&!Arrays.equals(a,run(Path.of(args[2]),Path.of(args[3]),row,y,seed)))
                throw new AssertionError("backward differential");
            cases++;
        }
        System.out.println("Pdroms3BackwardScrollTest: PASS ("+cases+" cases; backward row refill and both full scroll-plane tile oracles)");
    }
}