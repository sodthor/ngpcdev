import java.util.*;

public final class Ir2Tlcs900SwitchEdgeTest {
    private static void require(boolean ok,String message) { if(!ok)throw new AssertionError(message); }
    public static void main(String[] args) {
        var block=new Ir2Tlcs900.FuncTranslator.BasicBlock("entry",new ArrayList<>(List.of(
            "switch i8 %v, label %fallback [","i8 1, label %shared","i8 2, label %shared","i8 -1, label %negative",
            "]")));
        require(new LinkedHashSet<>(Ir2Tlcs900.FuncTranslator.successorsOf(block)).equals(
            new LinkedHashSet<>(List.of("fallback","shared","negative"))),"all switch successors included in liveness");
        var ft=new Ir2Tlcs900.FuncTranslator(new Ir2Tlcs900.IrFunction("probe","void","",new ArrayList<>()),Set.of(),Map.of());
        ft.currentBlock=block;ft.currentInstrIndex=0;
        ft.regOnly.add("v");ft.waSlotName="v";ft.waSlotBits=8;
        ft.slots.put("a",new int[]{0,4});ft.slots.put("b",new int[]{4,4});ft.slots.put("c",new int[]{8,4});
        ft.phiCopiesByPred=new LinkedHashMap<>();
        ft.phiCopiesByPred.put("entry",new ArrayList<>(List.of(
            new Ir2Tlcs900.FuncTranslator.PhiCopy("shared","a","i32","31"),
            new Ir2Tlcs900.FuncTranslator.PhiCopy("negative","b","i32","47"),
            new Ir2Tlcs900.FuncTranslator.PhiCopy("fallback","c","i32","59"))));
        ft.emitSwitch("i8","v","fallback",Map.of());
        int firstStore=-1,lastComparison=-1;
        for(int i=0;i<ft.out.size();i++) {
            if(ft.out.get(i).startsWith("\tcp "))lastComparison=i;
            if(firstStore<0&&ft.out.get(i).contains("ld (xsp+"))firstStore=i;
        }
        require(firstStore>lastComparison,"all decisions precede PHI writes");
        require(ft.out.stream().filter(s->s.startsWith(ft.bbPrefix+"switch_edge_")&&s.endsWith(":")).count()==3,"one stub per distinct successor");
        var matches=ft.out.stream().filter(s->s.startsWith("\tjrl Z,")).toList();
        require(matches.get(0).equals(matches.get(1)),"shared case successor shares stub");
        require(ft.out.stream().filter(s->s.contains("ld (xsp+")).count()==3,"each edge copy emitted once");
        var repeated=new Ir2Tlcs900.FuncTranslator(new Ir2Tlcs900.IrFunction("probe","void","",new ArrayList<>(List.of(
            "define void @probe() {","entry:","switch i8 %v, label %shared [","i8 1, label %shared", "]",
            "shared:","%a = phi i32 [ 31, %entry ], [ 31, %entry ]","ret void","}"))),Set.of(),Map.of());
        repeated.scanPhis();
        require(repeated.phiCopiesByPred.get("entry").size()==1,"duplicate switch incoming assignment is emitted once");
        System.out.println("Ir2Tlcs900SwitchEdgeTest: PASS (6 checks)");
    }
}