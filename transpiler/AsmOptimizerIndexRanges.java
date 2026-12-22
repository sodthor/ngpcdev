import java.util.*;

/** Must-known bits, including partial-register writes, at each local CFG node. */
final class AsmOptimizerIndexRanges {
    private record Bits(long mask, long value) {
        Bits meet(Bits b) { long m = mask & b.mask & ~(value ^ b.value); return new Bits(m, value & m); }
    }
    private static final Bits UNKNOWN = new Bits(0, 0);
    private static List<String> lanes(String r) {
        var lanes = new ArrayList<>(AsmPatterns.registerBytes(r));
        Collections.sort(lanes); return lanes;
    }
    private static Bits read(Map<String,Bits> state, String r) {
        var lanes = lanes(r); long mask=0, value=0;
        for (int i=0;i<lanes.size();i++) {
            Bits b=state.getOrDefault(lanes.get(i),UNKNOWN);
            mask |= b.mask << (8*i); value |= b.value << (8*i);
        }
        return new Bits(mask,value);
    }
    private static void write(Map<String,Bits> state,String r,Bits value) {
        var lanes=lanes(r);
        state.keySet().removeIf(k -> k.startsWith("signed:")
            && !Collections.disjoint(AsmPatterns.registerBytes(k.substring(7)),lanes));
        for(int i=0;i<lanes.size();i++) {
            Bits b=new Bits((value.mask >>> (8*i)) & 255,(value.value >>> (8*i)) & 255);
            if(b.mask==0)state.remove(lanes.get(i));else state.put(lanes.get(i),b);
        }
    }
    private static long mask(int bits) { return bits==32 ? 0xffffffffL : (1L<<bits)-1; }
    private static Bits source(Map<String,Bits> state,String operand,int width) {
        var imm=AsmOptimizer.parseAsmImmediate(operand);
        return imm.isPresent()?new Bits(mask(width),imm.getAsLong() & mask(width)):read(state,operand);
    }
    private static Map<String,Bits> transfer(Map<String,Bits> input,String raw) {
        var state=new HashMap<>(input); String core=AsmPatterns.coreLower(raw);
        if(raw.startsWith(";@") || raw.startsWith(AsmOptimizer.PROTECTED_BEGIN)
                || raw.startsWith(AsmOptimizer.PROTECTED_END))return new HashMap<>();
        if(core.isEmpty() || core.endsWith(":"))return state;
        if(core.matches(".*(?:\\+\\)|\\(-|\\+\\+|--).*"))return new HashMap<>();
        var n=AsmPatterns.parseCore(core); String op=n.op(),dest=n.left();
        int width=AsmPatterns.width(dest);
        if(op.equals("ld") && width>0) {
            Bits b=source(state,n.right(),width);
            boolean signed=state.containsKey("signed:"+n.right()) && width==32;
            write(state,dest,b);if(signed)state.put("signed:"+dest,new Bits(1,1));return state;
        }
        if(op.matches("extz|exts") && (width==16 || width==32)) {
            int low=width/2; Bits b=read(state,dest);long high=mask(width)^mask(low);
            long known=b.mask & mask(low),value=b.value & mask(low);
            if(op.equals("extz"))known |= high;
            else if((b.mask & (1L<<(low-1)))!=0) {
                known |= high;if((b.value & (1L<<(low-1)))!=0)value |= high;
            }
            write(state,dest,new Bits(known,value));
            if(op.equals("exts") && width==32)state.put("signed:"+dest,new Bits(1,1));return state;
        }
        if(op.matches("and|or|xor") && width>0) {
            Bits a=read(state,dest),b=source(state,n.right(),width);long m,v;
            if(op.equals("and")) {
                long zero=(a.mask & ~a.value)|(b.mask & ~b.value);
                long one=a.mask & a.value & b.mask & b.value;m=zero|one;v=one;
            }else if(op.equals("or")) {
                long one=(a.mask & a.value)|(b.mask & b.value);
                long zero=a.mask & ~a.value & b.mask & ~b.value;m=zero|one;v=one;
            }else {m=a.mask & b.mask;v=(a.value^b.value)&m;}
            if(op.equals("xor") && dest.equals(n.right())) {m=mask(width);v=0;}
            write(state,dest,new Bits(m & mask(width),v & mask(width)));return state;
        }
        if(op.matches("sla|sll|srl|sra")) {
            dest=n.right();width=AsmPatterns.width(dest);long count=AsmOptimizer.parseAsmImmediate(n.left()).orElse(-1);
            if(width==0 || count<1 || count>=width) {write(state,dest,UNKNOWN);return state;}
            Bits b=read(state,dest);int shift=(int)count;long m,v;
            if(op.matches("sla|sll")) {m=(b.mask<<shift)|mask(shift);v=b.value<<shift;}
            else {
                m=b.mask>>>shift;v=b.value>>>shift;long high=mask(width)^mask(width-shift);
                if(op.equals("srl"))m |= high;
                else if((b.mask & (1L<<(width-1)))!=0) {m |= high;if((b.value & (1L<<(width-1)))!=0)v |= high;}
            }
            write(state,dest,new Bits(m & mask(width),v & mask(width)));return state;
        }
        if(op.matches("cp|cpb|cpw|bit|jr|jrl|jp|ret|retc|nop"))return state;
        // Stores are neutral unless their addressing mode updates a register.
        if(op.matches("ld|ldb|ldw|ldl") && dest.startsWith("(")
                && !core.matches(".*(?:\\+\\)|\\(-|\\+\\+|--).*"))return state;
        if(op.matches("add|sub|adc|sbc|lda|pop|neg|cpl") && width>0) {write(state,dest,UNKNOWN);return state;}
        if(op.matches("inc|dec")) {write(state,n.right(),UNKNOWN);return state;}
        // Unknown instructions, implicit writes, calls and bank switches destroy proofs.
        return new HashMap<>();
    }
    private static Map<String,Bits> meet(Map<String,Bits> a,Map<String,Bits> b) {
        var out=new HashMap<String,Bits>();
        for(var e:a.entrySet()) {Bits v=e.getValue().meet(b.getOrDefault(e.getKey(),UNKNOWN));if(v.mask!=0)out.put(e.getKey(),v);}
        return out;
    }
    static List<Set<String>> signedIndices(List<String> lines) {
        var result=new ArrayList<Set<String>>(Collections.nCopies(lines.size(),Set.of()));
        Map<String,Integer> tokens=new HashMap<>();
        var identifiers=java.util.regex.Pattern.compile("[\\w.$]+");
        for(String line:lines) {var m=identifiers.matcher(AsmPatterns.coreLower(line));while(m.find())tokens.merge(m.group(),1,Integer::sum);}
        for(int start=0;start<lines.size();start++) {
            if(!AsmPatterns.isGlobalLabelRaw(lines.get(start)))continue;
            int end=start+1;while(end<lines.size()&&!AsmPatterns.isGlobalLabelRaw(lines.get(end)))end++;
            Map<String,Integer> labels=new HashMap<>();boolean valid=true;
            for(int k=start;k<end;k++) {String c=AsmPatterns.coreLower(lines.get(k));if(c.endsWith(":")) {
                if(labels.put(c.substring(0,c.length()-1),k)!=null)valid=false;
            }}
            if(!valid){start=end-1;continue;}
            var states=new ArrayList<Map<String,Bits>>(Collections.nCopies(end-start,null));
            states.set(0,new HashMap<>());var queue=new ArrayDeque<Integer>();queue.add(start);
            // Any label referenced outside local branches is an additional unknown entry.
            for(var label:labels.entrySet()) {
                String name=label.getKey();int references=tokens.getOrDefault(name,0),branches=0;
                for(int k=start;k<end;k++) {var n=AsmPatterns.parseCore(AsmPatterns.coreLower(lines.get(k)));
                    if(n.op().matches("jr|jrl|jp|djnz") && (n.right().isEmpty()?n.left():n.right()).equals(name))branches++;
                }
                if(references!=branches+1) {states.set(label.getValue()-start,new HashMap<>());queue.add(label.getValue());}
            }
            int steps=0;
            while(!queue.isEmpty() && ++steps<100000) {
                int k=queue.removeFirst();var state=states.get(k-start);if(state==null)continue;
                var output=transfer(state,lines.get(k));var n=AsmPatterns.parseCore(AsmPatterns.coreLower(lines.get(k)));
                var successors=new ArrayList<Integer>();
                if(n.op().matches("jr|jrl|jp|djnz")) {
                    String target=n.right().isEmpty()?n.left():n.right();Integer dest=labels.get(target);
                    if(dest!=null)successors.add(dest);
                    else if(!target.matches("_[\\w$]+")) {valid=false;break;}
                    if(!n.right().isEmpty() || n.op().equals("djnz"))successors.add(k+1);
                }else if(!n.op().matches("ret|reti|retd|halt"))successors.add(k+1);
                for(int successor:successors) {
                    if(successor>=end)continue;int index=successor-start;var old=states.get(index);
                    var joined=old==null?new HashMap<>(output):meet(old,output);
                    if(!joined.equals(old)) {states.set(index,joined);queue.add(successor);}
                }
            }
            if(valid && queue.isEmpty())for(int k=start;k<end;k++) {
                var state=states.get(k-start);if(state==null)continue;var signed=new HashSet<String>();
                for(String r:List.of("xwa","xbc","xde","xhl","xix","xiy","xiz")) {
                    // Only bits 0..23 reach memory addressing. The high byte of
                    // ADD's result may differ because the caller proves address-only use.
                    Bits b=read(state,r);long required=0x00ff8000L;
                    if(state.containsKey("signed:"+r) || (b.mask & required)==required
                            && ((b.value & required)==0 || (b.value & required)==required))signed.add(r);
                }
                result.set(k,signed);
            }
            start=end-1;
        }
        return result;
    }
}
