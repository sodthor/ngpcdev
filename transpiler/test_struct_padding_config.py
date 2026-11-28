"""Compile the real record layouts under padding admission boundary options."""
from pathlib import Path
import os
import subprocess
import tempfile
import unittest
from struct_padding_config import padded_size


class PaddingTest(unittest.TestCase):
    def test_limits(self):
        for enabled in (False, True):
            for max_size in (1, 2, 4, 7, 8, 10, 15, 16):
                for max_bytes in (0, 1, 2, 5, 6, 7, 15):
                    for size in range(1, 33):
                        target = next((n for n in (2, 4, 8, 16) if n >= size), size)
                        expected = target if enabled and target <= max_size and target-size <= max_bytes else size
                        self.assertEqual(padded_size(size, enabled, max_size, max_bytes), expected)
        for limits in ((0, 7), (17, 7), (16, -1), (16, 16)):
            with self.assertRaises(ValueError):
                padded_size(6, True, *limits)

    def test_real_clang_layouts(self):
        project = Path(__file__).resolve().parent.parent / 'pdroms3'
        with tempfile.TemporaryDirectory(prefix='padding-limits-') as name:
            output = Path(name) / 'main.ll'
            for enabled, max_size, max_bytes in ((False, 16, 7), (True, 16, 7),
                    (True, 8, 7), (True, 16, 2), (True, 16, 5), (True, 16, 6),
                    (True, 16, 0), (True, 7, 7)):
                result = subprocess.run([os.environ.get('CLANG', 'clang-22'), '--target=arm-none-eabi',
                    '-S', '-O0', '-ffreestanding', '-Wno-main-return-type', '-emit-llvm', '-DCLANG',
                    f'-DNGPC_STRUCT_PADDING={int(enabled)}', f'-DNGPC_STRUCT_PADDING_MAX_SIZE={max_size}',
                    f'-DNGPC_STRUCT_PADDING_MAX_BYTES={max_bytes}', 'main.c', '-o', str(output)],
                    cwd=project, capture_output=True, text=True)
                self.assertEqual(result.returncode, 0, result.stderr)
                ir = output.read_text()
                self.assertIn('%struct.SHOOT = type { i8, i8, i8, i8, i8, i8' +
                    (', [2 x i8]' if padded_size(6, enabled, max_size, max_bytes) == 8 else '') + ' }', ir)
                self.assertIn('%struct.ENEMY = type { %struct.ENTITY, i16, i8, i8' +
                    (', [6 x i8]' if padded_size(10, enabled, max_size, max_bytes) == 16 else '') + ' }', ir)

    def test_metadata_before_end(self):
        script = Path(__file__).with_name('struct_padding_config.py')
        with tempfile.TemporaryDirectory() as name:
            assembly = Path(name) / 'probe.asm'
            assembly.write_text('_probe:\n\tret\n\tend\n')
            command = ['python3', str(script), '--enabled', 'true', '--assembly', str(assembly)]
            subprocess.run(command, check=True)
            once = assembly.read_text()
            subprocess.run(command, check=True)
            self.assertEqual(once, assembly.read_text())
            self.assertLess(once.index('_TEST_SHOOT_STRIDE equ 8'), once.index('\tend'))
            self.assertIn('_TEST_ENEMY_STRIDE equ 16', once)


if __name__ == '__main__':
    unittest.main()