"""Validated layout limits and assembler metadata for opt-in private records."""
import argparse
from pathlib import Path


def padded_size(size, enabled=False, max_size=16, max_bytes=7):
    if not 1 <= max_size <= 16 or not 0 <= max_bytes <= 15:
        raise ValueError('max-size must be 1..16; max-bytes must be 0..15')
    target = next((n for n in (2, 4, 8, 16) if n >= size), size)
    return target if enabled and target <= max_size and target-size <= max_bytes else size


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--enabled', choices=('true', 'false'), default='false')
    parser.add_argument('--max-size', type=int, default=16)
    parser.add_argument('--max-bytes', type=int, default=7)
    parser.add_argument('--assembly', type=Path)
    args = parser.parse_args()
    try:
        sizes = [padded_size(n, args.enabled == 'true', args.max_size, args.max_bytes) for n in (6, 10)]
    except ValueError as error:
        parser.error(str(error))
    if args.assembly:
        lines = args.assembly.read_text().splitlines()
        lines = [line for line in lines if not line.startswith(('_TEST_SHOOT_STRIDE equ ', '_TEST_ENEMY_STRIDE equ '))]
        index = next((i for i, line in enumerate(lines) if line.strip().lower() == 'end'), len(lines))
        lines[index:index] = ['_TEST_SHOOT_STRIDE equ ' + str(sizes[0]), '_TEST_ENEMY_STRIDE equ ' + str(sizes[1])]
        args.assembly.write_text('\n'.join(lines) + '\n')
    else:
        print(*sizes)


if __name__ == '__main__':
    main()