package sim.tests;

import sim.*;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/** enemiesMove cycle bench + randomized differential (LLVM or CC900 maps).
 *  bench  : Pdroms3EnemiesMoveBench bench rom map [rom map ...]   (first column is the reference)
 *  diff   : Pdroms3EnemiesMoveBench diff baseRom baseMap candRom candMap [cases]
 *           (same struct layout required: full non-stack RAM + callee-saved registers)
 *  profile: Pdroms3EnemiesMoveBench profile rom map scenario n   (per-label/callee cycles)
 *  -Dwatch=ADDR prints writes to one address. */
public final class Pdroms3EnemiesMoveBench {
    static Map<String,Integer> symbols(Path map) throws Exception {
        var s=new HashMap<String,Integer>();
        Pattern cc=Pattern.compile("^\\s+(_\\w+)\\s+([0-9A-Fa-f]{4,6})\\s+f_\\w+.*");
        for(String line:Files.readAllLines(map)) {
            String[] p=line.strip().split("\\s+");
            if(p.length>=3&&p[0].startsWith("_")&&p[1].equals("Int")) s.put(p[0].toUpperCase(Locale.ROOT),Integer.parseInt(p[2],16));
            else { Matcher m=cc.matcher(line); if(m.matches()) s.put(m.group(1).toUpperCase(Locale.ROOT),Integer.parseInt(m.group(2),16)); }
        }
        return s;
    }
    static final class Run {
        final Map<String,Integer> s; final Memory m; final Registers r; final Cpu cpu; final int stride, shootStride;
        Run(String rom,Map<String,Integer> s) throws Exception {
            this.s=s;
            final int watch=Integer.getInteger("watch",-1);
            final Registers rr=new Registers();
            m=new Memory(NgpLoader.load(rom).data){ @Override public void writeByte(int a,int v){ if((a&0xffffff)==watch) System.out.printf("write %04X=%02X pc=%06X%n",a,v&255,rr.getPC()); super.writeByte(a,v);} };
            r=rr; r.setSR(0x0800); cpu=new Cpu(m,r);
            stride=s.getOrDefault("_TEST_ENEMY_STRIDE",10); shootStride=s.getOrDefault("_TEST_SHOOT_STRIDE",6);
        }
        int a(String n){ Integer v=s.get("_"+n.toUpperCase(Locale.ROOT)); if(v==null) throw new IllegalArgumentException(n); return v; }
        long call(String name){
            r.setXSP(0x6b00); m.writeDword(0x6b00,0x20fff0); r.setPC(a(name));
            long c0=cpu.getCycles(); int steps=0;
            while(r.getPC()!=0x20fff0&&steps++<5000000) cpu.step();
            if(r.getPC()!=0x20fff0||r.getXSP()!=0x6b04) throw new AssertionError("call "+name);
            return cpu.getCycles()-c0;
        }
        void enemy(int i,int x,int y,int tempo,int power,int speed,int life,int idx,int type,int wait){
            int e=a("enmy")+i*stride;
            for(int k=0;k<stride;k++) m.writeByte(e+k,0);
            m.writeByte(e,x);m.writeByte(e+1,y);m.writeByte(e+2,tempo);m.writeByte(e+3,power);
            m.writeByte(e+4,speed);m.writeByte(e+5,life);m.writeWord(e+6,idx);m.writeByte(e+8,type);m.writeByte(e+9,wait);
        }
        int curveLen(int c){ return m.readWord(a("curves")+c*2050); }
    }
    static final String[] SC={"straight","curve","curveXoverlap","curveFire","firstRemoved","waiting"};
    static void setup(Run R,int sc,int n){
        R.m.writeByte(R.a("player"),220);R.m.writeByte(R.a("player")+1,140);R.m.writeByte(R.a("player")+5,31);
        R.m.writeByte(R.a("nbe"),n);R.m.writeByte(R.a("boss"),0);R.m.writeByte(R.a("lastN"),n);
        R.m.writeWord(R.a("currow"),20);R.m.writeByte(0x8035,3);R.m.writeByte(R.a("cur_curv"),1);
        R.m.writeByte(R.a("nbs")+1,0);
        for(int i=0;i<n;i++){
            boolean curve=sc!=0&&sc!=4;
            int x=20+i*16;
            if(sc==2) R.m.writeByte(R.a("player"),x+0); // only first: x overlap
            R.enemy(i,x,10+i*4,sc==3?0:24,1,1,(sc==4&&i==0)?0:1,curve?2*i:0,curve?1:0,sc==5?5:0);
        }
        if(sc==2){R.m.writeByte(R.a("player"),20+16*(n/2));}
    }
    static void bench(String[] args) throws Exception {
        List<String> names=new ArrayList<>(); List<long[]> res=new ArrayList<>();
        for(int k=1;k+1<args.length;k+=2){
            var s=symbols(Path.of(args[k+1])); long[] row=new long[SC.length*3]; int col=0;
            for(int n:new int[]{1,4,8}) for(int sc=0;sc<SC.length;sc++){
                Run R=new Run(args[k],s); setup(R,sc,n); row[col++]=R.call("enemiesMove");
            }
            names.add(args[k]); res.add(row);
        }
        int col=0;
        System.out.printf("%-16s %2s","scenario","n"); for(String nm:names) System.out.printf(" %10s",Path.of(nm).getFileName().toString().replace(".ngp","")); System.out.println();
        long[] tot=new long[names.size()];
        for(int n:new int[]{1,4,8}) for(int sc=0;sc<SC.length;sc++){
            System.out.printf("%-16s %2d",SC[sc],n);
            for(int j=0;j<names.size();j++){ System.out.printf(" %10d",res.get(j)[col]); tot[j]+=res.get(j)[col]; }
            if(names.size()>1) System.out.printf("  %+.2f%%",100.0*(res.get(names.size()-1)[col]-res.get(0)[col])/res.get(0)[col]);
            if(names.size()>2) System.out.printf("  (vs base %+.2f%%)",100.0*(res.get(2)[col]-res.get(1)[col])/res.get(1)[col]);
            System.out.println(); col++;
        }
        System.out.printf("%-19s","TOTAL"); for(long t:tot) System.out.printf(" %10d",t);
        if(tot.length>1) System.out.printf("  %+.2f%%",100.0*(tot[tot.length-1]-tot[0])/tot[0]);
        if(tot.length>2) System.out.printf("  (vs base %+.2f%%)",100.0*(tot[2]-tot[1])/tot[1]);
        System.out.println();
    }
    record State(byte[] ram,List<Integer> regs,long cycles){}
    static State fuzz(String rom,Map<String,Integer> s,int seed) throws Exception {
        Run R=new Run(rom,s); var rnd=new Random(seed);
        for(int bank=0;bank<4;bank++)for(int pair=0;pair<4;pair++)R.r.setBankGP32(bank,pair,rnd.nextInt());
        R.r.setXIX(rnd.nextInt());R.r.setXIY(rnd.nextInt());R.r.setXIZ(rnd.nextInt());R.r.setSR(0x800|(seed&0xff));
        var entry=new ArrayList<Integer>();
        for(int bank=0;bank<4;bank++)for(int pair=0;pair<4;pair++)entry.add(R.r.getBankGP32(bank,pair));
        entry.addAll(List.of(R.r.getXIX(),R.r.getXIY(),R.r.getXIZ()));
        int n=rnd.nextInt(10); int cur=rnd.nextInt(10);
        R.m.writeByte(R.a("cur_curv"),cur);
        int boss=rnd.nextInt(4)==0?1:0;
        R.m.writeByte(R.a("player"),rnd.nextInt(256));R.m.writeByte(R.a("player")+1,rnd.nextInt(256));R.m.writeByte(R.a("player")+5,rnd.nextInt(40));
        R.m.writeByte(R.a("nbe"),n);R.m.writeByte(R.a("boss"),boss);R.m.writeByte(R.a("lastN"),rnd.nextInt(3)==0?n:rnd.nextInt(12));
        R.m.writeWord(R.a("currow"),rnd.nextInt(8)==0?0x200:rnd.nextInt(0x200));R.m.writeByte(0x8035,rnd.nextInt(256));
        R.m.writeByte(R.a("nbs")+1,rnd.nextInt(17));R.m.writeByte(R.a("nbx")+1,rnd.nextInt(3));R.m.writeByte(R.a("nbx")+2,rnd.nextInt(8));
        R.m.writeWord(R.a("score"),rnd.nextInt(65536));
        int len=R.curveLen(cur);
        for(int i=0;i<n;i++){
            int type=rnd.nextInt(2);
            int idx=rnd.nextInt(5)==0?len:(rnd.nextInt(Math.max(1,len/2))*2);
            int x=rnd.nextInt(256), y=rnd.nextInt(4)==0?R.m.readByte(R.a("player")+1)+rnd.nextInt(9)-4:rnd.nextInt(256);
            if(rnd.nextInt(3)==0) x=R.m.readByte(R.a("player"))+rnd.nextInt(41)-20;
            R.enemy(i,x&255,y&255,rnd.nextInt(3)==0?0:rnd.nextInt(30),rnd.nextInt(4),rnd.nextInt(3),rnd.nextInt(5)==0?0:1+rnd.nextInt(3),idx,type,rnd.nextInt(3)==0?rnd.nextInt(4):0);
        }
        long cyc=R.call("enemiesMove");
        var live=new ArrayList<Integer>();
        for(int bank=0;bank<4;bank++)for(int pair=0;pair<4;pair++){
            if(bank==0&&(pair==0||pair==3))continue;
            if(R.r.getBankGP32(bank,pair)!=entry.get(bank*4+pair)) throw new AssertionError("callee-saved bank "+bank+"/"+pair+" seed "+seed);
            live.add(R.r.getBankGP32(bank,pair));
        }
        if(R.r.getXIX()!=entry.get(16)||R.r.getXIY()!=entry.get(17)||R.r.getXIZ()!=entry.get(18)) throw new AssertionError("index regs seed "+seed);
        byte[] ram=new byte[0xc000];for(int a=0;a<ram.length;a++)if(a<0x6000||a>=0x6b04)ram[a]=(byte)R.m.readByte(a);
        return new State(ram,live,cyc);
    }
    static void diff(String[] args) throws Exception {
        var s0=symbols(Path.of(args[2])); var s1=symbols(Path.of(args[4]));
        int cases=args.length>5?Integer.parseInt(args[5]):3000; long c0=0,c1=0;
        for(int seed=0;seed<cases;seed++){
            var a=fuzz(args[1],s0,seed); var b=fuzz(args[3],s1,seed);
            if(!Arrays.equals(a.ram(),b.ram())){
                for(int i=0;i<a.ram().length;i++) if(a.ram()[i]!=b.ram()[i]){System.out.printf("first diff at %04X: %02X vs %02X%n",i,a.ram()[i]&255,b.ram()[i]&255);break;}
                throw new AssertionError("RAM differs seed "+seed);
            }
            c0+=a.cycles(); c1+=b.cycles();
        }
        System.out.printf(Locale.ROOT,"Pdroms3EnemiesMoveBench diff: PASS %d cases; cycles %d -> %d (%+.2f%%)%n",cases,c0,c1,100.0*(c1-c0)/c0);
    }
    /** profile rom map scenario n : per-label cycles inside _enemiesMove */
    static void profile(String[] args) throws Exception {
        var s=symbols(Path.of(args[2])); Run R=new Run(args[1],s);
        int sc=Arrays.asList(SC).indexOf(args[3]); int n=Integer.parseInt(args[4]);
        setup(R,sc,n);
        var labels=new TreeMap<Integer,String>();
        for(var e:s.entrySet()) if(e.getKey().startsWith("_ENEMIESMOVE")) labels.put(e.getValue(),e.getKey());
        int start=s.get("_ENEMIESMOVE");
        int end=start+65536;
        for(var e:s.entrySet()) if(!e.getKey().startsWith("_ENEMIESMOVE")&&e.getValue()>start&&e.getValue()<end) end=e.getValue();
        var funcs=new TreeMap<Integer,String>();
        for(var e:s.entrySet()) if(!e.getKey().contains(".")&&e.getValue()>=0x200000) funcs.put(e.getValue(),e.getKey());
        var cyc=new TreeMap<String,long[]>();
        R.r.setXSP(0x6b00); R.m.writeDword(0x6b00,0x20fff0); R.r.setPC(start);
        int steps=0; long total=0;
        while(R.r.getPC()!=0x20fff0&&steps++<5000000){
            int pc=R.r.getPC(); long c0=R.cpu.getCycles(); R.cpu.step(); long d=R.cpu.getCycles()-c0; total+=d;
            String key; if(pc>=start&&pc<end){ var f=labels.floorEntry(pc); key=f==null?"?":f.getValue(); } else { var f=funcs.floorEntry(pc); key="(callee) "+(f==null?"?":f.getValue()); }
            long[] v=cyc.computeIfAbsent(key,k->new long[2]); v[0]+=d; v[1]++;
        }
        var list=new ArrayList<>(cyc.entrySet()); list.sort((x,y)->Long.compare(y.getValue()[0],x.getValue()[0]));
        for(var e:list) System.out.printf("%8d %6d  %s%n",e.getValue()[0],e.getValue()[1],e.getKey());
        System.out.println("total "+total);
    }
    public static void main(String[] args) throws Exception {
        if(args[0].equals("bench")) bench(args); else if(args[0].equals("profile")) profile(args); else diff(args);
    }
}
