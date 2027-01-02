"""Usage: python tools/karma_delta.py OLD.jar NEW.jar OLD_VERSION [--kdl1] [--require-kdl2].
Emits KDL2 (Zstd-compressed level 9, 64-bit offsets) when zstandard is installed, otherwise KDL1.
Coalesces adjacent contiguous copy spans and literal spans up to 64 KiB.
Publish the resulting .kdl alongside NEW.jar.
"""
import argparse
import io
from pathlib import Path
import struct
import sys
import zipfile

MAX_SPAN = 65536
UINT32_MAX = 0xFFFFFFFF


def spans(path):
    file_size = path.stat().st_size
    with zipfile.ZipFile(path) as archive:
        offsets = sorted({0, *(entry.header_offset for entry in archive.infolist()), archive.start_dir, file_size})
    with path.open('rb') as source:
        for start, end in zip(offsets, offsets[1:]):
            for pos in range(start, end, MAX_SPAN):
                data = source.read(min(MAX_SPAN, end - pos))
                if data:
                    yield pos, data


def _flush_copy(buf, offset, length, use_v2):
    while length > 0:
        chunk = min(MAX_SPAN, length)
        if use_v2:
            buf.write(struct.pack('>iq', chunk, offset))
        else:
            if offset < 0 or offset > UINT32_MAX:
                raise ValueError(f'KDL1 offset exceeds uint32 range: {offset}')
            buf.write(struct.pack('>iI', chunk, offset))
        offset += chunk
        length -= chunk


def _flush_literal(buf, data):
    view = memoryview(data)
    pos = 0
    total = len(view)
    while pos < total:
        chunk = min(MAX_SPAN, total - pos)
        buf.write(struct.pack('>i', -chunk))
        buf.write(view[pos:pos + chunk])
        pos += chunk


def build_delta(old, new, old_ver, force_v1=False, require_kdl2=False):
    if force_v1 and require_kdl2:
        raise SystemExit('Error: --kdl1 and --require-kdl2 cannot be used together.')
    use_v2 = False
    zstd_mod = None
    if not force_v1:
        try:
            import zstandard as zstd_mod  # type: ignore
            use_v2 = True
        except ImportError:
            if require_kdl2:
                raise SystemExit('Error: --require-kdl2 specified, but Python package "zstandard" is not installed.')
            print('Warning: zstandard not installed; falling back to uncompressed KDL1.', file=sys.stderr)
            use_v2 = False

    index = {}
    for offset, block in spans(old):
        index[block] = offset

    target = new.with_name(new.name + '.from-' + old_ver + '.kdl')
    buf = io.BytesIO()
    pending_copy_off = None
    pending_copy_len = 0
    pending_lit = bytearray()

    for _, block in spans(new):
        matched_off = index.get(block)
        if matched_off is not None:
            if pending_lit:
                _flush_literal(buf, pending_lit)
                pending_lit.clear()
            if pending_copy_off is not None and matched_off == pending_copy_off + pending_copy_len and pending_copy_len + len(block) <= MAX_SPAN:
                pending_copy_len += len(block)
            else:
                if pending_copy_off is not None:
                    _flush_copy(buf, pending_copy_off, pending_copy_len, use_v2)
                pending_copy_off = matched_off
                pending_copy_len = len(block)
        else:
            if pending_copy_off is not None:
                _flush_copy(buf, pending_copy_off, pending_copy_len, use_v2)
                pending_copy_off = None
                pending_copy_len = 0
            pending_lit.extend(block)
            if len(pending_lit) >= MAX_SPAN:
                full_chunks = (len(pending_lit) // MAX_SPAN) * MAX_SPAN
                _flush_literal(buf, pending_lit[:full_chunks])
                del pending_lit[:full_chunks]

    if pending_copy_off is not None:
        _flush_copy(buf, pending_copy_off, pending_copy_len, use_v2)
    if pending_lit:
        _flush_literal(buf, pending_lit)

    payload = buf.getvalue()
    with target.open('wb') as out:
        if use_v2:
            out.write(b'KDL2')
            try:
                params = zstd_mod.ZstdCompressionParameters.from_level(9, enable_ldm=True)
                cctx = zstd_mod.ZstdCompressor(compression_params=params)
            except (TypeError, AttributeError, ValueError):
                cctx = zstd_mod.ZstdCompressor(level=9)
            out.write(cctx.compress(payload))
        else:
            out.write(b'KDL1')
            out.write(payload)

    delta_size = target.stat().st_size
    new_size = new.stat().st_size
    fmt = 'KDL2' if use_v2 else 'KDL1'
    print(f'{target} [{fmt}] {delta_size} / {new_size}')
    if delta_size >= new_size:
        msg = f'Warning: delta ({delta_size} B) is not smaller than new jar ({new_size} B).'
        if require_kdl2:
            print('Error: ' + msg, file=sys.stderr)
            return 1
        print(msg, file=sys.stderr)
    return 0


def main(argv=None):
    parser = argparse.ArgumentParser(
        prog='karma_delta.py',
        description='Generate a Karma OTA binary delta (KDL2 Zstd or KDL1) between OLD.jar and NEW.jar.',
    )
    parser.add_argument('old_jar', type=Path, help='Path to previous release jar')
    parser.add_argument('new_jar', type=Path, help='Path to new release jar')
    parser.add_argument('old_version', help='Previous Karma version (e.g. 21.1.325)')
    parser.add_argument('--kdl1', action='store_true', help='Force uncompressed KDL1 output')
    parser.add_argument('--require-kdl2', action='store_true', help='Fail unless KDL2 (Zstd) is emitted and smaller than NEW.jar')
    args = parser.parse_args(argv)

    if not args.old_jar.is_file():
        print(f'Error: old jar not found: {args.old_jar}', file=sys.stderr)
        return 2
    if not args.new_jar.is_file():
        print(f'Error: new jar not found: {args.new_jar}', file=sys.stderr)
        return 2
    if not args.old_version.strip():
        print('Error: old_version must not be empty', file=sys.stderr)
        return 2
    try:
        return build_delta(args.old_jar, args.new_jar, args.old_version.strip(), force_v1=args.kdl1, require_kdl2=args.require_kdl2)
    except ValueError as exc:
        print(f'Error: {exc}', file=sys.stderr)
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
