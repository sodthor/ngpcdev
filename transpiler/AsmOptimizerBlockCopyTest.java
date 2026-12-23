import java.util.*;
public final class AsmOptimizerBlockCopyTest {
    public static void main(String[] args) {
        var input=new ArrayList<>(List.of("_loop:","\tld iz, hl","\tcp iz, 0xc000","\tpush xbc",
            "\tld iz, bc","\tsub iz, wa","\tld (xsp), iz","\tld bc, wa","\tcall adr_hl",
            "\tpush xhl","\tpush xde","\tld xhl, xiz","\tld iz, de","\tand iz, 0x1fff",
            "\tor iz, 0x4000","\textz xiz","\tld xde, xiz","\tldir (xde+), (xhl+)",
            "\tpop xde","\tpop xhl","\tpop xbc","\tadd hl, wa","\tjr _loop",
            "adr_hl:","\tpush sr","\tld xiz, xhl","\tpop sr","\tret"));
        var out=AsmOptimizerBlockCopy.fold(input);
        if(out.size()!=input.size()-4||!out.contains("\tand d, 31")||!out.contains("\textz xde")
                ||!out.contains("\tsub bc, wa"))throw new AssertionError(out);
        var live=new ArrayList<>(input);live.add(21,"\tld xwa, xiz");
        if(!AsmOptimizerBlockCopy.fold(live).equals(live))throw new AssertionError("live scratch");
        var unknown=new ArrayList<>(input);unknown.set(25,"\tld xiz, (xiz)");
        if(!AsmOptimizerBlockCopy.fold(unknown).equals(unknown))throw new AssertionError("callee reads old scratch");
        if(!AsmOptimizerBlockCopy.fold(out).equals(out))throw new AssertionError("idempotence");
        System.out.println("AsmOptimizerBlockCopyTest: PASS");
    }
}
