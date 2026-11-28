package sim.tests;

import java.nio.file.*;

/** Profile accounting/serialization checks without a game ROM dependency. */
public final class Pdroms3CodegenProfileTest {
    public static void main(String[] args) throws Exception {
        var profile=new Pdroms3CodegenBench.Profile();
        long[] first=profile.instruction(0x200000);
        first[0]=2;first[1]=40;first[4]=6;
        profile.access(0x200000,0x6afc,false);
        profile.access(0x200000,0x6afd,false);
        long[] second=profile.instruction(0x200003);
        second[0]=1;second[1]=25;second[4]=3;
        profile.access(0x200003,0x6af8,true);
        Pdroms3CodegenBench.verifyProfile(profile,new long[]{65,3,2,1,9});
        boolean rejected=false;
        try { Pdroms3CodegenBench.verifyProfile(profile,new long[]{66,3,2,1,9}); }
        catch(AssertionError expected) { rejected=true; }
        if(!rejected)throw new AssertionError("bad aggregate accepted");
        profile.cells.values().iterator().next()[0]++;
        rejected=false;
        try { Pdroms3CodegenBench.verifyProfile(profile,new long[]{65,3,2,1,9}); }
        catch(AssertionError expected) { rejected=true; }
        if(!rejected)throw new AssertionError("bad cell total accepted");
        profile.cells.values().iterator().next()[0]--;
        Path directory=Files.createTempDirectory("pdroms3-profile-test-");
        Path prefix=directory.resolve("probe");profile.write(prefix);
        String instructions=Files.readString(directory.resolve("probe-instructions.tsv"));
        String cells=Files.readString(directory.resolve("probe-cells.tsv"));
        if(!instructions.contains("200000\t2\t40\t2\t0\t6")
                || !instructions.contains("200003\t1\t25\t0\t1\t3")
                || !cells.contains("200000\t-4\t1\t0")
                || !cells.contains("200003\t-8\t0\t1"))
            throw new AssertionError("profile TSV serialization");
        System.out.println("Pdroms3CodegenProfileTest: PASS (accounting, negative controls, TSV)");
    }
}