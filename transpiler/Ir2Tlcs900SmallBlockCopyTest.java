import java.util.*;

/** Intrinsic admission controls; assembled boundaries live in the compiler suite. */
public final class Ir2Tlcs900SmallBlockCopyTest {
    private static int checks;
    private static void require(boolean ok,String message) {
        checks++;if(!ok)throw new AssertionError(message);
    }
    public static void main(String[] args) {
        String previous=System.getProperty("ngpc.smallBlockCopies");
        try {
            var f=new Ir2Tlcs900.FuncTranslator(new Ir2Tlcs900.IrFunction("probe","void","",
                new ArrayList<>(List.of("define void @probe() {","entry:","ret void","}"))),Set.of(),Map.of());
            for(boolean enabled:List.of(false,true)) {
                System.setProperty("ngpc.smallBlockCopies",Boolean.toString(enabled));
                for(int length:List.of(0,1,4,5,6,8,10,16,32))for(boolean vol:List.of(false,true)) {
                    String operands="ptr %dst, ptr %src, i32 "+length+", i1 "+vol;
                    var expanded=f.expandMemIntrinsic("", "memcpy",operands,0);
                    require((expanded==null)==(enabled&&!vol&&length>=6),"copy admission "+length+"/"+vol);
                    require((f.expandMemIntrinsic("","memmove",operands,0)==null)==(length!=0),
                        "moves keep overlap-safe lowering");
                }
                require(f.expandMemIntrinsic("","memcpy","ptr %dst, ptr %src, i32 %len, i1 false",0)==null,
                    "variable length retains existing path");
                require(f.expandMemIntrinsic("","memset","ptr %dst, i8 42, i32 10, i1 false",0)!=null,
                    "small fills unchanged");
                for(int length:List.of(0,5,6,10,32,33,40))
                    require(Ir2Tlcs900.FuncTranslator.smallBlockCopyLength("memcopy %dst ; %src ; "+length)
                        ==(enabled&&length>=6&&length<=32?length:0),"emission boundary "+length);
                require(Ir2Tlcs900.FuncTranslator.smallBlockCopyLength("memmove %dst ; %src ; 10")==0,
                    "no forward-only move");
            }
            System.setProperty("ngpc.smallBlockCopies","true");
            String oldWords=System.getProperty("ngpc.wordBlockCopies");
            try {
                for(boolean words:List.of(false,true))for(int length:List.of(6,7,10,15,16,32)) {
                    System.setProperty("ngpc.wordBlockCopies",Boolean.toString(words));
                    String ir="define void @probe() {\nentry:\n"
                        +"call void @llvm.memcpy.p0.p0.i32(ptr inttoptr (i32 16385 to ptr), ptr inttoptr (i32 16449 to ptr), i32 "+length+", i1 false)\nret void\n}\n"
                        +"declare void @llvm.memcpy.p0.p0.i32(ptr, ptr, i32, i1 immarg)\n";
                    String asm=new Ir2Tlcs900.Translator(ir,"probe").translate();
                    boolean wide=words&&(length&1)==0;
                    require(asm.contains("\t"+(wide?"ldirw":"ldirb")+" (xde+), (xhl+)"),"copy transfer width "+length);
                    require(asm.contains("\tld bc, "+(wide?length/2:length)+"\n"),"word counter "+length);
                }
            } finally {
                if(oldWords==null)System.clearProperty("ngpc.wordBlockCopies");else System.setProperty("ngpc.wordBlockCopies",oldWords);
            }
        } finally {
            if(previous==null)System.clearProperty("ngpc.smallBlockCopies");
            else System.setProperty("ngpc.smallBlockCopies",previous);
        }
        System.out.println("Ir2Tlcs900SmallBlockCopyTest: PASS ("+checks+" checks)");
    }
}