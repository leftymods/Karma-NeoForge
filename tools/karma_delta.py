"""Usage: python tools/karma_delta.py OLD.jar NEW.jar OLD_VERSION. Publish the resulting .kdl alongside NEW.jar."""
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
    old, new = map(Path, sys.argv[1:3])
    index = {block: offset for offset, block in spans(old)}
    target = new.with_name(new.name + '.from-' + sys.argv[3] + '.kdl')
    with target.open('wb') as out:
        out.write(b'KDL1')
        for _, block in spans(new):
            if block in index:
                out.write(struct.pack('>ii', len(block), index[block]))
            else:
                out.write(struct.pack('>i', -len(block)))
                out.write(block)
    print(target, target.stat().st_size, '/', new.stat().st_size)
