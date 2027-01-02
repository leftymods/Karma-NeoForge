"""Karma NeoForge release manifest generator and verifier.

Usage:
  python tools/karma_release.py --version 21.1.326 --dir path/to/release-assets [--key privkey.pem]

Generates karma-manifest.json with {"version", "assets": {name: {"sha256", "size"}}},
verifies that every .kdl delta is valid (KDL1/KDL2) and strictly smaller than its target jar,
verifies that bundled maven/.../earlydisplay & modlauncher jars exist inside *-installer.jar,
and optionally signs karma-manifest.json using Ed25519 (requires "cryptography").
Never creates or commits any private key.
"""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import sys
import zipfile

VERSION_RE = re.compile(r'^21\.1\.[0-9]{1,9}$')
DELTA_RE = re.compile(r'^(.+)\.from-([0-9]+(?:\.[0-9]+)*)\.kdl$')
SKIP_NAMES = {'karma-manifest.json', 'karma-manifest.json.sig'}
REQUIRED_BUNDLED_ENTRIES = (
    'maven/net/neoforged/fancymodloader/earlydisplay/4.0.45-karma/earlydisplay-4.0.45-karma.jar',
    'maven/cpw/mods/modlauncher/11.0.5-karma/modlauncher-11.0.5-karma.jar',
)
KEYGEN_HELP = """
Ed25519 key generation & pinning instructions (never commit the private key!):
  1. Generate a private key outside the repository:
       openssl genpkey -algorithm ed25519 -out ~/karma-ota-ed25519.pem
  2. Export the X.509/SPKI Base64 public key (single line):
       openssl pkey -in ~/karma-ota-ed25519.pem -pubout -outform DER | base64 | tr -d '\\n'
  3. Pin the public key in the client/server build by placing that single line in:
       src/main/resources/META-INF/karma-ota-pubkey.b64
     (or override at runtime with -Dkarma.ota.pubkey=<base64> and -Dkarma.ota.requireSignature=true).
  4. Sign each release without committing the key:
       python tools/karma_release.py --version <ver> --dir <assets_dir> --key ~/karma-ota-ed25519.pem
""".strip()


def normalize_version(raw):
    v = raw.strip()
    if v.startswith(('v', 'V')):
        v = v[1:]
    if not VERSION_RE.match(v):
        raise ValueError(f'Unsupported Karma version (expected 21.1.<n>): {raw!r}')
    return v


def sha256_file(path):
    h = hashlib.sha256()
    with path.open('rb') as fh:
        while True:
            chunk = fh.read(65536)
            if not chunk:
                break
            h.update(chunk)
    return 'sha256:' + h.hexdigest()


def collect_assets(release_dir, extra_files):
    candidates = []
    if release_dir is not None:
        if not release_dir.is_dir():
            raise ValueError(f'Release directory not found: {release_dir}')
        candidates.extend(sorted(p for p in release_dir.iterdir() if p.is_file()))
    candidates.extend(extra_files)

    assets = {}
    for path in candidates:
        if not path.is_file():
            raise ValueError(f'Asset file not found: {path}')
        name = path.name
        if name in SKIP_NAMES:
            continue
        if name in assets:
            raise ValueError(f'Duplicate asset name: {name}')
        size = path.stat().st_size
        if size <= 0:
            raise ValueError(f'Asset is empty: {path}')
        assets[name] = path

    if not assets:
        raise ValueError('No release assets found.')
    return assets


def verify_deltas(assets):
    for name, path in sorted(assets.items()):
        if not name.endswith('.kdl'):
            continue
        with path.open('rb') as fh:
            magic = fh.read(4)
        if magic not in (b'KDL1', b'KDL2'):
            raise ValueError(f'Invalid delta magic in {name}: {magic!r} (expected KDL1 or KDL2)')
        match = DELTA_RE.match(name)
        if not match:
            raise ValueError(f'Delta filename does not match <asset>.from-<old>.kdl: {name}')
        full_name = match.group(1)
        if full_name not in assets:
            print(f'Warning: base full asset {full_name} not in directory for delta {name}; skipping size comparison.', file=sys.stderr)
            continue
        delta_size = path.stat().st_size
        full_size = assets[full_name].stat().st_size
        if delta_size >= full_size:
            raise ValueError(f'Delta {name} ({delta_size} B) is not smaller than {full_name} ({full_size} B)')


def verify_installers(assets, version):
    installers = [p for name, p in sorted(assets.items()) if name.endswith('-installer.jar')]
    if not installers:
        raise ValueError('Release is missing a *-installer.jar asset.')
    expected_id = f'neoforge-{version}'
    for inst in installers:
        with zipfile.ZipFile(inst) as zf:
            names = set(zf.namelist())
            for req in REQUIRED_BUNDLED_ENTRIES:
                if req not in names:
                    raise ValueError(f'Installer {inst.name} is missing bundled artifact: {req}')
                if zf.getinfo(req).file_size <= 0:
                    raise ValueError(f'Installer {inst.name} has empty bundled artifact: {req}')
            if 'install_profile.json' not in names:
                raise ValueError(f'Installer {inst.name} is missing install_profile.json')
            if 'version.json' not in names:
                raise ValueError(f'Installer {inst.name} is missing version.json')
            ver_data = json.loads(zf.read('version.json').decode('utf-8'))
            actual_id = ver_data.get('id')
            if actual_id != expected_id:
                raise ValueError(f'Installer {inst.name} version.json id mismatch: {actual_id!r} != {expected_id!r}')


def load_ed25519_private_key(key_path):
    try:
        from cryptography.hazmat.primitives import serialization
        from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
    except ImportError as exc:
        raise RuntimeError('Signing requires the "cryptography" Python package (pip install cryptography).') from exc

    raw = key_path.read_bytes()
    pw_env = os.environ.get('KARMA_KEY_PASSWORD')
    password = pw_env.encode('utf-8') if pw_env else None
    key = None
    if b'BEGIN ' in raw:
        key = serialization.load_pem_private_key(raw, password=password)
    elif len(raw) == 32:
        key = Ed25519PrivateKey.from_private_bytes(raw)
    else:
        try:
            key = serialization.load_der_private_key(raw, password=password)
        except Exception:
            cleaned = re.sub(rb'\s+', b'', raw)
            decoded = base64.b64decode(cleaned, validate=True)
            if len(decoded) == 32:
                key = Ed25519PrivateKey.from_private_bytes(decoded)
            else:
                key = serialization.load_der_private_key(decoded, password=password)

    if not isinstance(key, Ed25519PrivateKey):
        raise ValueError(f'Key in {key_path} is not an Ed25519 private key.')

    spki_der = key.public_key().public_bytes(
        encoding=serialization.Encoding.DER,
        format=serialization.PublicFormat.SubjectPublicKeyInfo,
    )
    return key, base64.b64encode(spki_der).decode('ascii')


def main(argv=None):
    parser = argparse.ArgumentParser(
        prog='karma_release.py',
        description='Build and validate Karma OTA karma-manifest.json (with optional Ed25519 signature).',
    )
    parser.add_argument('--version', help='Karma version (e.g. 21.1.326)')
    parser.add_argument('--dir', type=Path, help='Directory containing release assets')
    parser.add_argument('--out', type=Path, help='Output path for karma-manifest.json')
    parser.add_argument('--key', type=Path, help='Optional Ed25519 private key (PEM, DER, or raw 32-byte seed)')
    parser.add_argument('--sig-out', type=Path, help='Output path for karma-manifest.json.sig')
    parser.add_argument('--print-keygen-help', action='store_true', help='Print Ed25519 keygen/pinning instructions and exit')
    parser.add_argument('files', nargs='*', type=Path, help='Optional additional release asset files')
    args = parser.parse_args(argv)

    if args.print_keygen_help:
        print(KEYGEN_HELP)
        return 0

    if not args.version:
        print('Error: --version is required (or pass --print-keygen-help).', file=sys.stderr)
        return 2
    if args.dir is None and not args.files:
        print('Error: provide --dir and/or asset file paths.', file=sys.stderr)
        return 2

    try:
        version = normalize_version(args.version)
        assets = collect_assets(args.dir, args.files)
        verify_deltas(assets)
        verify_installers(assets, version)

        manifest_obj = {
            'version': version,
            'assets': {
                name: {
                    'sha256': sha256_file(path),
                    'size': path.stat().st_size,
                }
                for name, path in sorted(assets.items())
            },
        }
        manifest_bytes = (json.dumps(manifest_obj, indent=2) + '\n').encode('utf-8')
        if len(manifest_bytes) > 1024 * 1024:
            raise ValueError(f'Manifest exceeds 1 MiB limit: {len(manifest_bytes)} bytes')

        out_path = args.out if args.out is not None else ((args.dir or Path('.')) / 'karma-manifest.json')
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_bytes(manifest_bytes)
        print(f'Wrote {out_path} ({len(manifest_obj["assets"])} assets, {len(manifest_bytes)} bytes)')

        if args.key is not None:
            if not args.key.is_file():
                raise ValueError(f'Private key file not found: {args.key}')
            priv_key, pubkey_b64 = load_ed25519_private_key(args.key)
            sig = priv_key.sign(manifest_bytes)
            sig_b64 = (base64.b64encode(sig).decode('ascii') + '\n').encode('ascii')
            if len(sig_b64) > 4096:
                raise ValueError(f'Signature exceeds 4 KiB limit: {len(sig_b64)} bytes')
            sig_out = args.sig_out if args.sig_out is not None else out_path.with_name(out_path.name + '.sig')
            sig_out.write_bytes(sig_b64)
            print(f'Wrote {sig_out} (Ed25519 signature, 64 raw bytes encoded as Base64)')
            print(f'Pinned SPKI public key (/META-INF/karma-ota-pubkey.b64): {pubkey_b64}')
        else:
            print('Note: --key omitted; manifest written unsigned.')
            print()
            print(KEYGEN_HELP)
        return 0
    except Exception as exc:
        print(f'Error: {exc}', file=sys.stderr)
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
