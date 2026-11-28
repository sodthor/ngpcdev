"""Exercise all LLVM makefiles without rebuilding production ROMs."""
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest


BACKEND = Path(__file__).resolve().parent
PROJECTS = sorted(BACKEND.parent.rglob('makefile.llvm'))
OPTIONS = dict(re.findall(r'^(\w+) \?= (true|false)$',
                          (BACKEND.parent / 'mode7/makefile.llvm').read_text(), re.M))
MAPPING = dict(re.findall(r'-Dngpc\.(\w+)=\$\((\w+)\)',
                          (BACKEND.parent / 'mode7/makefile.llvm').read_text()))
EXPERIMENTAL_PROPERTIES = {'guardedAddressReuse', 'registerGuardedAddressReuse',
                           'borrowGuardedAddressHomes'}


class BackendOptionsTest(unittest.TestCase):
    def make(self, project, *arguments):
        result = subprocess.run(['make', '--no-print-directory', '-n', '-C', str(project.parent),
                                 '-f', 'makefile.llvm', *arguments], capture_output=True,
                                text=True, timeout=120)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        return result.stdout

    def flags(self, output):
        return dict(re.findall(r'-Dngpc\.(\w+)=(true|false)', output))

    def test_complete_property_coverage(self):
        properties = set()
        for source in BACKEND.glob('*.java'):
            if source.name.endswith('Test.java'):
                continue
            properties.update(re.findall(r'(?:System.getProperty|Boolean.getBoolean)\("ngpc\.(\w+)"',
                                         source.read_text()))
        self.assertEqual(properties, set(MAPPING) | EXPERIMENTAL_PROPERTIES)
        self.assertEqual(set(OPTIONS), set(MAPPING.values()))

    def test_readme_matches_pdroms3_options_and_defaults(self):
        readme = (BACKEND / 'README.MD').read_text()
        makefile = (BACKEND.parent / 'pdroms3/makefile.llvm').read_text()
        defaults = dict(re.findall(r'^(\w+) \?= (true|false)$', makefile, re.M))
        for prop, variable in MAPPING.items():
            self.assertIn(f'| `{variable}` | `ngpc.{prop}` | `{defaults[variable]}` |', readme)
        for prop in EXPERIMENTAL_PROPERTIES:
            self.assertIn(f'| `ngpc.{prop}` | `false` |', readme)
            self.assertNotIn(prop, MAPPING)
        for project, label in [('mode7', 'MODE7'), ('bomberman', 'Bomberman'),
                               ('SAMPLE_2', 'SAMPLE_2'), ('mix', 'MIX'),
                               ('pdroms3', 'PDROMS3'), ('pdroms4', 'PDROMS4')]:
            text = (BACKEND.parent / project / 'makefile.llvm').read_text()
            opt = re.search(r'^OPT \?= (.+)$', text, re.M).group(1)
            self.assertIn(f'| {label} | clang-22 | {opt} |', readme)

    def test_defaults_and_commands(self):
        self.assertEqual(len(PROJECTS), 6)
        for project in PROJECTS:
            with self.subTest(project=project.parent.name):
                text = project.read_text()
                expected = dict(OPTIONS)
                expected.update(dict(re.findall(r'^(\w+) \?= (true|false)$', text, re.M)))
                local_options = dict(re.findall(r'^(\w+) \?= (true|false)$', text, re.M))
                local_mapping = dict(re.findall(r'-Dngpc\.(\w+)=\$\((\w+)\)', text))
                self.assertEqual(set(local_options) & set(OPTIONS), set(OPTIONS))
                self.assertEqual(local_mapping, MAPPING)
                self.assertNotIn('backend_options.mk', text)
                output = self.make(project)
                for line in output.splitlines():
                    if ' -cp ../transpiler ' in line and (' Ir2Tlcs900 ' in line or ' AsmOptimizer ' in line):
                        if '--shorten-jumps' in line:
                            continue
                        self.assertEqual(self.flags(line), {p: expected[v] for p, v in MAPPING.items()})
                self.assertIn('$(LL): makefile.llvm .llvm-flags', text)
                stamp = self.make(project, '.llvm-flags')
                self.assertEqual(self.flags(stamp), {p: expected[v] for p, v in MAPPING.items()})

    def test_every_command_line_override(self):
        for project in PROJECTS:
            for value in ('true', 'false'):
                with self.subTest(project=project.parent.name, value=value):
                    output = self.make(project, *(v+'='+value for v in OPTIONS))
                    self.assertEqual(self.flags(output), {p: value for p in MAPPING})

    def test_stamp_changes_only_when_options_change(self):
        with tempfile.TemporaryDirectory(prefix='backend-options-') as directory:
            root = Path(directory)
            for original in PROJECTS:
                project = root / original.parent.name
                project.mkdir()
                shutil.copyfile(original, project / 'makefile.llvm')
                def stamp(*options):
                    result = subprocess.run(['make', '--no-print-directory', '-C', str(project),
                                             '-f', 'makefile.llvm', '.llvm-flags', *options],
                                            capture_output=True, text=True, timeout=120)
                    self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                    path = project / '.llvm-flags'
                    return path.read_text(), path.stat().st_mtime_ns
                initial = stamp()
                self.assertEqual(stamp(), initial)
                changed = stamp('WORD_BLOCK_COPIES=false', 'USE_BANK3=true')
                self.assertNotEqual(initial[0], changed[0])
                self.assertIn('-Dngpc.wordBlockCopies=false', changed[0])
                self.assertIn('-Dngpc.useBank3=true', changed[0])
                self.assertEqual(stamp('WORD_BLOCK_COPIES=false', 'USE_BANK3=true'), changed)


if __name__ == '__main__':
    unittest.main()