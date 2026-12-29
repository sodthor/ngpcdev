import java.util.*;
import java.util.regex.*;

/** Thread conditional and unconditional branches through jump trampolines,
 *  using exact 16-state (S, Z, V, C) flag tracking to prove conditional targets
 *  always taken or always not taken without ever widening JR/JRL. */
final class AsmOptimizerJumpThreading {
    private static final String SYMBOL="[A-Za-z_.$][\\w.$]*";
    private static final String COND="z|nz|c|nc|eq|ne|lt|le|gt|ge|ult|ule|ugt|uge|ov|nov|mi|pl|p|m|pe|po";
    private static final Pattern CONDITIONAL=Pattern.compile("(jr|jrl|jp) ("+COND+"), ("+SYMBOL+")");
    private static final Pattern UNCONDITIONAL=Pattern.compile("(jr|jrl|jp) ("+SYMBOL+")");
    private static final Pattern DJNZ=Pattern.compile("djnz ([^,]+), ("+SYMBOL+")");
    private static final Pattern RET_COND=Pattern.compile("ret ("+COND+")");
    private static final Pattern REG_OR=Pattern.compile("or ([a-z0-9]+), (\\S+)");
    private static final Pattern REG_AND_XOR=Pattern.compile("(?:and|xor) ([a-z0-9]+), .+");
    private static final int ALL_STATES=0xFFFF;

    private static String code(String raw) {
        return AsmOptimizerSmallAddressOps.normalizeCode(raw,false);
    }

    /** 16-bit mask over (S=8, Z=4, V=2, C=1) flag states where condition {@code cc} holds. */
    static int condMask(String cc) {
        int mask=0;
        for(int s=0;s<16;s++) {
            boolean sf=(s&8)!=0, zf=(s&4)!=0, vf=(s&2)!=0, cf=(s&1)!=0;
            boolean ok=switch(cc.toLowerCase(Locale.ROOT)) {
                case "f" -> false;
                case "t" -> true;
                case "lt" -> sf!=vf;
                case "le" -> zf||(sf!=vf);
                case "ule" -> cf||zf;
                case "ov","pe" -> vf;
                case "mi","m" -> sf;
                case "z","eq" -> zf;
                case "c","ult" -> cf;
                case "ge" -> sf==vf;
                case "gt" -> !zf&&(sf==vf);
                case "ugt" -> !cf&&!zf;
                case "nov","po" -> !vf;
                case "pl","p" -> !sf;
                case "nz","ne" -> !zf;
                case "nc","uge" -> !cf;
                default -> false;
            };
            if(ok)mask|=1<<s;
        }
        return mask;
    }

    private static int projectCarry(int mask,int carryBit) {
        int out=0;
        for(int s=0;s<16;s++)if((mask&(1<<s))!=0)out|=1<<((s&~1)|carryBit);
        return out;
    }

    private static int flipCarry(int mask) {
        int out=0;
        for(int s=0;s<16;s++)if((mask&(1<<s))!=0)out|=1<<(s^1);
        return out;
    }

    private static boolean preservesFlags(String cl) {
        if(cl.equals("nop"))return true;
        if(cl.matches("(?:ld[bwl]?|lda|extz|exts|set|res|djnz|pushw?) .+"))return true;
        if(cl.matches("pop .+")&&!cl.matches(".*\\b(?:sr|f|rfp|af)\\b.*"))return true;
        if(cl.matches("ex .+")&&!cl.contains("'")&&!cl.matches(".*\\b(?:sr|f|rfp|af)\\b.*"))return true;
        if(cl.matches("(?:inc|dec) [^,]+, x?(?:wa|bc|de|hl|ix|iy|iz|sp)"))return true;
        return false;
    }

    private static int[] computeEntryFlags(List<String> lines,Map<String,String> verbatim) {
        int n=lines.size();
        int[] entry=new int[n];
        int possible=ALL_STATES;
        for(int i=0;i<n;i++) {
            String resolved=verbatim.getOrDefault(lines.get(i),lines.get(i));
            String c=code(resolved);
            if(c.isEmpty()){entry[i]=possible;continue;}
            if(c.matches(SYMBOL+":")){possible=ALL_STATES;entry[i]=possible;continue;}
            if(c.matches(SYMBOL+":.*"))possible=ALL_STATES;
            entry[i]=possible;
            String cl=c.toLowerCase(Locale.ROOT);
            if(cl.equals("rcf"))possible=projectCarry(possible,0);
            else if(cl.equals("scf"))possible=projectCarry(possible,1);
            else if(cl.equals("ccf"))possible=flipCarry(possible);
            else {
                Matcher cm=CONDITIONAL.matcher(cl), rm=RET_COND.matcher(cl);
                if(cm.matches())possible&=~condMask(cm.group(2));
                else if(rm.matches())possible&=~condMask(rm.group(1));
                else if(cl.equals("ret")||cl.equals("reti")||UNCONDITIONAL.matcher(cl).matches())possible=ALL_STATES;
                else {
                    Matcher om=REG_OR.matcher(cl), am=REG_AND_XOR.matcher(cl);
                    if(om.matches()&&!AsmPatterns.registerBytes(om.group(1)).isEmpty()) {
                        var imm=AsmOptimizer.parseAsmImmediate(om.group(2));
                        int width=AsmPatterns.registerBytes(om.group(1)).size();
                        long mask=width==1?0xFFL:width==2?0xFFFFL:0xFFFFFFFFL;
                        int m=projectCarry(ALL_STATES,0);
                        if(imm.isPresent()&&(imm.getAsLong()&mask)!=0)m&=~condMask("z");
                        possible=m;
                    } else if(am.matches()&&!AsmPatterns.registerBytes(am.group(1)).isEmpty()) {
                        possible=projectCarry(ALL_STATES,0);
                    } else if(!preservesFlags(cl)) {
                        possible=ALL_STATES;
                    }
                }
            }
        }
        return entry;
    }

    private static int spanBound(List<String> lines,Map<String,String> verbatim,int from,int target,int selfBytes) {
        long bound=target<=from?selfBytes:0;
        int first=target<=from?target:from+1, end=target<=from?from:target;
        for(int i=first;i<end;i++) {
            String raw=lines.get(i);
            if(raw==AsmOptimizerSmallAddressOps.DELETED)continue;
            String resolved=verbatim.getOrDefault(raw,raw);
            int bytes=AsmOptimizerRelativeTransfers.instructionBytes(resolved);
            if(bytes<0)return -1;
            bound+=bytes;if(bound>32768)return -1;
        }
        return (int)bound;
    }

    private static boolean inRange(List<String> out,Map<String,String> verbatim,Map<String,Integer> labels,
                                   Set<String> duplicates,int from,String op,String target) {
        if(duplicates.contains(target)||!AsmPatterns.registerBytes(target).isEmpty())return false;
        if(op.equals("jp"))return true;
        Integer at=labels.get(target);
        if(at==null)return false;
        int selfBytes=op.equals("jr")?2:3;
        int bound=spanBound(out,verbatim,from,at,selfBytes);
        int limit=(op.equals("jr")||op.equals("djnz"))?(at<=from?128:127):(at<=from?32768:32767);
        return bound>=0&&bound<=limit;
    }

    static List<String> fold(List<String> lines) { return fold(lines,Map.of()); }
    static List<String> fold(List<String> lines,Map<String,String> verbatim) {
        List<String> out=new ArrayList<>(lines);
        Map<String,Integer> labels=new HashMap<>();Set<String> duplicates=new HashSet<>();
        for(int n=0;n<out.size();n++) {
            String c=code(out.get(n));
            if(c.matches(SYMBOL+":")) {
                String name=c.substring(0,c.length()-1);if(labels.put(name,n)!=null)duplicates.add(name);
            }
        }
        int[] entryFlags=computeEntryFlags(out,verbatim);
        for(int i=0;i<out.size();i++) {
            String raw=out.get(i);
            if(verbatim.containsKey(raw))continue;
            String c=code(raw);
            Matcher retCond=RET_COND.matcher(c);
            if(retCond.matches()) {
                int m=condMask(retCond.group(1));
                int comment=raw.indexOf(';');
                String indent=raw.substring(0,raw.length()-raw.stripLeading().length());
                if((entryFlags[i]&m)==0) {
                    out.set(i,comment<0?AsmOptimizerSmallAddressOps.DELETED:(indent+raw.substring(comment)));
                } else if((entryFlags[i]&~m)==0) {
                    out.set(i,indent+"ret"+(comment<0?"":" "+raw.substring(comment)));
                }
                continue;
            }
            Matcher condBranch=CONDITIONAL.matcher(c);
            Matcher uncondBranch=condBranch.matches()?null:UNCONDITIONAL.matcher(c);
            Matcher djnzBranch=(condBranch.matches()||(uncondBranch!=null&&uncondBranch.matches()))?null:DJNZ.matcher(c);
            String op, cond, djnzReg=null, origTarget;
            if(condBranch.matches()) {
                op=condBranch.group(1);cond=condBranch.group(2);origTarget=condBranch.group(3);
            } else if(uncondBranch!=null&&uncondBranch.matches()) {
                op=uncondBranch.group(1);cond=null;origTarget=uncondBranch.group(2);
                if(!AsmPatterns.registerBytes(origTarget).isEmpty())continue;
            } else if(djnzBranch!=null&&djnzBranch.matches()) {
                op="djnz";cond=null;djnzReg=djnzBranch.group(1);origTarget=djnzBranch.group(2);
                if(!AsmPatterns.registerBytes(origTarget).isEmpty())continue;
            } else {
                continue;
            }
            boolean simplifiedCond=false;
            if(cond!=null) {
                int m=condMask(cond);
                if((entryFlags[i]&m)==0) {
                    // Provably never taken (e.g. `scf; jr nc, L` or `rcf; jr c, L`): delete dead branch.
                    int comment=raw.indexOf(';');
                    String indent=raw.substring(0,raw.length()-raw.stripLeading().length());
                    out.set(i,comment<0?AsmOptimizerSmallAddressOps.DELETED:(indent+raw.substring(comment)));
                    continue;
                }
                if((entryFlags[i]&~m)==0) {
                    // Provably always taken (e.g. `rcf; jr nc, L` -> `jr L`): drop condition, keep opcode width.
                    cond=null;
                    simplifiedCond=true;
                }
            }
            int possible=cond==null?entryFlags[i]:(entryFlags[i]&condMask(cond));
            if(possible==0)continue;
            String target=origTarget, bestTarget=null;
            Set<String> seen=new HashSet<>();boolean safe=true;
            for(int depth=0;depth<32;depth++) {
                if(!seen.add(target)||duplicates.contains(target)){safe=false;break;}
                Integer at=labels.get(target);if(at==null)break;
                int next=at+1;
                while(next<out.size()&&(code(out.get(next)).isEmpty()||code(out.get(next)).matches(SYMBOL+":")))next++;
                if(next>=out.size())break;
                String nextCode=code(verbatim.getOrDefault(out.get(next),out.get(next)));
                Matcher tailUncond=UNCONDITIONAL.matcher(nextCode);
                Matcher tailCond=tailUncond.matches()?null:CONDITIONAL.matcher(nextCode);
                String nextTarget=null;
                if(tailUncond.matches()) {
                    String cand=tailUncond.group(2);
                    if(!AsmPatterns.registerBytes(cand).isEmpty())break;
                    nextTarget=cand;
                } else if(tailCond!=null&&tailCond.matches()) {
                    int m2=condMask(tailCond.group(2));
                    if((possible&~m2)==0) {
                        nextTarget=tailCond.group(3);
                    } else if((possible&m2)==0) {
                        int fall=next+1;
                        while(fall<out.size()&&code(out.get(fall)).isEmpty())fall++;
                        if(fall<out.size()&&code(out.get(fall)).matches(SYMBOL+":")) {
                            String fallLbl=code(out.get(fall));
                            fallLbl=fallLbl.substring(0,fallLbl.length()-1);
                            if(!duplicates.contains(fallLbl))nextTarget=fallLbl;
                        }
                    }
                }
                if(nextTarget==null)break;
                target=nextTarget;
                if(inRange(out,verbatim,labels,duplicates,i,op,target))bestTarget=target;
                if(depth==31)safe=false;
            }
            String finalTarget=(safe&&bestTarget!=null)?bestTarget:origTarget;
            if(!simplifiedCond&&finalTarget.equals(origTarget))continue;
            // Preserve the source branch form. In particular, never widen JR:
            // leave its trampoline in place when the direct target is too far.
            int comment=raw.indexOf(';');
            String indent=raw.substring(0,raw.length()-raw.stripLeading().length());
            String prefix=djnzReg!=null?(op+" "+djnzReg+", "):(op+" "+(cond==null?"":cond+", "));
            out.set(i,indent+prefix+finalTarget+(comment<0?"":" "+raw.substring(comment)));
        }
        AsmOptimizerSmallAddressOps.compact(out);
        return out;
    }
}
