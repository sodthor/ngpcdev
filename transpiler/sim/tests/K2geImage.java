package sim.tests;

import sim.Memory;
import java.awt.image.BufferedImage;

/** Minimal K2GE renderer for debugging: two scroll planes + sprites, 160x152. */
final class K2geImage {
    static int color(Memory m, int paletteBase, int pal, int idx) {
        int w = m.readWord(paletteBase + pal * 8 + idx * 2) & 0xFFFF;
        int r = (w & 15) * 17, g = ((w >> 4) & 15) * 17, b = ((w >> 8) & 15) * 17;
        return (r << 16) | (g << 8) | b;
    }
    static int pixel(Memory m, int tile, int x, int y, boolean hf, boolean vf) {
        int row = vf ? 7 - y : y, col = hf ? 7 - x : x;
        int w = m.readWord(0xA000 + tile * 16 + row * 2) & 0xFFFF;
        return (w >> ((7 - col) * 2)) & 3;
    }
    static BufferedImage render(Memory m) {
        int[] img = new int[160 * 152];
        int bg = m.readWord(0x8118) & 0xFFF;
        int bgc = ((bg & 15) * 17 << 16) | (((bg >> 4) & 15) * 17 << 8) | ((bg >> 8) & 15) * 17;
        java.util.Arrays.fill(img, bgc);
        boolean swap = (m.readByte(0x8030) & 0x80) != 0;
        int[][] planes = {{0x9000, 0x8280, m.readByte(0x8032) & 0xff, m.readByte(0x8033) & 0xff},
                          {0x9800, 0x8300, m.readByte(0x8034) & 0xff, m.readByte(0x8035) & 0xff}};
        for (int pass = 0; pass < 4; pass++) {
            // passes: 0 = sprites behind, 1 = first plane, 2 = sprites middle, 3 = second plane, then front sprites
            if (pass == 0) sprites(m, img, 1);
            else if (pass == 1) plane(m, img, planes[swap ? 1 : 0]);
            else if (pass == 2) sprites(m, img, 2);
            else plane(m, img, planes[swap ? 0 : 1]);
        }
        sprites(m, img, 3);
        BufferedImage out = new BufferedImage(160, 152, BufferedImage.TYPE_INT_RGB);
        out.setRGB(0, 0, 160, 152, img, 0, 160);
        return out;
    }
    static void plane(Memory m, int[] img, int[] p) {
        for (int y = 0; y < 152; y++) for (int x = 0; x < 160; x++) {
            int sx = (x + p[2]) & 255, sy = (y + p[3]) & 255;
            int word = m.readWord(p[0] + ((sy >> 3) * 32 + (sx >> 3)) * 2) & 0xFFFF;
            int tile = word & 0x1FF, pal = (word >> 9) & 15;
            boolean hf = (word & 0x8000) != 0, vf = (word & 0x4000) != 0;
            int px = pixel(m, tile, sx & 7, sy & 7, hf, vf);
            if (px != 0) img[y * 160 + x] = color(m, p[1], pal, px);
        }
    }
    static void sprites(Memory m, int[] img, int prio) {
        int px0 = 0, py0 = 0;
        for (int i = 0; i < 64; i++) {
            int a = 0x8800 + i * 4;
            int t = m.readByte(a) & 0xff, at = m.readByte(a + 1) & 0xff;
            int sx = m.readByte(a + 2) & 0xff, sy = m.readByte(a + 3) & 0xff;
            if ((at & 0x04) != 0) sx = (px0 + sx) & 255;     // horizontal chain
            if ((at & 0x02) != 0) sy = (py0 + sy) & 255;     // vertical chain
            px0 = sx; py0 = sy;
            int p = (at >> 3) & 3;
            if (p != prio) continue;
            int tile = t | ((at & 1) << 8);
            boolean hf = (at & 0x80) != 0, vf = (at & 0x40) != 0;
            int pal = m.readByte(0x8C00 + i) & 15;
            for (int y = 0; y < 8; y++) for (int x = 0; x < 8; x++) {
                int c = pixel(m, tile, x, y, hf, vf);
                if (c == 0) continue;
                int X = (sx + x) & 255, Y = (sy + y) & 255;
                if (X < 160 && Y < 152) img[Y * 160 + X] = color(m, 0x8200, pal, c);
            }
        }
    }
}
