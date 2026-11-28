package sim.tests;

import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import sim.*;

/** Calls the real Gems string renderer and checks tile RAM against its C logic. */
public final class GemsStringRenderTest {
    private static Map<String, Integer> symbols(String map) throws Exception {
        Map<String, Integer> result = new HashMap<>();
        String pending = null;
        for (String line : Files.readAllLines(Path.of(map))) {
            String[] fields = line.strip().split("\\s+");
            if (fields[0].startsWith("_")) {
                pending = fields[0];
                int column = fields.length > 1 && fields[1].equals("Int") ? 2 : 1;
                if (fields.length > column && fields[column].matches("[0-9A-Fa-f]{4,8}")) {
                    result.put(pending, Integer.parseInt(fields[column], 16)); pending = null;
                }
            } else if (pending != null && fields[0].matches("[0-9A-Fa-f]{4,8}")) {
                result.put(pending, Integer.parseInt(fields[0], 16)); pending = null;
            }
        }
        return result;
    }

    private static int symbol(Map<String, Integer> symbols, String name) {
        Integer value = symbols.get(name);
        if (value == null) throw new AssertionError("Missing symbol " + name);
        return value;
    }

    private static int glyph(int c) {
        if (c >= 'a' && c <= 'z') return c - 'a' + 87;
        if (c >= 'A' && c <= 'Z') return c - 'A' + 87;
        if (c >= '0' && c <= '9') return c - '0' + 77;
        return switch (c) { case ':' -> 113; case '!' -> 114; case '.' -> 115; default -> 255; };
    }

    private static void check(byte[] rom, Map<String, Integer> symbols, String text, int length, int direction, int seed) {
        checkFunction(rom, symbols, "_gems_printl", text, length, direction, seed, 3, 4);
    }

    private static void checkFunction(byte[] rom, Map<String, Integer> symbols, String function, String text, int length, int direction, int seed, int originX, int originY) {
        Memory memory = new Memory(Arrays.copyOf(rom, 0x200000));
        Registers registers = new Registers();
        Random random = new Random(seed);
        for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) registers.setBankGP32(bank, pair, random.nextInt());
        registers.setXIX(random.nextInt()); registers.setXIY(random.nextInt()); registers.setXIZ(random.nextInt());
        for (int i = 0; i < 1024; i++) memory.writeWord(0x9000 + i * 2, 0xdead);
        for (int i = 0; i < text.length(); i++) memory.writeByte(0x5000 + i, text.charAt(i));
        memory.writeByte(0x5000 + text.length(), 0);
        memory.setStackBase(0x6b00);
        memory.writeDword(0x6b00, 0x123456);
        memory.writeDword(0x6b04, 0x5000);
        memory.writeWord(0x6b08, originX); memory.writeWord(0x6b0a, originY);
        memory.writeWord(0x6b0c, direction); memory.writeWord(0x6b0e, length);
        registers.setSR(0x0800); registers.setXSP(0x6b00); registers.setPC(symbol(symbols, function));
        Cpu cpu = new Cpu(memory, registers);
        int steps = 0;
        while (registers.getPC() != 0x123456 && steps++ < 1_000_000) cpu.step();
        if (registers.getPC() != 0x123456 || registers.getXSP() != 0x6b04) throw new AssertionError("Renderer did not return with balanced stack: " + text);
        int[] expected = new int[1024]; Arrays.fill(expected, 0xdead);
        int palette = symbol(symbols, "_gems_palidx");
        for (int i = 0; i < Math.max(text.length(), length); i++) {
            int c = i < text.length() ? text.charAt(i) : ' ';
            int glyph = glyph(c), tile = glyph == 255 ? 0 : glyph + 1;
            int value = tile == 0 ? 0 : (tile + (memory.readByte(palette + tile - 1) << 9)) & 0xffff;
            int x = originX + (direction == 0 ? i : 0), y = originY + (direction == 0 ? 0 : i);
            expected[y * 32 + x] = value;
        }
        for (int i = 0; i < expected.length; i++) {
            int actual = memory.readWord(0x9000 + i * 2);
            if (actual != expected[i]) throw new AssertionError(String.format("text=%s length=%d dir=%d seed=%d cell=(%d,%d) expected=%04x actual=%04x",
                text, length, direction, seed, i % 32, i / 32, expected[i], actual));
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2 || args.length > 3) throw new IllegalArgumentException("Usage: GemsStringRenderTest ROM MAP [mixit.h]");
        byte[] rom = NgpLoader.load(args[0]).data;
        Map<String, Integer> symbols = symbols(args[1]);
        if (args.length == 3) {
            String source = Files.readString(Path.of(args[2]));
            Matcher array = Pattern.compile("MIXIT_TILES1\\[288\\]\\s*=\\s*\\{([^}]+)\\}", Pattern.DOTALL).matcher(source);
            if (!array.find()) throw new AssertionError("Missing menu font source array");
            Matcher words = Pattern.compile("0x([0-9a-fA-F]+)").matcher(array.group(1));
            Memory memory = new Memory(Arrays.copyOf(rom, 0x200000));
            int index = 0, address = symbol(symbols, "_MIXIT_TILES1");
            while (words.find()) {
                int expected = Integer.parseInt(words.group(1), 16), actual = memory.readWord(address + index * 2);
                if (actual != expected) throw new AssertionError(String.format("menu font ROM word=%d expected=%04x actual=%04x", index, expected, actual));
                index++;
            }
            if (index != 288) throw new AssertionError("Wrong menu font source size " + index);
        }
        int checks = 0;
        for (String text : List.of("ABCxyz09:!.", "   SCORE:       ", " HURRY UP ! ", "0123456789", "", "A"))
            for (int length : List.of(0, 16)) for (int direction : List.of(0, 1)) for (int seed = 0; seed < 4; seed++) {
                check(rom, symbols, text, length, direction, seed); checks++;
            }
        for (int seed = 0; seed < 4; seed++) {
            checkFunction(rom, symbols, "_gems_hurryUp", "   HURRY UP !   ", 0, 0, seed, 3, 17); checks++;
            checkFunction(rom, symbols, "_gems_showScore", "   SCORE: 0     ", 0, 0, seed, 3, 17); checks++;
            checkGraphicsUpload(rom, symbols, seed); checks++;
            checkMenu(rom, symbols, seed); checks++;
        }
        System.out.println("GemsStringRenderTest: PASS (" + checks + " renderer executions)");
    }

    private static void checkGraphicsUpload(byte[] rom, Map<String, Integer> symbols, int seed) {
        Memory memory = new Memory(Arrays.copyOf(rom, 0x200000));
        Registers registers = new Registers();
        Random random = new Random(seed);
        for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) registers.setBankGP32(bank, pair, random.nextInt());
        registers.setSR(0x0800); registers.setXSP(0x6b00); memory.setStackBase(0x6b00);
        memory.writeDword(0x6b00, 0x123456); registers.setPC(symbol(symbols, "_gems_play"));
        Cpu cpu = new Cpu(memory, registers);
        int stop = symbol(symbols, "_showImage"), loadSound = symbol(symbols, "_SL_LoadGroup"), playSound = symbol(symbols, "_SL_PlayTune");
        int steps = 0;
        while (registers.getPC() != stop && steps++ < 1_000_000) {
            if (registers.getPC() == loadSound || registers.getPC() == playSound) {
                int sp = registers.getXSP(); registers.setPC(memory.readDword(sp)); registers.setXSP(sp + 4);
            } else cpu.step();
        }
        if (registers.getPC() != stop) throw new AssertionError("Graphics upload did not finish");
        int tiles = symbol(symbols, "_gems_tiles"), palettes = symbol(symbols, "_gems_pals");
        for (int i = 0; i < 0x3a0; i++) {
            int expected = memory.readWord(tiles + i * 2), actual = memory.readWord(0xa010 + i * 2);
            if (actual != expected) throw new AssertionError(String.format("tile upload seed=%d word=%d expected=%04x actual=%04x", seed, i, expected, actual));
        }
        for (int i = 0; i < 0x38; i++) for (int target : List.of(0x8200, 0x8280)) {
            int expected = memory.readWord(palettes + i * 2), actual = memory.readWord(target + i * 2);
            if (actual != expected) throw new AssertionError(String.format("palette upload seed=%d word=%d expected=%04x actual=%04x", seed, i, expected, actual));
        }
    }

    private static void checkMenu(byte[] rom, Map<String, Integer> symbols, int seed) {
        Memory memory = new Memory(Arrays.copyOf(rom, 0x200000));
        Registers registers = new Registers();
        Random random = new Random(seed);
        for (int bank = 0; bank < 4; bank++) for (int pair = 0; pair < 4; pair++) registers.setBankGP32(bank, pair, random.nextInt());
        registers.setSR(0x0800); registers.setXSP(0x6b00); memory.setStackBase(0x6b00);
        memory.writeDword(0x6b00, 0x123456); registers.setPC(symbol(symbols, "_menu_mainMenu"));
        Cpu cpu = new Cpu(memory, registers);
        int stop = symbol(symbols, "_Sleep"), loadSound = symbol(symbols, "_SL_LoadGroup"), playSound = symbol(symbols, "_SL_PlayTune");
        int steps = 0;
        while (registers.getPC() != stop && steps++ < 1_000_000) {
            if (registers.getPC() == loadSound || registers.getPC() == playSound) {
                int sp = registers.getXSP(); registers.setPC(memory.readDword(sp)); registers.setXSP(sp + 4);
            } else cpu.step();
        }
        if (registers.getPC() != stop) throw new AssertionError("Menu initialization did not finish");
        int tiles = symbol(symbols, "_MIXIT_TILES1");
        for (int i = 0; i < 36 * 8; i++) {
            int expected = memory.readWord(tiles + i * 2), actual = memory.readWord(0xb000 + i * 2);
            if (actual != expected) throw new AssertionError(String.format("menu font upload seed=%d word=%d expected=%04x actual=%04x", seed, i, expected, actual));
        }
        int palettes = symbol(symbols, "_MIXIT_PALS1");
        for (int i = 0; i < 16 * 4; i++) {
            int expected = memory.readWord(palettes + i * 2), actual = memory.readWord(0x8200 + i * 2);
            if (actual != expected) throw new AssertionError(String.format("menu palette upload seed=%d word=%d expected=%04x actual=%04x", seed, i, expected, actual));
        }
        int line = 0;
        for (String text : List.of("VEXED", "PUZZLE GEMS", "DYNAMATE")) {
            for (int i = 0; i < text.length(); i++) {
                int x = 56 + i * 8, y = 106 + line * 10, found = -1;
                for (int sprite = 0; sprite < 64; sprite++) {
                    int address = 0x8800 + sprite * 4;
                    if (memory.readByte(address + 2) == x && memory.readByte(address + 3) == y) { found = sprite; break; }
                }
                int c = text.charAt(i), glyph = 9 + (c == ' ' ? 26 : c - 'A'), expected = 256 + glyph;
                if (found < 0) throw new AssertionError("Missing menu glyph " + text + " character " + i);
                int actual = memory.readWord(0x8800 + found * 4) & 0x1ff;
                if (actual != expected) throw new AssertionError(String.format("menu text=%s char=%c index=%d sprite=%d expected=%03x actual=%03x", text, c, i, found, expected, actual));
                int expectedPalette = memory.readByte(symbol(symbols, "_MIXIT_PALIDX1") + glyph), actualPalette = memory.readByte(0x8c00 + found);
                if (actualPalette != expectedPalette) throw new AssertionError(String.format("menu palette text=%s char=%c sprite=%d expected=%d actual=%d", text, c, found, expectedPalette, actualPalette));
            }
            line++;
        }
    }
}
