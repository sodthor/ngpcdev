import java.util.*;

/** Short circuit register-only comparison conjunctions in generated assembly. */
final class AsmOptimizerBooleanBranches {
    private AsmOptimizerBooleanBranches() {}
    private static String core(String s) { return s.split(";",2)[0].strip().toLowerCase(Locale.ROOT); }
    private static String inverse(String cc) {
        return switch(cc) {
            case "lt" -> "ge"; case "ge" -> "lt";
            case "ugt" -> "ule"; case "ule" -> "ugt";
            case "c","ult" -> "nc"; case "nc","uge" -> "c";
            case "z","eq" -> "nz"; case "nz","ne" -> "z";
            default -> "";
        };
    }
    static List<String> run(List<String> lines) {
        var out=new ArrayList<>(lines);
        if(!lines.contains(AsmPatterns.BANK_ZERO_ABI))return out;
        for(int start=out.size()-1;start>=0;start--) {
            if(!core(out.get(start)).matches("_[\\w.$]+:"))continue;
            int end=start+1;
            while(end<out.size()&&!core(out.get(end)).matches("_[\\w.$]+:")&&!core(out.get(end)).equals("end"))end++;
            if(out.subList(Math.max(0,start-2),end).stream().anyMatch(s->s.startsWith(AsmOptimizer.PROTECTED_BEGIN)))continue;
            var positions=new ArrayList<Integer>();
            for(int at=start+1;at<end;at++)if(!core(out.get(at)).isEmpty())positions.add(at);
            for(int k=0;k+9<positions.size();k++) {
                int first=positions.get(k);var cp=AsmPatterns.parse(out.get(first));
                var scc=AsmPatterns.parse(out.get(positions.get(k+1)));
                var save=AsmPatterns.parse(out.get(positions.get(k+2)));
                String a=scc.right(),temp=save.left(),not=inverse(scc.left());
                if(!cp.op().equals("cp")||AsmPatterns.registerBytes(cp.left()).isEmpty()
                        ||AsmPatterns.registerBytes(cp.right()).isEmpty()||!scc.op().equals("scc")||not.isEmpty()
                        ||AsmPatterns.registerBytes(a).size()!=1||AsmPatterns.registerBytes(temp).size()!=1
                        ||!save.equals(new AsmPatterns.Instruction("ld",temp,a))
                        ||!Collections.disjoint(AsmPatterns.registerBytes(a),AsmPatterns.registerBytes(temp)))continue;
                var taint=new HashSet<>(AsmPatterns.registerBytes(a));taint.addAll(AsmPatterns.registerBytes(temp));
                // Retain the first materialized boolean: it may be a preserved
                // banked home whose exit liveness cannot be discarded.
                var changed=new HashSet<>(AsmPatterns.registerBytes(a));int second=k+3;
                for(;second<positions.size()&&second<k+10;second++) {
                    var n=AsmPatterns.parse(out.get(positions.get(second)));
                    if(n.op().equals("cp"))break;
                    // Skipped instructions are register-only, never loads from
                    // memory, stack changes, calls or alternate entries.
                    if(!n.op().matches("ld|add|sub")||AsmPatterns.registerBytes(n.left()).isEmpty()
                            ||AsmPatterns.registerBytes(n.right()).isEmpty()
                            ||!Collections.disjoint(AsmPatterns.registerBytes(n.left()),AsmPatterns.registerBytes(temp))
                            ||!Collections.disjoint(AsmPatterns.registerBytes(n.right()),taint)
                            ||!n.op().equals("ld")&&!Collections.disjoint(AsmPatterns.registerBytes(n.left()),taint))break;
                    changed.addAll(AsmPatterns.registerBytes(n.left()));
                    taint.removeAll(AsmPatterns.registerBytes(n.left()));
                }
                if(second==k+3||second+5>=positions.size())continue;
                var cp2=AsmPatterns.parse(out.get(positions.get(second)));
                var scc2=AsmPatterns.parse(out.get(positions.get(second+1)));
                var copy2=AsmPatterns.parse(out.get(positions.get(second+2)));
                var restore=AsmPatterns.parse(out.get(positions.get(second+3)));
                var and=AsmPatterns.parse(out.get(positions.get(second+4)));
                var branch=AsmPatterns.parse(out.get(positions.get(second+5)));
                String b=copy2.left();int last=positions.get(second+5);
                if(!cp2.op().equals("cp")||AsmPatterns.registerBytes(cp2.left()).isEmpty()
                        ||AsmPatterns.registerBytes(cp2.right()).isEmpty()
                        ||!Collections.disjoint(AsmPatterns.operandBytes(core(out.get(positions.get(second)))),taint)
                        ||!scc2.op().equals("scc")||!scc2.right().equals(a)||inverse(scc2.left()).isEmpty()
                        ||AsmPatterns.registerBytes(b).size()!=1||!Collections.disjoint(AsmPatterns.registerBytes(b),AsmPatterns.registerBytes(temp))
                        ||!Collections.disjoint(AsmPatterns.registerBytes(b),AsmPatterns.registerBytes(a))
                        ||!copy2.equals(new AsmPatterns.Instruction("ld",b,a))
                        ||!restore.equals(new AsmPatterns.Instruction("ld",a,temp))
                        ||!and.equals(new AsmPatterns.Instruction("and",a,b))
                        ||!branch.op().matches("jr|jrl")||!branch.left().equals("nz")
                        ||!AsmOptimizer.flagsDeadOnBranchSuccessors(out,last,branch.right()))continue;
                changed.addAll(AsmPatterns.registerBytes(b));
                if(!AsmPatterns.lanesDeadAfterInFunction(out,last,changed))continue;
                String label=".Lasm_bool_false_"+first;
                var existing=new HashSet<String>();for(String s:out)existing.add(core(s));
                while(existing.contains(labelCandidate(label)))label+="_";
                out.set(positions.get(k+2),out.get(positions.get(k+2))+"\n\tjrl "+not+", "+label);
                for(int j=second+1;j<=second+4;j++)out.set(positions.get(j),AsmPatterns.emit(out.get(positions.get(j)),"; removed conjunction boolean"));
                String original=out.get(last).split(";",2)[0];
                String target=original.substring(original.indexOf(',')+1).strip();
                out.set(last,AsmPatterns.emit(out.get(last),branch.op()+" "+scc2.left()+", "+target)+"\n"+label+":");
                k=second+5;
            }
        }
        var flat=new ArrayList<String>();for(String s:out)flat.addAll(Arrays.asList(s.split("\n",-1)));
        return flat;
    }
    private static String labelCandidate(String label) { return label.toLowerCase(Locale.ROOT)+":"; }

    private static String inverseCondition(String cc) {
        return switch(cc) {
            case "lt" -> "ge"; case "ge" -> "lt"; case "le" -> "gt"; case "gt" -> "le";
            case "ugt" -> "ule"; case "ule" -> "ugt";
            case "c","ult" -> "nc"; case "nc","uge" -> "c";
            case "z","eq" -> "nz"; case "nz","ne" -> "z";
            case "mi","m" -> "pl"; case "pl","p" -> "mi";
            case "ov","pe" -> "nov"; case "nov","po" -> "ov";
            default -> "";
        };
    }

    /** `scc cc,r; [ld x,r]...; or r,r|and r,r|cp r,0; jr z|nz` branches on the flags
     * SCC already read. LD and SCC leave flags intact; the test is removed only when
     * no successor observes the flags it would have produced. */
    static List<String> branchOnSetCondition(List<String> lines) {
        var out=new ArrayList<>(lines);
        if(!lines.contains(AsmPatterns.BANK_ZERO_ABI))return out;
        boolean fenced=false;
        for(int i=0;i<out.size();i++) {
            String line=out.get(i);
            if(line.startsWith(AsmOptimizer.PROTECTED_BEGIN)){fenced=true;continue;}
            if(line.startsWith(AsmOptimizer.PROTECTED_END)){fenced=false;continue;}
            if(fenced)continue;
            var scc=AsmPatterns.parse(line);
            if(!scc.op().equals("scc"))continue;
            String r=scc.right(),cc=scc.left(),not=inverseCondition(cc);
            var lanes=AsmPatterns.registerBytes(r);
            if(lanes.size()!=1||not.isEmpty())continue;
            int at=i+1,copies=0;
            var storedBytes=new HashSet<String>();
            for(;at<out.size()&&copies<=4;at++) {
                String text=core(out.get(at));
                if(text.isEmpty())continue;
                var n=AsmPatterns.parse(out.get(at));
                if(!n.op().equals("ld")||!n.right().equals(r)
                        ||!Collections.disjoint(AsmPatterns.registerBytes(n.left()),lanes))break;
                if(n.left().matches("\\(xsp\\+\\d+\\)"))storedBytes.add(n.left());
                copies++;
            }
            if(at>=out.size())continue;
            var test=AsmPatterns.parse(out.get(at));
            boolean isTest=test.left().equals(r)&&(test.op().matches("or|and")&&test.right().equals(r)
                ||test.op().equals("cp")&&AsmOptimizer.parseAsmImmediate(test.right()).orElse(-1)==0);
            isTest |= test.op().equals("cpb") && storedBytes.contains(test.left())
                && AsmOptimizer.parseAsmImmediate(test.right()).orElse(-1)==0;
            if(!isTest)continue;
            int branchAt=at+1;
            while(branchAt<out.size()&&core(out.get(branchAt)).isEmpty())branchAt++;
            if(branchAt>=out.size())continue;
            var branch=AsmPatterns.parse(out.get(branchAt));
            if(!branch.op().matches("jr|jrl")||!branch.left().matches("z|nz|eq|ne"))continue;
            if(!AsmOptimizer.flagsDeadOnBranchSuccessors(out,branchAt,branch.right()))continue;
            String condition=branch.left().matches("nz|ne")?cc:not;
            String original=out.get(branchAt).split(";",2)[0];
            String target=original.substring(original.indexOf(',')+1).strip();
            out.set(branchAt,AsmPatterns.emit(out.get(branchAt),branch.op()+" "+condition+", "+target));
            out.set(at,AsmPatterns.emit(out.get(at),"; branch uses set condition flags"));
            i=branchAt;
        }
        return out;
    }
}
