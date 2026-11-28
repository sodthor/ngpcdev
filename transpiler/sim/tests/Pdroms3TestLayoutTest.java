package sim.tests;

import java.util.Map;

public final class Pdroms3TestLayoutTest {
    public static void main(String[] args) {
        if(Pdroms3TestLayout.shoot(Map.of())!=6||Pdroms3TestLayout.enemy(Map.of())!=10)
            throw new AssertionError("legacy defaults");
        if(Pdroms3TestLayout.shoot(Map.of("_TEST_SHOOT_STRIDE",8))!=8
                ||Pdroms3TestLayout.enemy(Map.of("_TEST_ENEMY_STRIDE",16))!=16)
            throw new AssertionError("isolated layout metadata");
        for(String key:new String[]{"_TEST_SHOOT_STRIDE","_TEST_ENEMY_STRIDE"}) {
            boolean rejected=false;
            try {
                if(key.contains("SHOOT"))Pdroms3TestLayout.shoot(Map.of(key,7));
                else Pdroms3TestLayout.enemy(Map.of(key,7));
            } catch(IllegalArgumentException expected) { rejected=true; }
            if(!rejected)throw new AssertionError("unsupported layout accepted");
        }
        System.out.println("Pdroms3TestLayoutTest: PASS");
    }
}