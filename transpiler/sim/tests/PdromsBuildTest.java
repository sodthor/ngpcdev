package sim.tests;

import sim.*;
import java.nio.file.*;
import java.util.*;

/** Build smoke checks, not a hardware/audio or complete gameplay test. */
public final class PdromsBuildTest {
    private static final int RETURN = 0x20fff0;
    private static final class Machine {
        final Map<String, Integer> symbols = new HashMap<>();
        final Registers registers = new Registers();
        final Memory memory;
        final Cpu cpu;
        Machine(String romPath, String mapPath) throws Exception {
            for (String line : Files.readAllLines(Path.of(mapPath))) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 3 && parts[0].startsWith("_") && parts[1].equals("Int"))
                    symbols.put(parts[0], Integer.parseInt(parts[2], 16));
            }
            var rom = NgpLoader.load(romPath);
            memory = new Memory(rom.data);
            cpu = new Cpu(memory, registers);
            memory.setIoDevice(new Memory.IoDevice() {
                public int read(int address) {
                    if (address == 0x6f85 || address == 0xbc || address == 0x8009) return 0;
                    if (address == 0x6f87) return 1;
                    return -1;
                }
                public void write(int address, int value) {}
            });
            cpu.setSwiHandler((number, regs, mem) -> true);
            NgpLoader.init(rom, memory, registers);
        }
        int symbol(String name) {
            Integer value = symbols.get(name);
            if (value == null) throw new AssertionError("missing " + name);
            return value;
        }
        void executeUntil(int pc) {
            int steps = 0;
            while (registers.getPC() != pc && steps++ < 2000000) cpu.step();
            if (registers.getPC() != pc) throw new AssertionError("instruction budget exceeded");
        }
        void interrupt(String name) {
            int[][] saved = new int[4][4];
            for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) {
                saved[bank][pair] = 0x11223344 + bank * 0x1234567 + pair * 0x98765;
                registers.setBankGP32(bank, pair, saved[bank][pair]);
            }
            registers.setXIX(0x3456789a);
            registers.setXIY(0x456789ab);
            registers.setXIZ(0x56789abc);
            int sp = registers.getXSP(), sr = registers.getSR();
            memory.writeWord(sp - 2, sr);
            memory.writeDword(sp - 6, RETURN);
            registers.setXSP(sp - 6);
            registers.setPC(symbol(name));
            executeUntil(RETURN);
            for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++)
                if (registers.getBankGP32(bank, pair) != saved[bank][pair])
                    throw new AssertionError(name + " clobbered bank " + bank + " pair " + pair);
            if (registers.getXIX() != 0x3456789a || registers.getXIY() != 0x456789ab
                    || registers.getXIZ() != 0x56789abc || registers.getXSP() != sp || registers.getSR() != sr)
                throw new AssertionError(name + " index/stack/SR preservation");
        }
    }
    public static void main(String[] args) throws Exception {
        for (String handler : new String[]{"_DUMMYFUNCTIONINTERRUPT", "_VBINTERRUPT",
                "_DETECTVBLINTERRUPT", "_MYVBLINTERRUPT"}) {
            Machine machine = new Machine(args[0], args[1]);
            // Empty movie and image: exercise the no-data VBL paths.
            machine.interrupt(handler);
        }
        Machine timer = new Machine(args[0], args[1]);
        if (timer.symbols.containsKey("_WAVTIMER0INTERRUPT")) {
            for (String name : new String[]{"_WAVTIMER0INTERRUPT", "_WAVLOOPTIMER0INTERRUPT"}) {
                for (int mode = 0; mode < 3; mode++) {
                    timer = new Machine(args[0], args[1]);
                    timer.memory.writeByte(timer.symbol("_WD"), mode == 0 ? 1 : 0);
                    timer.memory.writeByte(0x7000, 0x55);
                    timer.memory.writeDword(timer.symbol("_SMPPTR"), 0x7000);
                    timer.memory.writeDword(timer.symbol("_START_SAMPLE"), 0x7000);
                    timer.memory.writeDword(timer.symbol("_END_SAMPLE"), mode == 2 ? 0x7001 : 0x7002);
                    timer.interrupt(name);
                    int expected = mode == 0 ? 0x7000 : mode == 1 ? 0x7001
                        : name.contains("LOOP") ? 0x7000 : 0;
                    if (timer.memory.readDword(timer.symbol("_SMPPTR")) != expected)
                        throw new AssertionError("sample pointer " + name + " mode " + mode);
                }
            }
        }
        Machine boot = new Machine(args[0], args[1]);
        int presentation = boot.symbol("_PRESENT"), steps = 0;
        while (boot.registers.getPC() != presentation && steps++ < 2000000) {
            int pc = boot.registers.getPC();
            // BIOS dispatch and Z80 driver timing need external emulation. Skip
            // only these known routines; all normal initialization executes.
            boolean skip = false;
            for (String name : new String[]{"_CPUSPEED", "_SL_SOUNDINIT", "_SL_LOADGROUP", "_SL_PLAYTUNE"})
                if (Objects.equals(boot.symbols.get(name), pc)) skip = true;
            if (skip) {
                int sp = boot.registers.getXSP();
                boot.registers.setPC(boot.memory.readDword(sp) & 0xffffff);
                boot.registers.setXSP(sp + 4);
            } else {
                // The detection routine waits for VBL; dispatch whenever armed.
                if (boot.memory.readByte(boot.symbol("_DETECT_DONE")) != 0) {
                    int sp = boot.registers.getXSP();
                    boot.memory.writeWord(sp - 2, boot.registers.getSR());
                    boot.memory.writeDword(sp - 6, pc);
                    boot.registers.setXSP(sp - 6);
                    boot.registers.setPC(boot.symbol("_DETECTVBLINTERRUPT"));
                    boot.executeUntil(pc);
                }
                boot.cpu.step();
            }
        }
        if (boot.registers.getPC() != presentation
                || boot.memory.readDword(0x6fcc) != boot.symbol("_MYVBLINTERRUPT"))
            throw new AssertionError("startup did not install VBL and reach presentation");
        System.out.println("PdromsBuildTest: PASS (startup to presentation, all ISR banks/index/SR/stack; timer paths if present)");
    }
}