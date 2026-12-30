"""Generate exact smoke-test ABI roots from compiled test bytecode, never whole packages."""
import collections
import io
import struct
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
known = set()
for file in ['mapping.txt', 'usage.txt']:
    for line in (ROOT / 'app/build/outputs/mapping/release' / file).read_text(encoding='utf-8').splitlines():
        if line and not line[0].isspace() and not line.startswith('#'):
            name = line.split(' -> ')[0].rstrip(':')
            if '.' in name:
                known.add(name.replace('.', '/'))
refs = collections.defaultdict(set)


def pool(data):
    def u2(at): return struct.unpack_from('>H', data, at)[0]
    cp = [None] * u2(8)
    i, at = 1, 10
    while i < len(cp):
        tag = data[at]
        at += 1
        if tag == 1:
            size = u2(at)
            cp[i] = (tag, data[at + 2:at + 2 + size].decode('utf-8', 'replace'))
            at += 2 + size
        elif tag in (3, 4): at += 4
        elif tag in (5, 6): at += 8; i += 1
        elif tag in (7, 8, 16, 19, 20): cp[i] = (tag, u2(at)); at += 2
        elif tag in (9, 10, 11, 12, 17, 18): cp[i] = (tag, u2(at), u2(at + 2)); at += 4
        elif tag == 15: at += 3
        else: raise ValueError(tag)
        i += 1
    return cp, at


def read_class(data):
    cp, _ = pool(data)
    for item in cp:
        if item and item[0] in (9, 10, 11):
            owner = cp[cp[item[1]][1]][1]
            name_type = cp[item[2]]
            name, desc = cp[name_type[1]][1], cp[name_type[2]][1]
            if owner in known or owner.startswith(('com/wangzan101/', 'kotlin/', 'kotlinx/coroutines/')) or (
                owner.startswith('cn/pocket/assistant/') and 'InstrumentedTest' not in owner
                and 'EmulatorAccessibilitySetup' not in owner and '/background/' not in owner
            ):
                refs[owner].add((name, desc))


for folder in ['app/build/tmp/kotlin-classes/releaseAndroidTest', 'app/build/intermediates/javac/releaseAndroidTest']:
    for path in (ROOT / folder).rglob('*.class'):
        read_class(path.read_bytes())
for group in ['androidx.test', 'androidx.test.ext']:
    for path in (ROOT / 'tools/gradle-cache/caches/modules-2/files-2.1' / group).rglob('*.aar'):
        with zipfile.ZipFile(path) as aar:
            with zipfile.ZipFile(io.BytesIO(aar.read('classes.jar'))) as jar:
                for name in jar.namelist():
                    if name.endswith('.class'): read_class(jar.read(name))


if '--declarations-only' in sys.argv:
    definitions = {}
    artifacts = [
        'org.jetbrains.kotlin/kotlin-stdlib/2.1.20',
        'org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm/1.10.2',
        'androidx.concurrent/concurrent-futures/1.1.0',
    ]
    for artifact in artifacts:
        for path in (ROOT / 'tools/gradle-cache/caches/modules-2/files-2.1' / artifact).rglob('*.jar'):
            with zipfile.ZipFile(path) as archive:
                for name in archive.namelist():
                    if not name.endswith('.class'): continue
                    data = archive.read(name)
                    cp, at = pool(data)
                    def u2(at): return struct.unpack_from('>H', data, at)[0]
                    def cls(idx): return cp[cp[idx][1]][1] if idx else None
                    owner, parent = cls(u2(at + 2)), cls(u2(at + 4))
                    interfaces = [cls(u2(at + 8 + j * 2)) for j in range(u2(at + 6))]
                    at += 8 + u2(at + 6) * 2
                    members = set()
                    for _ in range(2):
                        size = u2(at); at += 2
                        for _ in range(size):
                            members.add((cp[u2(at + 2)][1], cp[u2(at + 4)][1]))
                            attributes = u2(at + 6); at += 8
                            for _ in range(attributes):
                                length = struct.unpack_from('>I', data, at + 2)[0]
                                at += 6 + length
                    definitions[owner] = (members, [x for x in [parent] + interfaces if x])
    def declaring(owner, member):
        info = definitions.get(owner)
        if not info: return None
        if member in info[0]: return owner
        for base in info[1]:
            result = declaring(base, member)
            if result: return result
        return None
    inherited = collections.defaultdict(set)
    for owner, members in refs.items():
        for member in members:
            declaration = declaring(owner, member)
            if declaration and declaration != owner:
                inherited[declaration].add(member)
    refs = inherited


def one(desc, at=0):
    primitives = dict(zip('VZBCSIJFD', ['void', 'boolean', 'byte', 'char', 'short', 'int', 'long', 'float', 'double']))
    ch = desc[at]
    if ch == '[':
        value, end = one(desc, at + 1)
        return value + '[]', end
    if ch == 'L':
        end = desc.index(';', at)
        return desc[at + 1:end].replace('/', '.'), end + 1
    return primitives[ch], at + 1


lines = [
    '# Exact bytecode entrypoints used by the separate optimized-release smoke APK.',
    '# Application R8 cannot see calls from instrumentation and can inline/remove',
    '# these otherwise live methods. Keep their ABI, while optimizing method bodies.',
    '# This is intentionally active for both ARM64 shipping and x86_64 QA builds,',
    '# so their optimized production code has the same rules. No package-wide keep.',
    '# Recheck these members when changing the smoke tests or test runner versions.',
    '',
]
for owner, members in sorted(refs.items()):
    lines.append('-keep,allowoptimization class ' + owner.replace('/', '.') + ' {')
    for name, desc in sorted(members):
        if desc.startswith('('):
            args, at = [], 1
            while desc[at] != ')':
                arg, at = one(desc, at)
                args.append(arg)
            result, _ = one(desc, at + 1)
            lines.append('    ' + ('' if name == '<init>' else result + ' ') + name + '(' + ', '.join(args) + ');')
        else:
            kind, _ = one(desc)
            lines.append('    ' + kind + ' ' + name + ';')
    lines.append('}')
    lines.append('')
if '--declarations-only' in sys.argv:
    print('\n'.join(lines))
else:
    (ROOT / 'app/release-smoke-abi.pro').write_text('\n'.join(lines), encoding='utf-8')
    print(f'{len(refs)} exact classes, {sum(map(len, refs.values()))} exact fields/methods')
