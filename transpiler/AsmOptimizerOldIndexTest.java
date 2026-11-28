import java.nio.file.*;
import java.util.*;
import sim.*;

public final class AsmOptimizerOldIndexTest {
    private static int checks;
    private static void require(boolean ok, String message) {
        checks++; if (!ok) throw new AssertionError(message);
    }
    private static List<String> fixture(String counter, String temp, int start) {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI, "_probe:",
            "\tld " + counter + ", " + Integer.toUnsignedString(start), ".Lloop:",
            "\tld xwa, " + counter, "\tsla 1, xwa", "\tld xhl, 08800h", "\tadd xhl, xwa",
            "\tld wa, 0", "\tld (xhl), wa",
            "\tld xwa, " + counter, "\tinc 2, xwa", "\tld " + temp + ", xwa",
            "\tld xwa, " + counter, "\tcp xwa, 126", "\tjr NC, .Lexit",
            "\t; edge copies", "\tld xwa, " + temp, "\tld " + counter + ", xwa", "\tjr .Lloop",
            ".Lexit:", "\tld " + counter + ", 0", "\tld " + temp + ", 0",
            "\tld xwa, 0", "\tcp wa, 0", "\tret"));
    }
    public static void main(String[] args) throws Exception {
        String previous = System.getProperty("ngpc.oldIndexBackedges");
        System.setProperty("ngpc.oldIndexBackedges", "true");
        try { checks(args); }
        finally {
            if (previous == null) System.clearProperty("ngpc.oldIndexBackedges");
            else System.setProperty("ngpc.oldIndexBackedges", previous);
        }
    }
    private static void checks(String[] args) throws Exception {
        for (String counter : List.of("xbc1", "xde2", "xhl3")) {
            var input = fixture(counter, "xwa1", 0);
            var output = AsmPatterns.foldOldIndexCopyBackedges(input);
            require(output.size() == input.size() - 4, "four copies/branches removed");
            require(output.contains("\tjr C, .Lloop"), "inverted backedge: " + output);
            require(output.indexOf("\tcp xwa, 126") < output.indexOf("\tinc 2, xwa"), "old index compared");
            require(AsmPatterns.foldOldIndexCopyBackedges(output).equals(output), "idempotent");
            for (String hazard : List.of(".Lentry:", "\tadc wa, 0", "\tld a, 1", "\tcall _opaque")) {
                var blocked = new ArrayList<>(input); blocked.add(14, hazard);
                require(AsmPatterns.foldOldIndexCopyBackedges(blocked).equals(blocked), "barrier " + hazard);
            }
            for (String live : List.of(counter, "xwa", "xwa1")) {
                var blocked = new ArrayList<>(input); blocked.add(21, "\tld (04000h), " + live);
                require(AsmPatterns.foldOldIndexCopyBackedges(blocked).equals(blocked), "live exit " + live);
            }
        }
        if (Arrays.asList(args).contains("--assemble")) assembled();
        System.out.println("AsmOptimizerOldIndexTest: PASS (" + checks + " checks)");
    }
    static final class WriteMemory extends Memory {
        final List<String> trace = new ArrayList<>(); boolean nested;
        WriteMemory(byte[] rom) { super(rom); }
        private void event(int address, int value, int size) {
            if (!nested && address >= 0x8000 && address < 0xc000)
                trace.add(address + ":" + size + ":" + value);
        }
        @Override public void writeByte(int a, int v) { event(a,v & 255,1); super.writeByte(a,v); }
        @Override public void writeWord(int a, int v) {
            event(a,v & 65535,2); boolean old=nested; nested=true;
            try { super.writeWord(a,v); } finally { nested=old; }
        }
        @Override public void writeDword(int a, int v) {
            event(a,v,4); boolean old=nested; nested=true;
            try { super.writeDword(a,v); } finally { nested=old; }
        }
    }
    record Result(List<Integer> state, List<String> writes, long cycles) {}
    static Result execute(byte[] rom, int seed) {
        WriteMemory m=new WriteMemory(rom); Registers r=new Registers(); Random random=new Random(seed);
        for(int bank=0;bank<4;bank++)for(int pair=0;pair<4;pair++)r.setBankGP32(bank,pair,random.nextInt());
        r.setXIX(random.nextInt());r.setXIY(random.nextInt());r.setXIZ(random.nextInt());r.setSR(0x800 | (seed & 255));
        r.setXSP(0x6b00);m.writeDword(0x6b00,0x123456);r.setPC(0x200000);Cpu cpu=new Cpu(m,r);
        for(int step=0;step<10000;step++) {
            if(r.getPC()==0x123456) {
                var state=new ArrayList<Integer>();
                for(int bank=0;bank<4;bank++)for(int pair=0;pair<4;pair++)state.add(r.getBankGP32(bank,pair));
                state.addAll(List.of(r.getXIX(),r.getXIY(),r.getXIZ(),r.getXSP(),r.getSR()));
                for(int a=0x6ae0;a<0x6b08;a++)state.add(m.readByte(a));
                for(int a=0x8800;a<0x8d00;a++)state.add(m.readByte(a));
                return new Result(state,m.trace,cpu.getCycles());
            }
            cpu.step();
        }
        throw new AssertionError("did not return");
    }
    static byte[] assemble(Path dir, String name, List<String> body) throws Exception {
        var code=new ArrayList<>(List.of("\tcpu 93C141","\tmaxmode on","\torg 0200000h"));
        code.addAll(body);code.add("\tend");Files.write(dir.resolve(name+".asm"),code);
        AsmOptimizerAddressSchedulingTest.command(dir,"asl.exe",name+".asm");
        AsmOptimizerAddressSchedulingTest.command(dir,"p2bin.exe","-r","$-$",name+".p",name+".bin");
        return Files.readAllBytes(dir.resolve(name+".bin"));
    }
    private static void assembled() throws Exception {
        Path dir=Files.createTempDirectory("old-index-");int executions=0;
        for(int start : new int[]{0,2,124,126,128,255,-2,-1}) {
            var input=fixture("xbc2","xde1",start);
            byte[] a=assemble(dir,"before"+start,input),b=assemble(dir,"after"+start,AsmPatterns.foldOldIndexCopyBackedges(input));
            for(int seed=0;seed<128;seed++) {
                Result x=execute(a,seed),y=execute(b,seed);
                require(x.state.equals(y.state),"all live state including wrap");
                require(x.writes.equals(y.writes),"MMIO widths/values/order");
                require(y.cycles<x.cycles,"cycles improve");executions+=2;
            }
        }
        System.out.println("Old-index assembled: PASS ("+executions+" executions; "+dir+")");
    }
}