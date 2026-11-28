package sim.tests;

import sim.*;
import java.nio.file.*;
import java.util.*;

/** Actual enemiesMove compaction with an independent ten-byte-record oracle,
 * randomized caller state and complete non-stack RAM differential. */
public final class Pdroms3EnemyCompactionTest {
    private record Result(byte[] ram,List<Integer> registers,long cycles) {}
    private static Map<String,Integer> symbols(Path map)throws Exception {
        var result=new HashMap<String,Integer>();
        for(String line:Files.readAllLines(map)) {
            String[] p=line.strip().split("\\s+");
            if(p.length>=3&&p[0].startsWith("_")&&p[1].equals("Int"))
                result.put(p[0].toUpperCase(Locale.ROOT),Integer.parseInt(p[2],16));
        }
        return result;
    }
    private static Result run(Path rom,Path map,int count,int deadMask,int seed)throws Exception {
        var s=symbols(map);var m=new Memory(NgpLoader.load(rom.toString()).data);var r=new Registers();var random=new Random(seed);
        for(int bank=0;bank<4;bank++)for(int pair=0;pair<4;pair++)r.setBankGP32(bank,pair,random.nextInt());
        r.setXIX(random.nextInt());r.setXIY(random.nextInt());r.setXIZ(random.nextInt());r.setSR(0x800|(seed&255));
        var entry=new ArrayList<Integer>();
        for(int bank=0;bank<4;bank++)for(int pair=0;pair<4;pair++)entry.add(r.getBankGP32(bank,pair));
        entry.addAll(List.of(r.getXIX(),r.getXIY(),r.getXIZ()));
        int enemy=s.get("_ENMY"),player=s.get("_PLAYER");
        int enemyStride=Pdroms3TestLayout.enemy(s),shootStride=Pdroms3TestLayout.shoot(s);
        m.writeByte(player,220);m.writeByte(player+1,140);m.writeByte(player+5,31);
        m.writeByte(s.get("_NBE"),count);m.writeByte(s.get("_BOSS"),0);m.writeByte(s.get("_LASTN"),count);
        m.writeWord(s.get("_CURROW"),20);m.writeByte(0x8035,seed&255);
        var expected=new ArrayList<byte[]>();
        for(int i=0;i<count;i++) {
            byte[] record=new byte[10];random.nextBytes(record);
            record[0]=(byte)(24+i*16);record[1]=(byte)(24+i*8);record[2]=24;
            record[5]=(byte)((deadMask&(1<<i))!=0?0:10);record[8]=0;record[9]=(byte)(3+i);
            for(int k=0;k<enemyStride;k++)m.writeByte(enemy+i*enemyStride+k,k<10?record[k]&255:0xa5);
            if(record[5]!=0){record[9]--;expected.add(record);}
        }
        r.setXSP(0x6b00);m.writeDword(0x6b00,0x20fff0);r.setPC(s.get("_ENEMIESMOVE"));var cpu=new Cpu(m,r);
        int steps=0;while(r.getPC()!=0x20fff0&&steps++<2000000)cpu.step();
        if(r.getPC()!=0x20fff0||r.getXSP()!=0x6b04)throw new AssertionError("return/stack");
        if(m.readByte(s.get("_NBE"))!=expected.size())throw new AssertionError("compacted count");
        for(int i=0;i<expected.size();i++)for(int k=0;k<10;k++)
            if(m.readByte(enemy+i*enemyStride+k)!=(expected.get(i)[k]&255))
                throw new AssertionError("record oracle count="+count+" deadMask="+deadMask+" record="+i+" byte="+k);
        var live=new ArrayList<Integer>();
        for(int bank=0;bank<4;bank++)for(int pair=0;pair<4;pair++) {
            int at=bank*4+pair;
            // Generated ABI permits XWA/XHL scratch only in the current bank.
            if(bank==0&&(pair==0||pair==3))continue;
            if(r.getBankGP32(bank,pair)!=entry.get(at))throw new AssertionError("caller bank/pair "+bank+"/"+pair);
            live.add(r.getBankGP32(bank,pair));
        }
        if(r.getXIX()!=entry.get(16)||r.getXIY()!=entry.get(17)||r.getXIZ()!=entry.get(18))throw new AssertionError("caller index lanes");
        live.addAll(List.of(r.getXIX(),r.getXIY(),r.getXIZ(),r.getXSP(),r.getSR()));
        byte[] ram=new byte[0xc000];for(int a=0;a<ram.length;a++)if(a<0x6000||a>=0x6b04)ram[a]=(byte)m.readByte(a);
        if(Boolean.getBoolean("ngpc.compareStructLayouts")) {
            // Explicit cross-layout mode: absolute global addresses and padding
            // are not comparable. Keep the record oracle and caller checks above;
            // compare semantic records, counters and complete sprite output.
            var normalized=new ArrayList<Byte>();
            for(String name:List.of("_ENMY","_SH","_PLAYER","_NBE","_NBS","_NBX","_SCORE","_LASTN","_BOSS")) {
                int size=switch(name){case "_ENMY"->160;case "_SH"->192;case "_PLAYER"->6;case "_NBS","_SCORE"->2;case "_NBX"->3;default->1;};
                for(int k=0;k<size;k++) {
                    int offset=name.equals("_ENMY")?k/10*enemyStride+k%10:name.equals("_SH")?k/6*shootStride+k%6:k;
                    normalized.add((byte)m.readByte(s.get(name)+offset));
                }
            }
            for(int at=0x8800;at<0x8d00;at++)normalized.add((byte)m.readByte(at));
            ram=new byte[normalized.size()];for(int k=0;k<ram.length;k++)ram[k]=normalized.get(k);
        }
        return new Result(ram,live,cpu.getCycles());
    }
    public static void main(String[] args)throws Exception {
        if(args.length!=4)throw new IllegalArgumentException("baseline ROM/map candidate ROM/map");
        int cases=0;long aCycles=0,bCycles=0;
        for(int count:new int[]{2,4,8})for(int mask:new int[]{0,1,3,5})for(int seed=0;seed<32;seed++) {
            if((mask&((1<<count)-1))==((1<<count)-1))continue;
            var a=run(Path.of(args[0]),Path.of(args[1]),count,mask,seed);
            var b=run(Path.of(args[2]),Path.of(args[3]),count,mask,seed);
            if(!Arrays.equals(a.ram(),b.ram())||!a.registers().equals(b.registers()))throw new AssertionError("compaction RAM/live-state differential");
            if(mask!=0){aCycles+=a.cycles();bCycles+=b.cycles();}
            cases++;
        }
        System.out.printf(Locale.ROOT,"Pdroms3EnemyCompactionTest: PASS (%d cases; ten-byte record oracle, "+(Boolean.getBoolean("ngpc.compareStructLayouts")?"normalized cross-layout state":"full non-stack RAM")+", caller banks/index/SR/stack); compaction cycles %d -> %d (%+.2f%%)%n",
            cases,aCycles,bCycles,100.0*(bCycles-aCycles)/aCycles);
    }
}