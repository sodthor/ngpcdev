import java.util.*;

public final class Ir2Tlcs900IntegerNarrowingTest {
    private static int checks;
    private static void require(boolean ok,String message) { checks++;if(!ok)throw new AssertionError(message); }
    private static Ir2Tlcs900.FuncTranslator fixture(String use) {
        return new Ir2Tlcs900.FuncTranslator(new Ir2Tlcs900.IrFunction("probe","void","",new ArrayList<>(List.of(
            "define void @probe() {","entry:","%x = load i8, ptr @input","%wide = zext i8 %x to i32",
            "%radius = select i1 %flag, i32 14, i32 32","%lower = sub nsw i32 %wide, %radius",
            "%upper = add nuw nsw i32 %wide, %radius","%a = icmp slt i32 %lower, %wide",
            "%b = icmp ugt i32 %upper, %wide",use,"ret void","}"))),Set.of("input"),Map.of());
    }
    public static void main(String[] args) throws Exception {
        String old=System.getProperty("ngpc.narrowIntegerExpressions");System.setProperty("ngpc.narrowIntegerExpressions","true");
        try {
            var f=fixture("%byte = trunc i32 %upper to i8");f.narrowClosedIntegerExpressions();
            require(f.func.body().contains("%wide = zext i8 %x to i16"),"extension narrowed");
            require(f.func.body().contains("%lower = sub nsw i16 %wide, %radius"),"negative arithmetic narrowed");
            require(f.func.body().contains("%a = icmp slt i16 %lower, %wide"),"consumer narrowed");
            for(String hazard:List.of("store i32 %upper, ptr @out","call void @opaque(i32 %wide)",
                    "%ptr = getelementptr i8, ptr @out, i32 %wide","%keep = phi i32 [ %wide, %entry ]")) {
                var blocked=fixture(hazard);var before=List.copyOf(blocked.func.body());blocked.narrowClosedIntegerExpressions();
                require(blocked.func.body().equals(before),"closed group barrier "+hazard);
            }
            var unsigned=fixture("%byte = trunc i32 %upper to i8");unsigned.func.body().replaceAll(s->s.replace("icmp slt","icmp ult"));
            var before=List.copyOf(unsigned.func.body());unsigned.narrowClosedIntegerExpressions();
            require(unsigned.func.body().equals(before),"unsigned negative group rejected");
        } finally {if(old==null)System.clearProperty("ngpc.narrowIntegerExpressions");else System.setProperty("ngpc.narrowIntegerExpressions",old);}
        System.out.println("Ir2Tlcs900IntegerNarrowingTest: PASS ("+checks+" checks)");
        if(Arrays.asList(args).contains("--assemble")) {
            System.setProperty("ngpc.rangeTestAdmission","ngpc.narrowIntegerExpressions");
            try {Ir2Tlcs900RangeCompareTest.main(new String[]{"--assemble"});}
            finally {System.clearProperty("ngpc.rangeTestAdmission");}
        }
    }
}