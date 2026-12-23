import java.util.*;
import java.util.regex.*;

/** Thread conditional branches through label-only unconditional trampolines. */
final class AsmOptimizerJumpThreading {
    private static final String SYMBOL="[A-Za-z_.$][\\w.$]*";
    private static String code(String raw) {
        return AsmPatterns.stripComment(raw).replaceAll("\\s+"," ").replaceAll("\\s*,\\s*",", ");
    }
    private static int spanBound(List<String> lines,int from,int target) {
        long bound=0;
        int first=target<from?target:from+1, end=target<from?from+1:target;
        for(int i=first;i<end;i++) {
            String c=code(lines.get(i));
            int bytes=AsmOptimizer.conservativeInstructionBytes(c);
            if(bytes<0)return -1;
            // Inflate instruction bounds for extended/banked/conditional forms;
            // data sizes and labels need no extra allowance.
            if(bytes>0&&!c.matches("(?:db|dw|dd) .+"))bytes+=4;
            bound+=bytes;if(bound>32767)return -1;
        }
        return (int)bound;
    }
    static List<String> fold(List<String> lines) {
        List<String> out=new ArrayList<>(lines);
        Pattern conditional=Pattern.compile("(jr|jrl|jp) (z|nz|c|nc|eq|ne|lt|le|gt|ge|ult|ule|ugt|uge|ov|nov|mi|pl|p|m), ("+SYMBOL+")");
        Pattern jump=Pattern.compile("(?:jr|jrl|jp) ("+SYMBOL+")");
        Map<String,Integer> labels=new HashMap<>();Set<String> duplicates=new HashSet<>();
        for(int n=0;n<out.size();n++) {
            String c=code(out.get(n));
            if(c.matches(SYMBOL+":")) {
                String name=c.substring(0,c.length()-1);if(labels.put(name,n)!=null)duplicates.add(name);
            }
        }
        for(int i=0;i<out.size();i++) {
            Matcher branch=conditional.matcher(code(out.get(i)));if(!branch.matches())continue;
            String target=branch.group(3);Set<String> seen=new HashSet<>();boolean safe=true,changed=false;
            for(int depth=0;depth<32;depth++) {
                if(!seen.add(target)||duplicates.contains(target)){safe=false;break;}
                Integer at=labels.get(target);if(at==null){safe=false;break;}
                int next=at+1;
                while(next<out.size()&&(code(out.get(next)).isEmpty()||code(out.get(next)).matches(SYMBOL+":")))next++;
                if(next>=out.size())break;
                Matcher tail=jump.matcher(code(out.get(next)));if(!tail.matches())break;
                target=tail.group(1);changed=true;
                if(depth==31)safe=false;
            }
            if(!safe||!changed||!labels.containsKey(target))continue;
            int bound=spanBound(out,i,labels.get(target));if(bound<0)continue;
            String op=bound<=120?"jr":"jrl";
            String raw=out.get(i);int comment=raw.indexOf(';');
            out.set(i,raw.substring(0,raw.length()-raw.stripLeading().length())+op+" "+branch.group(2)+", "+target
                    +(comment<0?"":" "+raw.substring(comment)));
        }
        return out;
    }
}
