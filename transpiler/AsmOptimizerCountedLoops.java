import java.util.*;
import java.util.regex.*;

/** Final counted-loop selection: no legacy analysis runs after emitting DJNZ. */
final class AsmOptimizerCountedLoops {
    private static String code(String line) { return AsmPatterns.stripComment(line); }
    private static boolean dead(List<String> lines, int dec, int branch, int target, Map<String,Integer> labels, boolean changesCarry) {
        ArrayDeque<Integer> work=new ArrayDeque<>(List.of(target,branch+1)); Set<Integer> seen=new HashSet<>();
        while(!work.isEmpty()) {
            int i=work.removeFirst(); if(i>=lines.size()||seen.size()>1000)return false;
            if(!seen.add(i))continue;
            // Model the prospective DJNZ, not the DEC flags it replaces.
            if(i==dec){work.add(target);work.add(branch+1);continue;}
            String c=code(lines.get(i));
            if(c.isEmpty()||c.equals("nop")||c.matches("[a-z_.$][\\w.$]*:")){work.add(i+1);continue;}
            if(c.equals("pop sr")||c.equals("pop f")||c.matches("(?:cp[bw]?|add[bw]?|sub[bw]?|and|or|xor) .+"))continue;
            // Byte INC/DEC overwrite S/Z/H/V/N but preserve C. That kills
            // every flag changed by byte DEC, not the carry changed by SUB.
            if(!changesCarry && (c.matches("(?:incb|decb) .+")
                    || c.matches("inc [^,]+, [wabcdehl]")))continue;
            Matcher jump=Pattern.compile("(?:jr|jrl|jp) ([a-z_.$][\\w.$]*)").matcher(c);
            if(jump.matches()) {Integer t=labels.get(jump.group(1));if(t==null)return false;work.add(t);continue;}
            Matcher loop=Pattern.compile("djnz [^,]+, ([a-z_.$][\\w.$]*)").matcher(c);
            if(loop.matches()){Integer t=labels.get(loop.group(1));if(t==null)return false;work.add(t);work.add(i+1);continue;}
            if(!c.matches("(?:ld[bw]?|lda|extz|exts|inc|dec|pushw?|pop|nop) .+")
                    || c.matches(".*\\b(?:sr|f|rfp|af)\\b.*"))return false;
            work.add(i+1);
        }
        return true;
    }

    static List<String> fold(List<String> lines) {
        List<String> out=new ArrayList<>(lines);
        for(int i=0;i<out.size();i++) {
            String c=code(out.get(i)),reg=null;
            Matcher dec=Pattern.compile("dec (?:1|0x0*1), ([wabcdehl]|wa|bc|de|hl|ix|iy|iz)").matcher(c);
            Matcher sub=Pattern.compile("sub ([wabcdehl]|wa|bc|de|hl|ix|iy|iz), (?:1|0x0*1)").matcher(c);
            if(dec.matches())reg=dec.group(1);else if(sub.matches())reg=sub.group(1);else continue;
            int j=i+1;while(j<out.size()&&code(out.get(j)).isEmpty())j++;
            if(j==out.size())continue;
            Matcher branch=Pattern.compile("(?:jr|jrl|jp) nz, ([a-z_.$][\\w.$]*)").matcher(code(out.get(j)));
            if(!branch.matches())continue;
            Map<String,Integer> labels=new HashMap<>(); Set<String> duplicates=new HashSet<>();
            for(int k=0;k<out.size();k++) {
                String label=code(out.get(k));
                if(label.matches("[a-z_.$][\\w.$]*:")) {
                    String name=label.substring(0,label.length()-1);if(labels.put(name,k)!=null)duplicates.add(name);
                }
            }
            Integer target=labels.get(branch.group(1));
            if(target==null||target>=i||duplicates.contains(branch.group(1)))continue;
            int bound=3;boolean sized=true;
            for(int k=target;k<i;k++) {
                String body=code(out.get(k));
                int bytes=body.matches("djnz .+")?3:AsmOptimizer.conservativeInstructionBytes(out.get(k));
                if(bytes<0){sized=false;break;}bound+=bytes;
            }
            if(!sized||bound>120||!dead(out,i,j,target,labels,sub.matches()))continue;
            String raw=out.get(i);int comment=raw.indexOf(';');
            out.set(i,raw.substring(0,raw.length()-raw.stripLeading().length())+"djnz "+reg+", "+branch.group(1)
                    +(comment<0?"":" "+raw.substring(comment)));
            raw=out.get(j);comment=raw.indexOf(';');
            if(comment<0)out.remove(j);else out.set(j,raw.substring(0,raw.length()-raw.stripLeading().length())+raw.substring(comment));
        }
        return out;
    }
}
