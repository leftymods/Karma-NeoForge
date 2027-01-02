"""Usage: python tools/karma_delta.py OLD.jar NEW.jar OLD_VERSION [--kdl1].
Emits KDL2 (Zstd-compressed, 64-bit offsets) when zstandard is installed, otherwise KDL1.
Publish the resulting .kdl alongside NEW.jar.
"""
import io
from pathlib import Path
import struct
import sys
import zipfile


def spans(path):
    with zipfile.ZipFile(path) as archive:
        offsets = sorted({0, *(entry.header_offset for entry in archive.infolist()), archive.start_dir, path.stat().st_size})
    with path.open('rb') as source:
        for start, end in zip(offsets, offsets[1:]):
            for pos in range(start, end, 65536):
                yield pos, source.read(min(65536, end - pos))


if __name__ == '__main__':
    args = [a for a in sys.argv[1:] if a != '--kdl1']
    force_v1 = '--kdl1' in sys.argv[1:]
    old, new = map(Path, args[0:2])
    old_ver = args[2]
    use_v2 = False
    zstd_mod = None
    if not force_v1:
        try:
            import zstandard as zstd_mod  # type: ignore
            use_v2 = True
        except ImportError:
            use_v2 = False

    index = {block: offset for offset, block in spans(old)}
    target = new.with_name(new.name + '.from-' + old_ver + '.kdl')
    buf = io.BytesIO()
    for _, block in spans(new):
        if block in index:
            if use_v2:
                buf.write(struct.pack('>iq', len(block), index[block]))
            else:
                buf.write(struct.pack('>ii', len(block), index[block]))
        else:
            buf.write(struct.pack('>i', -len(block)))
            buf.write(block)
    payload = buf.getvalue()
    with target.open('wb') as out:
        if use_v2:
            out.write(b'KDL2')
            cctx = zstd_mod.ZstdCompressor(level=6)
            out.write(cctx.compress(payload))
        else:
            out.write(b'KDL1')
            out.write(payload)
    fmt = 'KDL2' if use_v2 else 'KDL1'
    print(f'{target} [{fmt}] {target.stat().st_size} / {new.stat().st_size}')
