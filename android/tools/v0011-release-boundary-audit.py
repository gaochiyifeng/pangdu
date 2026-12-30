"""Read-only DEX reference audit for the separately optimized release smoke APK."""
import json
import re
import struct
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def dex(data):
    def u4(at):
        return struct.unpack_from('<I', data, at)[0]

    def leb(at):
        value = shift = 0
        while True:
            byte = data[at]
            at += 1
            value |= (byte & 127) << shift
            if byte < 128:
                return value, at
            shift += 7

    string_count, string_offset = struct.unpack_from('<II', data, 56)
    strings = []
    for i in range(string_count):
        _, start = leb(u4(string_offset + i * 4))
        end = data.index(b'\0', start)
        strings.append(data[start:end].decode('utf-8', 'replace'))
    type_count, type_offset = struct.unpack_from('<II', data, 64)
    types = [strings[u4(type_offset + i * 4)] for i in range(type_count)]
    proto_count, proto_offset = struct.unpack_from('<II', data, 72)
    protos = []
    for i in range(proto_count):
        _, result, arguments = struct.unpack_from('<III', data, proto_offset + i * 12)
        args = [] if not arguments else [types[struct.unpack_from('<H', data, arguments + 4 + j * 2)[0]] for j in range(u4(arguments))]
        protos.append('(' + ''.join(args) + ')' + types[result])
    field_count, field_offset = struct.unpack_from('<II', data, 80)
    fields = []
    for i in range(field_count):
        owner, kind, name = struct.unpack_from('<HHI', data, field_offset + i * 8)
        fields.append((types[owner], strings[name], types[kind]))
    method_count, method_offset = struct.unpack_from('<II', data, 88)
    methods = []
    for i in range(method_count):
        owner, proto, name = struct.unpack_from('<HHI', data, method_offset + i * 8)
        methods.append((types[owner], strings[name], protos[proto]))
    count, offset = struct.unpack_from('<II', data, 96)
    definitions = {}
    for i in range(count):
        item = struct.unpack_from('<8I', data, offset + i * 32)
        owner = types[item[0]]
        bases = [] if item[2] == 0xffffffff else [types[item[2]]]
        if item[3]:
            bases += [types[struct.unpack_from('<H', data, item[3] + 4 + j * 2)[0]] for j in range(u4(item[3]))]
        defs = {'methods': set(), 'fields': set(), 'bases': bases}
        if item[6]:
            at = item[6]
            sizes = []
            for _ in range(4):
                n, at = leb(at)
                sizes.append(n)
            for n in sizes[:2]:
                idx = 0
                for _ in range(n):
                    delta, at = leb(at)
                    idx += delta
                    _, at = leb(at)
                    defs['fields'].add(fields[idx][1:])
            for n in sizes[2:]:
                idx = 0
                for _ in range(n):
                    delta, at = leb(at)
                    idx += delta
                    _, at = leb(at)
                    _, at = leb(at)
                    defs['methods'].add(methods[idx][1:])
        definitions[owner] = defs
    return definitions, methods, fields, types


def apk(path):
    classes, methods, fields, types = {}, set(), set(), set()
    with zipfile.ZipFile(path) as archive:
        for name in archive.namelist():
            if re.fullmatch(r'classes\d*\.dex', name):
                c, m, f, t = dex(archive.read(name))
                classes.update(c)
                methods.update(m)
                fields.update(f)
                types.update(t)
    return classes, methods, fields, types


def desc(name):
    return 'L' + name.replace('.', '/') + ';'


if __name__ == '__main__':
    app, _, _, _ = apk(ROOT / 'app/build/outputs/apk/release/app-release.apk')
    test, methods, fields, types = apk(ROOT / 'app/build/outputs/apk/androidTest/release/app-release-androidTest.apk')
    known = {}
    for line in (ROOT / 'app/build/outputs/mapping/release/mapping.txt').read_text(encoding='utf-8').splitlines():
        if line and not line[0].isspace() and not line.startswith('#') and line.endswith(':') and ' -> ' in line:
            old, new = line[:-1].split(' -> ', 1)
            known[desc(old)] = old
            known[desc(new)] = old
    for line in (ROOT / 'app/build/outputs/mapping/release/usage.txt').read_text(encoding='utf-8').splitlines():
        if line and not line[0].isspace() and not line.startswith('#'):
            name = line.rstrip(':')
            if '.' in name:
                known[desc(name)] = name

    all_classes = app | test

    def has(owner, kind, member, seen=None):
        seen = set() if seen is None else seen
        if owner in seen or owner not in all_classes:
            return False
        seen.add(owner)
        info = all_classes[owner]
        return member in info[kind] or any(has(base, kind, member, seen) for base in info['bases'])

    missing = {'classes': [], 'methods': [], 'fields': []}
    for t in sorted(types):
        if t in known and t not in all_classes:
            missing['classes'].append({'owner': t, 'original': known[t]})
    for kind, refs in [('methods', methods), ('fields', fields)]:
        for owner, name, signature in sorted(refs):
            if owner in known and not has(owner, kind, (name, signature)):
                missing[kind].append({'owner': owner, 'original': known[owner], 'name': name, 'signature': signature})
    print(json.dumps(missing, indent=2, ensure_ascii=False))
