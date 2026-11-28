package sim.tests;

import sim.*;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/** Same-output CC900/LLVM renderer comparison and dynamic stack traffic.
 * Both maps are accepted without modifying the ROM or project build settings. */
public final class Pdroms3CodegenBench {
    private static final class TrafficMemory extends Memory {
        boolean measuring, fetching;
        long reads, writes, fetches;
        Profile profile;
        int instructionAddress;
        TrafficMemory(byte[] rom) { super(rom); }
        @Override public int readFetchByte(int address) {
            boolean old = fetching; fetching = true;
            if (measuring) fetches++;
            try { return super.readFetchByte(address); }
            finally { fetching = old; }
        }
        @Override public int readByte(int address) {
            int a = address & 0xffffff;
            if (measuring && !fetching && a >= 0x6000 && a < 0x6b04) {
                reads++;
                if (profile != null) profile.access(instructionAddress,a,false);
            }
            return super.readByte(address);
        }
        @Override public void writeByte(int address, int value) {
            int a = address & 0xffffff;
            if (measuring && a >= 0x6000 && a < 0x6b04) {
                writes++;
                if (profile != null) profile.access(instructionAddress,a,true);
            }
            super.writeByte(address, value);
        }
    }
    /** Diagnostic only: byte traffic includes saves/arguments/return addresses,
     * not just spills. PC attribution is exclusive of any called instruction. */
    static final class Profile {
        final Map<Integer,long[]> instructions=new TreeMap<>();
        final Map<String,long[]> cells=new TreeMap<>();
        long[] instruction(int pc) { return instructions.computeIfAbsent(pc,k -> new long[5]); }
        void access(int pc,int address,boolean write) {
            instruction(pc)[write?3:2]++;
            cells.computeIfAbsent(String.format(Locale.ROOT,"%06X\t%d",pc,address-0x6b00),k -> new long[2])[write?1:0]++;
        }
        void write(Path prefix) throws Exception {
            var lines=new ArrayList<String>();
            lines.add("pc\tinstructions\tcycles\tstack_read_bytes\tstack_write_bytes\tfetch_bytes");
            for(var entry:instructions.entrySet()) {
                long[] n=entry.getValue();lines.add(String.format(Locale.ROOT,"%06X\t%d\t%d\t%d\t%d\t%d",entry.getKey(),n[0],n[1],n[2],n[3],n[4]));
            }
            Files.write(Path.of(prefix+"-instructions.tsv"),lines);
            lines.clear();lines.add("pc\taddress_minus_entry_xsp\tread_bytes\twrite_bytes");
            for(var entry:cells.entrySet())lines.add(entry.getKey()+"\t"+entry.getValue()[0]+"\t"+entry.getValue()[1]);
            Files.write(Path.of(prefix+"-cells.tsv"),lines);
        }
    }
    private record Result(byte[] output, long cycles, long instructions, long reads, long writes, long fetches) {}
    private static Map<String, Integer> symbols(Path map) throws Exception {
        var symbols = new LinkedHashMap<String, Integer>();
        Pattern cc = Pattern.compile("^\\s+(_[\\w]+)\\s+([0-9A-Fa-f]{4,6})\\s+f_\\w+.*");
        for (String line : Files.readAllLines(map)) {
            String[] fields = line.strip().split("\\s+");
            if (fields.length >= 3 && fields[0].startsWith("_") && fields[1].equals("Int"))
                symbols.put(fields[0].toUpperCase(Locale.ROOT), Integer.parseInt(fields[2], 16));
            else {
                Matcher m = cc.matcher(line);
                if (m.matches()) symbols.put(m.group(1).toUpperCase(Locale.ROOT), Integer.parseInt(m.group(2), 16));
            }
        }
        return symbols;
    }
    private static void call(String name, int... args) {
        if (!Pdroms3ShootTest.symbols.containsKey("_" + name.toUpperCase(Locale.ROOT)))
            throw new IllegalArgumentException("standalone entry point missing: " + name);
        Pdroms3ShootTest.call(name, args);
    }
    private static Result run(Path rom, Path map, int enemies, int bullets, int scroll, Profile profile) throws Exception {
        Pdroms3ShootTest.symbols.clear(); Pdroms3ShootTest.symbols.putAll(symbols(map));
        var m = new TrafficMemory(NgpLoader.load(rom.toString()).data);
        m.profile=profile;
        var r = new Registers(); r.setSR(0x0800);
        var cpu = new Cpu(m,r);
        Pdroms3ShootTest.memory=m; Pdroms3ShootTest.registers=r; Pdroms3ShootTest.cpu=cpu;
        call("loadGfx",0);
        int player=Pdroms3ShootTest.address("player"), enemy=Pdroms3ShootTest.address("enmy");
        int enemyStride=Pdroms3TestLayout.enemy(Pdroms3ShootTest.symbols),shootStride=Pdroms3TestLayout.shoot(Pdroms3ShootTest.symbols);
        m.writeByte(player,80+scroll);m.writeByte(player+1,100);m.writeByte(player+5,12);
        m.writeByte(Pdroms3ShootTest.address("scr1_x"),scroll);
        m.writeByte(Pdroms3ShootTest.address("nbe"),enemies);
        // Image zero has the same layout in both compilers. Interior coordinates
        // avoid the historical CC900/Clang clipping semantic difference.
        m.writeByte(Pdroms3ShootTest.address("curEnmy"),0);
        for(int i=0;i<enemies;i++) {
            m.writeByte(enemy+i*enemyStride,32+scroll+i*16);m.writeByte(enemy+i*enemyStride+1,32+i*8);
            m.writeByte(enemy+i*enemyStride+5,1);
        }
        int nbs=Pdroms3ShootTest.address("nbs"),shots=Pdroms3ShootTest.address("sh");
        m.writeByte(nbs,bullets);m.writeByte(nbs+1,bullets);
        for(int bank=0;bank<2;bank++)for(int i=0;i<bullets;i++) {
            m.writeByte(shots+(bank*16+i)*shootStride,48+scroll+i*16);
            m.writeByte(shots+(bank*16+i)*shootStride+1,64+i*8);m.writeByte(shots+(bank*16+i)*shootStride+2,40);
        }
        r.setXSP(0x6b00);m.writeDword(0x6b00,0x20fff0);
        Integer entry=Pdroms3ShootTest.symbols.get("_SHOWSPRITES");
        if(entry==null)throw new IllegalArgumentException("showSprites entry missing");
        r.setPC(entry);long start=cpu.getCycles(),instructions=0;m.measuring=true;
        while(r.getPC()!=0x20fff0 && instructions++<2000000) {
            m.instructionAddress=r.getPC();
            long cycles=cpu.getCycles(),fetches=m.fetches;
            cpu.step();
            if(profile!=null) {
                long[] n=profile.instruction(m.instructionAddress);
                n[0]++;n[1]+=cpu.getCycles()-cycles;n[4]+=m.fetches-fetches;
            }
        }
        m.measuring=false;
        if(r.getPC()!=0x20fff0 || r.getXSP()!=0x6b04)throw new AssertionError("renderer return/stack");
        byte[] output=new byte[0x500];
        for(int i=0;i<output.length;i++)output[i]=(byte)m.readByte(0x8800+i);
        return new Result(output,cpu.getCycles()-start,instructions,m.reads,m.writes,m.fetches);
    }
    public static void main(String[] args) throws Exception {
        if(args.length!=4 && !(args.length==6 && args[4].equals("--profile")))
            throw new IllegalArgumentException("baseline ROM/map, candidate ROM/map [--profile output-prefix] required");
        Profile beforeProfile=args.length==6?new Profile():null,afterProfile=args.length==6?new Profile():null;
        long[] a=new long[6],b=new long[6];int cases=0;
        for(int enemies:new int[]{0,1,4,8})for(int bullets:new int[]{0,2,4})for(int scroll:new int[]{0,48,96}) {
            Result before=run(Path.of(args[0]),Path.of(args[1]),enemies,bullets,scroll,beforeProfile);
            Result after=run(Path.of(args[2]),Path.of(args[3]),enemies,bullets,scroll,afterProfile);
            if(!Arrays.equals(before.output(),after.output()))throw new AssertionError("output mismatch "+enemies+"/"+bullets+"/"+scroll);
            accumulate(a,before);accumulate(b,after);cases++;
        }
        System.out.printf("Pdroms3CodegenBench: PASS (%d identical states; all 1280 sprite/color bytes)%n",cases);
        String[] metrics={"modeled cycles","instructions","stack read bytes","stack write bytes","instruction fetch bytes"};
        for(int i=0;i<metrics.length;i++)System.out.printf("mean %s: %.1f -> %.1f (%+.2f%%)%n",metrics[i],a[i]/(double)cases,b[i]/(double)cases,100.0*(b[i]-a[i])/a[i]);
        if(beforeProfile!=null) {
            verifyProfile(beforeProfile,a);verifyProfile(afterProfile,b);
            beforeProfile.write(Path.of(args[5]+"-baseline"));afterProfile.write(Path.of(args[5]+"-candidate"));
            System.out.println("Instruction/stack-cell profiles: "+args[5]+"-{baseline,candidate}-{instructions,cells}.tsv");
        }
    }
    static void verifyProfile(Profile profile,long[] expected) {
        long[] sum=new long[5];
        for(long[] n:profile.instructions.values())for(int i=0;i<5;i++)sum[i]+=n[i];
        if(sum[0]!=expected[1]||sum[1]!=expected[0]||sum[2]!=expected[2]||sum[3]!=expected[3]||sum[4]!=expected[4])
            throw new AssertionError("instruction profile totals differ from benchmark");
        long reads=0,writes=0;
        for(long[] n:profile.cells.values()) { reads+=n[0];writes+=n[1]; }
        if(reads!=sum[2]||writes!=sum[3])throw new AssertionError("stack-cell profile totals differ from instruction traffic");
    }
    private static void accumulate(long[] sum,Result r) {
        sum[0]+=r.cycles();sum[1]+=r.instructions();sum[2]+=r.reads();sum[3]+=r.writes();sum[4]+=r.fetches();
    }
}