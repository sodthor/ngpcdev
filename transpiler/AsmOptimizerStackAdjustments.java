import java.util.*;

/** Final stack encoding selection, preserving both flags and 32-bit SP values. */
final class AsmOptimizerStackAdjustments {
    private AsmOptimizerStackAdjustments() {}
    private record Range(long lo,long hi) {
        boolean canonical() { return lo>=0 && hi<=0xffffffL; }
    }
    private static final Range UNKNOWN=new Range(0,0xffffffffL);
    private static AsmPatterns.Instruction at(List<String> lines,int i) {
        return AsmPatterns.parseCore(AsmPatterns.coreLower(lines.get(i)));
    }
    private static Range shift(Range r,long amount,long mask) {
        if(r==null)return UNKNOWN;
        long lo=r.lo()+amount,hi=r.hi()+amount,period=mask+1;
        return Math.floorDiv(lo,period)==Math.floorDiv(hi,period)
            ?new Range(lo&mask,hi&mask):new Range(0,mask);
    }
    private static boolean canonicalResult(Range r,long delta) {
        return shift(r,delta,0xffffffffL).canonical();
    }
    static Set<Integer> canonicalLdaPositions(List<String> lines) {
        Range[] before = ranges(lines);
        Set<Integer> positions = new HashSet<>();
        for (int i = 0; i < lines.size(); i++) {
            var n = at(lines, i);
            Long delta = AsmPatterns.compactStackDelta(n);
            if (n.op().equals("lda") && delta != null && canonicalResult(before[i], delta)) positions.add(i);
        }
        return positions;
    }
    static List<String> select(List<String> lines) {
        var out=AsmPatterns.workingCopy(lines);
        if(!lines.contains(AsmPatterns.BANK_ZERO_ABI)
            ||!Boolean.parseBoolean(System.getProperty("ngpc.compactStackAdjustments","true")))return out;
        Range[] before=ranges(lines);
        for(int i=0;i<out.size();i++) {
            var n=at(out,i);Long delta=AsmPatterns.compactStackDelta(n);
            if(delta==null||delta==0||delta<-32768||delta>32767)continue;
            boolean arithmetic=n.op().matches("add|sub");
            if(arithmetic&&!(AsmPatterns.flagsDeadAlongSuccessors(out,i)
                ||AsmPatterns.saveFlagsKilledBeforeReadFull(out,i+1)))continue;
            boolean canonical=canonicalResult(before[i],delta);
            String selected=null;
            if(n.op().equals("lda")) {
                // LDA truncates to 24 bits; INC/DEC must not retain a nonzero high byte.
                if(Math.abs(delta)>8||canonical)selected=AsmPatterns.compactStackEncoding(delta);
            } else if(Math.abs(delta)<=8||canonical) selected=AsmPatterns.compactStackEncoding(delta);
            else if(arithmetic&&Math.abs(delta)<=16) {
                String op=delta>0?"inc":"dec";
                selected=op+" 8, xsp\n\t"+op+" "+(Math.abs(delta)-8)+", xsp";
            }
            if(selected!=null&&!AsmPatterns.parseCore(selected).equals(n))out.set(i,AsmPatterns.emit(out.get(i),selected));
        }
        for(int i=0;i+1<out.size();i++) {
            var a=at(out,i);var b=at(out,i+1);
            if(!a.op().matches("inc|dec|lda")||!b.op().matches("inc|dec|lda"))continue;
            Long x=AsmPatterns.compactStackDelta(a),y=AsmPatterns.compactStackDelta(b);
            if(x==null||y==null)continue;
            long sum=x+y;if(sum==0||sum<-32768||sum>32767)continue;
            boolean hasLda=a.op().equals("lda")||b.op().equals("lda");
            Range actual=transfer(b,transfer(a,before[i],""),"");
            if((hasLda||Math.abs(sum)>8)&&!actual.canonical())continue;
            String selected;
            if(Math.abs(sum)<=8&&hasLda&&!canonicalResult(before[i],sum))
                selected="lda xsp, xsp"+(sum>0?"+":"")+sum;
            else selected=AsmPatterns.compactStackEncoding(sum);
            out.set(i,AsmPatterns.emit(out.get(i),selected));
            // Keep line positions stable for the precomputed range map.
            out.set(i+1,AsmPatterns.emit(out.get(i+1),"; merged stack adjustment"));
        }
        var flat=new ArrayList<String>();for(String s:out)flat.addAll(Arrays.asList(s.split("\n")));
        return flat;
    }
    private static Range transfer(AsmPatterns.Instruction n,Range r,String core) {
        if(r==null)r=UNKNOWN;
        Long delta=AsmPatterns.compactStackDelta(n);
        if(delta!=null)return shift(r,delta,n.op().equals("lda")?0xffffffL:0xffffffffL);
        if(n.op().equals("ld")&&n.left().equals("xsp")) {
            var imm=AsmOptimizer.parseAsmImmediate(n.right());
            if(imm.isPresent()&&imm.getAsLong()>=Integer.MIN_VALUE&&imm.getAsLong()<=0xffffffffL) {
                long value=imm.getAsLong()&0xffffffffL;return new Range(value,value);
            }
            return UNKNOWN;
        }
        if(core.matches(".*\\(\\s*(?:-\\s*xsp|xsp\\s*\\+)\\s*\\).*"))return UNKNOWN;
        if(core.contains("xsp+:"))return UNKNOWN;
        if(n.op().equals("pushw"))return shift(r,-2,0xffffffffL);
        if(n.op().matches("push|pop")) {
            if(n.op().equals("pop")&&n.left().matches("xsp|sp"))return UNKNOWN;
            int size=AsmPatterns.registerBytes(n.left()).size();
            if(size==0&&n.left().equals("sr"))size=2;
            if(size==0)return UNKNOWN;
            return shift(r,n.op().equals("push")?-size:size,0xffffffffL);
        }
        if(n.op().matches("call|calr")&&n.right().isEmpty()&&AsmPatterns.isGlobalName(n.left()))return r;
        if(n.op().matches("ldi|ldir|ldib|ldiw|ldirb|ldirw"))
            return core.matches(".*\\b(?:xsp|sp)\\b.*")?UNKNOWN:r;
        if(n.op().equals("djnz")&&!n.right().isEmpty()&&n.left().matches("xsp|sp"))return UNKNOWN;
        if(n.op().isEmpty()||n.op().endsWith(":")||n.op().matches("jr|jrl|jp|djnz|ret|reti|retd"))return r;
        if(!n.op().matches("ld|ldb|ldw|lda|extz|exts|cp|cpb|cpw|bit|add|addb|addw|sub|subb|subw|adc|sbc|and|andb|andw|or|orb|orw|xor|xorb|xorw|inc|dec|incb|decb|incw|decw|sla|sll|srl|sra|scc|set|res|neg|cpl|mul|muls|div|divs|nop"))return UNKNOWN;
        if(n.op().matches("cp|cpb|cpw|bit|nop"))return r;
        String written=n.op().matches("inc|dec|sla|sll|srl|sra|scc|set|res")?n.right():n.left();
        return written.matches("xsp|sp")?UNKNOWN:r;
    }
    private static Range[] ranges(List<String> lines) {
        Range[] in=new Range[lines.size()];
        Range entry=lines.contains(AsmPatterns.STACK_POINTER_ABI)?new Range(16384,28672):UNKNOWN;
        for(int start=0;start<lines.size();start++) {
            if(!AsmPatterns.isGlobalLabelRaw(lines.get(start)))continue;
            int end=start+1;while(end<lines.size()&&!AsmPatterns.isGlobalLabelRaw(lines.get(end)))end++;
            var labels=new HashMap<String,Integer>();boolean valid=true;
            for(int k=start;k<end;k++) {
                String c=AsmPatterns.coreLower(lines.get(k));
                if(c.endsWith(":")&&labels.put(c.substring(0,c.length()-1),k)!=null)valid=false;
            }
            for(int k=start;k<end;k++) {
                var n=at(lines,k);if(!n.op().matches("jr|jrl|jp|djnz"))continue;
                String target=n.right().isEmpty()?n.left():n.right();
                // A qualified local name such as _f.Lbb_x must not be mistaken
                // for an external C tail target when its edge cannot be resolved.
                if(!labels.containsKey(target)&&!target.matches("_[\\w$]+"))valid=false;
            }
            if(!valid){Arrays.fill(in,start,end,UNKNOWN);start=end-1;continue;}
            boolean cEntry=false;
            for(int k=start+1;k<end;k++) {
                if(lines.get(k).stripLeading().startsWith("; function-abi:"))cEntry=true;
                if(!AsmPatterns.coreLower(lines.get(k)).isEmpty())break;
            }
            var work=new ArrayDeque<Integer>();in[start]=cEntry?entry:UNKNOWN;work.add(start);int steps=0;
            while(!work.isEmpty()&&steps++<Math.max(20000,(end-start)*16)) {
                int i=work.removeFirst();var n=at(lines,i);String core=AsmPatterns.coreLower(lines.get(i));
                Range next=lines.get(i).startsWith(";@cc900-block")?UNKNOWN:transfer(n,in[i],core);
                if(n.op().matches("ret|reti|retd|end"))continue;
                if(n.op().matches("jr|jrl|jp|djnz")) {
                    String target=n.right().isEmpty()?n.left():n.right();Integer dest=labels.get(target);
                    if(dest!=null)propagate(in,work,dest,next);
                    if(n.right().isEmpty()&&!n.op().equals("djnz"))continue;
                }
                if(i+1<end)propagate(in,work,i+1,next);
            }
            if(!work.isEmpty())Arrays.fill(in,start,end,UNKNOWN);
            start=end-1;
        }
        return in;
    }
    private static void propagate(Range[] in,ArrayDeque<Integer> work,int i,Range value) {
        Range old=in[i];Range merged=old==null?value:new Range(Math.min(old.lo(),value.lo()),Math.max(old.hi(),value.hi()));
        if(!merged.equals(old)){in[i]=merged;work.add(i);}
    }
}
