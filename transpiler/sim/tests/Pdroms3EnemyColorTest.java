package sim.tests;

import sim.*;
import java.nio.file.*;
import java.util.*;

/** Verify palette uploads and per-tile sprite palette selection for all enemies. */
public final class Pdroms3EnemyColorTest {
    private static final int RETURN = 0x20fff0;
    public static void main(String[] args) throws Exception {
        Map<String,Integer> symbols = new HashMap<>();
        for (String line : Files.readAllLines(Path.of(args[1]))) {
            String[] p = line.trim().split("\\s+");
            if (p.length >= 3 && p[0].startsWith("_") && p[1].equals("Int"))
                symbols.put(p[0], Integer.parseInt(p[2],16));
        }
        randomChecks(NgpLoader.load(args[0]).data, symbols);
        if (Arrays.asList(args).contains("--random-only")) return;
        Set<Integer> seen = new HashSet<>();
        for (int seed = 0; seed < 30; seed++) {
            var rom = NgpLoader.load(args[0]);
            Memory memory = new Memory(rom.data);
            Registers registers = new Registers();
            Cpu cpu = new Cpu(memory,registers);
            registers.setSR(0x0800);
            call(cpu,memory,registers,symbols.get("_LOADGFX"),0);
            call(cpu,memory,registers,symbols.get("_LOADCOMMON"));
            memory.writeDword(symbols.get("_RAND_RANDOMDATA"),seed);
            call(cpu,memory,registers,symbols.get("_ADDENNEMIES"));
            int type = memory.readByte(symbols.get("_CURENMY"));
            if (type > 2) throw new AssertionError("enemy type " + type);
            int palette = memory.readByte(symbols.get("_P_ENMY"));
            int source = symbols.get("_ENEMY"+type+"_PALS1");
            for (int i=0;i<12;i++) {
                int expected = memory.readWord(source+i*2), actual=memory.readWord(0x8200+palette*8+i*2);
                if(expected!=actual) throw new AssertionError("enemy="+type+" palette word="+i+" expected="+Integer.toHexString(expected)+" actual="+Integer.toHexString(actual));
            }
            // One visible stationary enemy, no bullets/explosions/bonuses.
            int enemies=symbols.get("_ENMY"), player=symbols.get("_PLAYER");
            memory.writeByte(symbols.get("_NBE"),1);
            memory.writeByte(player,80); memory.writeByte(player+1,72); memory.writeByte(player+5,0);
            memory.writeByte(enemies,48); memory.writeByte(enemies+1,48);
            memory.writeByte(symbols.get("_SCR1_X"),0);
            call(cpu,memory,registers,symbols.get("_SHOWSPRITES"));
            int indices=symbols.get("_ENEMY"+type+"_PALIDX1");
            int tile=memory.readWord(symbols.get("_T_ENMY"));
            for(int i=0;i<4;i++) {
                int index=new int[]{0,3,1,4}[i], sprite=18+i;
                int expected=palette+memory.readByte(indices+index);
                if(memory.readByte(0x8c00+sprite)!=expected || (memory.readWord(0x8800+sprite*4)&511)!=tile+index)
                    throw new AssertionError("enemy="+type+" sprite="+sprite+" palette expected="+expected+" actual="+memory.readByte(0x8c00+sprite));
            }
            seen.add(type);
        }
        if(seen.size()!=3) throw new AssertionError("missing enemy types "+seen);
        System.out.println("Pdroms3EnemyColorTest: PASS (30 seeded palette uploads and four enemy sprite tile/palette checks; all 3 types)");
    }
    private static void randomChecks(byte[] rom, Map<String,Integer> symbols) {
        Random random = new Random(900);
        long cycles = 0;
        int cases = 0;
        for (int seed : new int[]{0, 1, -1, Integer.MIN_VALUE, Integer.MAX_VALUE, 0x12345678})
            for (int bound : new int[]{0, 1, 2, 100, 255, 32767, 32768, 65535}) {
                Memory memory = new Memory(rom);
                Registers registers = new Registers();
                registers.setSR(0x0800);
                int[][] saved = new int[4][4];
                for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) {
                    saved[bank][pair] = random.nextInt();
                    registers.setBankGP32(bank, pair, saved[bank][pair]);
                }
                int ix = random.nextInt(), iy = random.nextInt(), iz = random.nextInt();
                registers.setXIX(ix); registers.setXIY(iy); registers.setXIZ(iz);
                int state = symbols.get("_RAND_RANDOMDATA");
                memory.writeDword(state, seed);
                Cpu cpu = new Cpu(memory, registers);
                call(cpu, memory, registers, symbols.get("_GETRANDOM"), bound);
                long next = (Integer.toUnsignedLong(seed) * 20077 + 12345) & 0xffffffffL;
                int expected = (int)((((next >>> 16) & 32767) * bound) >>> 15);
                if (memory.readDword(state) != (int)next || (registers.getXHL() & 65535) != expected)
                    throw new AssertionError("random result/state seed=" + seed + " bound=" + bound);
                for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++)
                    if (!(bank == 0 && (pair == 0 || pair == 3))
                            && registers.getBankGP32(bank, pair) != saved[bank][pair])
                        throw new AssertionError("random callee GP");
                if (registers.getXIX() != ix || registers.getXIY() != iy || registers.getXIZ() != iz)
                    throw new AssertionError("random callee index");
                cycles += cpu.getCycles(); cases++;
            }
        System.out.printf("Pdroms3 random return: PASS (%d calls; mean %.1f modeled cycles)%n", cases, (double)cycles / cases);
    }

    private static void call(Cpu cpu,Memory memory,Registers registers,int target,int... args) {
        registers.setXSP(0x6b00);
        memory.writeDword(0x6b00,RETURN);
        for(int i=0;i<args.length;i++) memory.writeWord(0x6b04+i*2,args[i]);
        registers.setPC(target);
        int steps=0;
        while(registers.getPC()!=RETURN && steps++<2000000) cpu.step();
        if(registers.getPC()!=RETURN || registers.getXSP()!=0x6b04) throw new AssertionError("call/stack failure");
    }
}