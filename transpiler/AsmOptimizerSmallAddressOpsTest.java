import java.util.*;
import java.nio.file.*;
import sim.*;
public final class AsmOptimizerSmallAddressOpsTest {
    public static void main(String[] args) throws Exception {
        var body=List.of("entry:","\tld (xiy), xwa","\tadd xiy, 4","\tdjnz b, entry",
            "\tcall preserve_flags","\tcall kill_flags","\tret",
            "preserve_flags:","\tpush sr","\tpush xwa","\tld a, (0x4000)","\tand a, 15",
            "\tjr z, done","\tld (0x4001), a","done:","\tpop xwa","\tpop sr","\tret",
            "kill_flags:","\tpush xbc","\tld xbc, 0","\tcp xbc, 0","\tpop xbc","\tret");
        if(AsmOptimizerSmallAddressOps.effect(body,"preserve_flags")!=AsmOptimizerSmallAddressOps.Effect.PRESERVES)
            throw new AssertionError("preserving summary");
        if(AsmOptimizerSmallAddressOps.effect(body,"kill_flags")!=AsmOptimizerSmallAddressOps.Effect.KILLS)
            throw new AssertionError("killing summary");
        var out=AsmOptimizerSmallAddressOps.fold(body);
        if(!out.contains("\tinc 4, xiy"))throw new AssertionError(out);
        var auto=AsmPatterns.foldAutoUpdateMemory(out);
        if(!auto.contains("\tld (xiy+), xwa")||auto.contains("\tinc 4, xiy"))throw new AssertionError(auto);
        var live=new ArrayList<>(body);live.set(5,"\tjr c, entry");
        if(!AsmOptimizerSmallAddressOps.fold(live).equals(live))throw new AssertionError("live carry");
        var unknown=new ArrayList<>(body);unknown.set(4,"\tcall unknown");
        if(!AsmOptimizerSmallAddressOps.fold(unknown).equals(unknown))throw new AssertionError("unknown callee");
        var unsafe=new ArrayList<>(body);unsafe.add(8,"\tjr c, done");
        if(AsmOptimizerSmallAddressOps.effect(unsafe,"preserve_flags")!=AsmOptimizerSmallAddressOps.Effect.UNKNOWN)
            throw new AssertionError("incoming flags observed");
        // Multi-exit PRESERVES + recursive KILLS + ldi/di + 8/16/xsp folding
        var multi=List.of(
            "caller:","\tadd a, 3","\tldi (xde+), (xhl+)","\tcall multi_pres","\tadd wa, 1","\tcalr wrap_kill","\tadd xsp, 8","\tadd xsp, 12","\tsub xde, 128","\tadd xhl, 0x1000","\tdi","\tcp a, 0","\tret",
            "multi_pres:","\tpush sr","\textz xiz","\tcp iz, 0xC000","\tjr c, mp_alt","\tand izh, 0x5F","\tpop sr","\tret",
            "mp_alt:","\tld xiz, 0x5000","\tpop sr","\tret",
            "wrap_kill:","\tcalr real_kill","\tld a, (xwa)","\tret",
            "real_kill:","\tcp wa, 0xC000","\tret");
        if(AsmOptimizerSmallAddressOps.effect(multi,"multi_pres")!=AsmOptimizerSmallAddressOps.Effect.PRESERVES)
            throw new AssertionError("multi-exit preserves");
        if(AsmOptimizerSmallAddressOps.effect(multi,"wrap_kill")!=AsmOptimizerSmallAddressOps.Effect.KILLS)
            throw new AssertionError("recursive kills");
        AsmOptimizerRuntime.RESTRICTED.set(true);
        List<String> multiOut;
        try { multiOut=AsmOptimizerSmallAddressOps.fold(multi); }
        finally { AsmOptimizerRuntime.RESTRICTED.remove(); }
        if(!multiOut.contains("\tinc 3, a")||!multiOut.contains("\tinc 1, wa")||!multiOut.contains("\tinc 8, xsp")
                ||!multiOut.contains("\tlda xsp, xsp+12")||!multiOut.contains("\tlda xde, xde-128")
                ||!multiOut.contains("\tlda xhl, xhl+4096"))
            throw new AssertionError("multi fold: "+multiOut);
        // Outside runtime mode, 32-bit `add xreg, 12` must NOT truncate bits 31..24 via LDA when unsafe!
        var int32=List.of("\tadd xde, 12","\tcp a, 0","\tret");
        if(!AsmOptimizerSmallAddressOps.fold(int32).equals(int32))
            throw new AssertionError("non-runtime must preserve 32-bit add: "+AsmOptimizerSmallAddressOps.fold(int32));
        // Overflow past 24 bits or underflow below 0 must NOT fold to LDA!
        var over24=List.of("\tld xde, 0fffff0h","\tadd xde, 32","\tcp a, 0","\tret");
        if(!AsmOptimizerSmallAddressOps.fold(over24).equals(over24))
            throw new AssertionError("24-bit overflow must not fold: "+AsmOptimizerSmallAddressOps.fold(over24));
        var under0=List.of("\tld xde, 10","\tsub xde, 20","\tcp a, 0","\tret");
        if(!AsmOptimizerSmallAddressOps.fold(under0).equals(under0))
            throw new AssertionError("underflow below 0 must not fold: "+AsmOptimizerSmallAddressOps.fold(under0));
        var liveHighStore=List.of("_f:",AsmPatterns.VOID_SCRATCH_ABI,"\tadd xwa, 64","\tld (xwa+0), xwa","\tcp a, 0","\tret");
        if(!AsmOptimizerSmallAddressOps.fold(liveHighStore).equals(liveHighStore))
            throw new AssertionError("32-bit store observes high byte: "+AsmOptimizerSmallAddressOps.fold(liveHighStore));
        var wideMask=List.of("\tadd xwa, 64","\tand xwa, 01ffffffh","\tret");
        if(!AsmOptimizerSmallAddressOps.fold(wideMask).equals(wideMask))
            throw new AssertionError("25-bit mask observes bit 24: "+AsmOptimizerSmallAddressOps.fold(wideMask));
        // Generic non-runtime 24-bit canonical & dead-high-byte LDA proofs for all xreg registers:
        var masked=List.of("\tadd xwa, 040h","\tand xwa, 01ffh","\tret");
        if(!AsmOptimizerSmallAddressOps.fold(masked).contains("\tlda xwa, xwa+64"))
            throw new AssertionError("dead high byte via AND mask: "+AsmOptimizerSmallAddressOps.fold(masked));
        var extzRange=List.of("\textz xbc","\tadd xbc, 01c0h","\tcp a, 0","\tret");
        if(!AsmOptimizerSmallAddressOps.fold(extzRange).contains("\tlda xbc, xbc+448"))
            throw new AssertionError("canonical 24-bit after extz: "+AsmOptimizerSmallAddressOps.fold(extzRange));
        var gepChain=List.of("_g:",AsmPatterns.VOID_SCRATCH_ABI,"\tand xwa, 0380h","\tsla 1, xwa","\tadd xwa, 0a000h",
            "\tld (xsp+152), xwa","\tand xwa, 7","\tld xhl, (xsp+152)","\tsla 1, xwa","\tadd xhl, xwa",
            "\tadd xhl, 16","\tld xbc2, xhl","\tsla 7, xwa","\tret");
        if(!AsmOptimizerSmallAddressOps.fold(gepChain).contains("\tlda xhl, xhl+16"))
            throw new AssertionError("canonical 24-bit across stack slot & add: "+AsmOptimizerSmallAddressOps.fold(gepChain));
        var derefVoid=List.of("_main:",AsmPatterns.VOID_SCRATCH_ABI,"\tcall _fill","\tcp a, 0","\tret",
            "_fill:",AsmPatterns.VOID_SCRATCH_ABI,"\tld xhl, (xsp+4)","\tadd xhl, 2288","\tldw (xhl+0), 0","\tret");
        if(!AsmOptimizerSmallAddressOps.fold(derefVoid).contains("\tlda xhl, xhl+2288"))
            throw new AssertionError("dead high byte via 24-bit deref + void clobber ret: "+AsmOptimizerSmallAddressOps.fold(derefVoid));
        // Per-flag callee summary + second call to same helper (`osc_satz` / `fk_pal_zurueck` shape)
        var oscCase=List.of(
            "top:", "\tcalr mid", "\tcpw (0x5000), 1", "\tret",
            "mid:", "\tcalr osc", "\tcalr osc", "\tret",
            "osc:", "\tld b, 15",
            "osc_l:", "\tbit 7, (xwa+7)", "\tjr z, osc_n", "\tcalr guard",
            "osc_n:", "\tadd xwa, 8", "\tdjnz b, osc_l", "\tret",
            "guard:", "\tbit 7, (xwa)", "\tret z", "\tcp xix, 0x6200", "\tret");
        if(!AsmOptimizerSmallAddressOps.fold(oscCase).contains("\tinc 8, xwa"))
            throw new AssertionError("per-flag callee summary enables inc 8, xwa: "+AsmOptimizerSmallAddressOps.fold(oscCase));
        var oscLive=new ArrayList<>(oscCase); oscLive.set(2, "\tjr c, top");
        if(AsmOptimizerSmallAddressOps.fold(oscLive).contains("\tinc 8, xwa"))
            throw new AssertionError("live carry after mid must block inc 8, xwa");
        if(!AsmOptimizerSmallAddressOps.fold(out).equals(out))throw new AssertionError("idempotence");
        if(Arrays.asList(args).contains("--assemble")) {
            Path dir=Files.createTempDirectory("small-address-ops-");byte[][] roms=new byte[2][];
            for(int variant=0;variant<2;variant++) {
                Path source=dir.resolve("case"+variant+".asm");
                Files.writeString(source,"\tcpu 93C141\n\tmaxmode on\n\torg 0200000h\n"
                    +String.join("\n",variant==0?body:auto)+"\n\tend\n");
                roms[variant]=Tlcs900Assembler.assemble(source,source.getFileName().toString(),false,List.of(dir),false).rom();
            }
            for(int seed=0;seed<32;seed++) {
                List<Integer> baseline=null;long clocks=0;
                for(int variant=0;variant<2;variant++) {
                    Memory mem=new Memory(roms[variant]);Registers reg=new Registers();Cpu cpu=new Cpu(mem,reg);
                    reg.setSR(0x0800|seed);reg.setDword32(0,0xabcd0000|seed);reg.setDword32(1,0x300|seed);
                    reg.setXIY(0x4100);reg.setXSP(0x6b00);mem.writeDword(0x6b00,0x20fff0);mem.writeByte(0x4000,seed);reg.setPC(0x200000);
                    int steps=0;while(reg.getPC()!=0x20fff0&&steps++<1000)cpu.step();
                    if(reg.getPC()!=0x20fff0)throw new AssertionError("return");
                    List<Integer> state=new ArrayList<>();for(int r=0;r<8;r++)state.add(reg.getDword32(r));state.add(reg.getSR());
                    for(int a=0x4000;a<0x4200;a++)state.add(mem.readByte(a));
                    if(variant==0){baseline=state;clocks=cpu.getCycles();}
                    else if(!state.equals(baseline)||cpu.getCycles()>=clocks)throw new AssertionError("state/cycles seed="+seed);
                }
            }
        }
        System.out.println("AsmOptimizerSmallAddressOpsTest: PASS");
    }
}
