package sim.tests;

import java.util.Map;

/** Explicit isolated-fixture layout metadata; old ROM maps retain old strides. */
final class Pdroms3TestLayout {
    static int shoot(Map<String,Integer> symbols) {
        int stride=symbols.getOrDefault("_TEST_SHOOT_STRIDE",6);
        if(stride!=6&&stride!=8)throw new IllegalArgumentException("unsupported SHOOT stride "+stride);
        return stride;
    }
    static int enemy(Map<String,Integer> symbols) {
        int stride=symbols.getOrDefault("_TEST_ENEMY_STRIDE",10);
        if(stride!=10&&stride!=16)throw new IllegalArgumentException("unsupported ENEMY stride "+stride);
        return stride;
    }
}