import java.nio.file.*;
import java.util.*;
import sim.*;

public final class AsmOptimizerBytePackingTest {
    private static int checks;
    private static void require(boolean ok,String message){checks++;if(!ok)throw new AssertionError(message);}
    private static List<String> fixture() {
        return new ArrayList<>(List.of(AsmPatterns.BANK_ZERO_ABI,"_probe:","\tpush bc","\tpush de",
            "\tadd xsp, -16","\tld b, 7","\tld e, 3","\tld xhl, 08800h","\tld (xsp+8), xhl",
            "\tld a, b","\tld xhl, (xsp+8)","\tld (xhl), a",
            "\tld a, e","\tld xhl, (xsp+8)","\tld (xhl+1), a",
            "\tld a, (xsp+24)","\tld xhl, (xsp+8)","\tld (xhl+2), a",
            "\tld xhl, (xsp+8)","\tld (xhl+3), a",
            "\tld xhl, (xsp+8)","\tld (xhl+4), a",
            "\tld xhl, (xsp+8)","\tld (xhl+5), a",
            "\tld xhl, 0","\tld xwa, 0","\tadd xsp, 16","\tpop de","\tpop bc","\tret",
            "_caller:","\tcall _probe","\tcp wa, 0","\tret"));
    }
    record Result(List<Integer> state,List<String> writes,long cycles){}
    static Result execute(byte[] rom,int seed) {
        var m=new AsmOptimizerOldIndexTest.WriteMemory(rom);var r=new Registers();var random=new Random(seed);
        for(int bank=0;bank<4;bank++)for(int pair=0;pair<4;pair++)r.setBankGP32(bank,pair,random.nextInt());
        r.setXIX(random.nextInt());r.setXIY(random.nextInt());r.setXIZ(random.nextInt());r.setSR(0x800|(seed&255));
        r.setXSP(0x6b00);m.writeDword(0x6b00,0x123456);m.writeByte(0x6b04,seed);r.setPC(0x200000);var cpu=new Cpu(m,r);
        for(int step=0;step<10000;step++) {
            if(r.getPC()==0x123456) {
                var state=new ArrayList<Integer>();
                for(int bank=0;bank<4;bank++)for(int pair=0;pair<4;pair++)state.add(r.getBankGP32(bank,pair));
                state.addAll(List.of(r.getXIX(),r.getXIY(),r.getXIZ(),r.getXSP(),r.getSR()));
                // Dead frame/save cells legitimately differ when save width changes.
                for(int a=0x6b00;a<0x6b10;a++)state.add(m.readByte(a));
                for(int a=0x8800;a<0x8d00;a++)state.add(m.readByte(a));
                return new Result(state,m.trace,cpu.getCycles());
            }
            cpu.step();
        }
        throw new AssertionError("did not return");
    }
    public static void main(String[] args)throws Exception {
        String previous=System.getProperty("ngpc.byteHomePacking");
        try {
            System.setProperty("ngpc.byteHomePacking","false");var input=fixture();
            require(AsmOptimizerBytePacking.run(input).equals(input),"default-disabled control");
            System.setProperty("ngpc.byteHomePacking","true");var output=AsmOptimizerBytePacking.run(input);
            require(output.contains("\tld c, 3"),"E packed into unused C");
            require(output.contains("\tpush xde\t; region-local pointer save")
                &&output.contains("\tpop xde\t; region-local pointer restore"),"preserve all XDE lanes locally");
            require(!output.contains("\tpush de")&&!output.contains("\tpop de"),"redundant function DE save removed");
            require(output.contains("\tld a, (xsp+26)"),"incoming argument rebased for removed pair and local full save");
            require(output.contains("\tld (xsp+12), xhl"),"private pointer cell rebased for local save");
            require(Collections.frequency(output,"\tld xhl, xde")==6,"six pointer reloads cached");
            require(AsmOptimizerBytePacking.run(output).equals(output),"idempotence");
            var symbolCase=fixture();symbolCase.add(7,"\tlda xhl, _MixedCaseAsset");
            var caseOutput=AsmOptimizerBytePacking.run(symbolCase);
            require(caseOutput.contains("\tld c, 3"),"case fixture still packs home");
            require(caseOutput.contains("\tlda xhl, _MixedCaseAsset"),"preserve unrelated symbol case");
            for(String hazard:List.of("\tld c, 1","\tld bc, 1","\tsla 1, de","\tscc Z, de",
                    "\tld qde, 1","\tld re0, 1","\tld xde0, 1","\tld sr, 0","\tldf 1",
                    "\tcall _opaque","\tld a, (xsp+16)","\tlda xwa, (xsp+8)")) {
                var blocked=fixture();blocked.add(8,hazard);
                require(AsmOptimizerBytePacking.run(blocked).equals(blocked),"reject alias/ABI/frame hazard "+hazard);
            }
            var incoming=fixture();incoming.set(6,"\tld a, e");
            require(AsmOptimizerBytePacking.run(incoming).equals(incoming),"incoming E cannot become incoming C");
            for(String barrier:List.of(".Lboundary:","\tpush wa","\tsla 1, xsp")) {
                var blocked=fixture();blocked.add(12,barrier);var changed=AsmOptimizerBytePacking.run(blocked);
                require(changed.stream().noneMatch(s->s.startsWith("\tpush xde")),"pointer cache cannot cross "+barrier);
            }
            var call=fixture();call.add(7,"\tcall _callee");call.addAll(List.of("_callee:","\tpush bc","\tpush de",
                "\tld bc, 99","\tld de, 42","\tpop de","\tpop bc","\tret"));
            require(AsmOptimizerBytePacking.run(call).contains("\tld c, 3"),"known symmetric callee preserves packed bytes");
            var badCall=new ArrayList<>(call);badCall.add(badCall.size()-3,"\tld (xsp+0), wa");
            require(AsmOptimizerBytePacking.run(badCall).equals(badCall),"callee cannot overwrite saved lanes");
            var branch=fixture();
            branch.addAll(7,List.of("\tld a, (xsp+24)","\tand a, 1","\tjr Z, .Lskip"));
            branch.add(branch.indexOf("\tld xhl, 0"),".Lskip:");
            var branchOutput=AsmOptimizerBytePacking.run(branch);
            require(branchOutput.indexOf("\tjr Z, .Lskip")<branchOutput.indexOf("\tpush xde\t; region-local pointer save"),
                "branch bypasses local save");
            require(branchOutput.indexOf("\tpop xde\t; region-local pointer restore")<branchOutput.indexOf(".Lskip:"),
                "restore precedes join");
            var liveFlags=fixture();liveFlags.set(liveFlags.indexOf("\tcp wa, 0"),"\tscc Z, a");
            require(AsmOptimizerBytePacking.run(liveFlags).contains("\tpush de"),"retain save when caller observes return flags");
            var external=fixture();external.add(7,".Lentry:");external.add("\tjr .Lentry");
            require(AsmOptimizerBytePacking.run(external).contains("\tpush de"),"retain save for external body entry");
            if(Arrays.asList(args).contains("--assemble")) {
                Path dir=Files.createTempDirectory("byte-home-packing-");int executions=0;
                for(var raw:List.of(input,call,branch)) {
                    byte[] a=AsmOptimizerOldIndexTest.assemble(dir,"raw",raw);
                    byte[] b=AsmOptimizerOldIndexTest.assemble(dir,"opt",AsmOptimizerBytePacking.run(raw));
                    for(int seed=0;seed<256;seed++) {
                        var x=execute(a,seed);var y=execute(b,seed);
                        require(x.state().equals(y.state()),"all live caller registers/SR/stack/tiles seed="+seed);
                        require(x.writes().equals(y.writes()),"device width/value/order");
                        boolean skipped=raw==branch&&(seed&1)==0;
                        require(y.cycles()<x.cycles(),
                            skipped?"skipped cache benefits from removed pair save":"modeled cycles improve");executions+=2;
                    }
                }
                System.out.println("Byte-home assembled: PASS ("+executions+" executions; "+dir+")");
            }
        } finally {
            if(previous==null)System.clearProperty("ngpc.byteHomePacking");else System.setProperty("ngpc.byteHomePacking",previous);
        }
        System.out.println("AsmOptimizerBytePackingTest: PASS ("+checks+" checks)");
    }
}