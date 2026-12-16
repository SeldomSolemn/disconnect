#!/usr/bin/env python3
"""Checks a built classes.dex against the Android API list: everything it calls must exist on the
oldest Android version the app supports. Run by build.sh; exits 1 when something does not.

    check-api.py classes.dex api-versions.xml MIN_SDK
"""
import struct
import sys
import xml.etree.ElementTree as ET


# StringBuilder and StringBuffer get these from a parent class that the API list leaves out.
# All of them have been there since the first Android version.
HIDDEN_PARENT = {"java/lang/StringBuilder", "java/lang/StringBuffer"}
HIDDEN_PARENT_METHODS = {"setLength", "capacity", "ensureCapacity", "trimToSize", "setCharAt", "substring", "getChars",
                         "codePointAt", "codePointBefore", "codePointCount", "offsetByCodePoints", "charAt", "length",
                         "subSequence", "indexOf", "lastIndexOf"}


def read_dex(data):
    sizes = struct.unpack_from("<12I", data, 0x38)
    (n_str, o_str, n_type, o_type, n_proto, o_proto, n_field, o_field, n_method, o_method, n_class, o_class) = sizes

    def string(i):
        off = struct.unpack_from("<I", data, o_str + 4 * i)[0]
        while data[off] & 0x80:  # skip the length (uleb128)
            off += 1
        off += 1
        return data[off:data.index(b"\0", off)].decode("utf-8", "replace")

    def type_name(i):
        return string(struct.unpack_from("<I", data, o_type + 4 * i)[0])

    def proto(i):
        _, ret, params_off = struct.unpack_from("<3I", data, o_proto + 12 * i)
        params = []
        if params_off:
            count = struct.unpack_from("<I", data, params_off)[0]
            params = [type_name(t) for t in struct.unpack_from(f"<{count}H", data, params_off + 4)]
        return "(" + "".join(params) + ")" + type_name(ret)

    defined = {type_name(struct.unpack_from("<I", data, o_class + 32 * i)[0]) for i in range(n_class)}
    methods, fields = set(), set()
    for i in range(n_method):
        cls, pro, name = struct.unpack_from("<HHI", data, o_method + 8 * i)
        methods.add((type_name(cls), string(name) + proto(pro)))
    for i in range(n_field):
        cls, _, name = struct.unpack_from("<HHI", data, o_field + 8 * i)
        fields.add((type_name(cls), string(name)))
    return defined, methods, fields


def read_api(path):
    classes = {}
    for cls in ET.parse(path).getroot().iter("class"):
        since = float(cls.get("since", "1"))
        entry = {"since": since, "supers": [], "methods": {}, "fields": {}}
        for child in cls:
            if child.tag in ("extends", "implements"):
                entry["supers"].append(child.get("name"))
            elif child.tag == "method":
                entry["methods"][child.get("name")] = float(child.get("since", since))
            elif child.tag == "field":
                entry["fields"][child.get("name")] = float(child.get("since", since))
        classes[cls.get("name")] = entry
    return classes


def lookup(classes, owner, kind, name, seen=None):
    """The API level at which owner.name became usable, looking through parent classes; None if unknown."""
    seen = seen or set()
    if owner in seen or owner not in classes:
        return None
    seen.add(owner)
    entry = classes[owner]
    if name in entry[kind]:
        return max(entry[kind][name], entry["since"])
    found = [lookup(classes, parent, kind, name, seen) for parent in entry["supers"]]
    found = [level for level in found if level is not None]
    return max(min(found), entry["since"]) if found else None


def main():
    dex_path, api_path, min_sdk = sys.argv[1], sys.argv[2], float(sys.argv[3])
    defined, methods, fields = read_dex(open(dex_path, "rb").read())
    classes = read_api(api_path)
    problems, checked = [], 0
    for kind, refs in (("methods", methods), ("fields", fields)):
        for owner, name in sorted(refs):
            if owner in defined or owner.startswith("["):
                continue
            plain = owner[1:-1]
            checked += 1
            if plain not in classes:
                problems.append(f"{plain}: not part of Android at all")
                continue
            level = lookup(classes, plain, kind, name)
            if level is None and plain in HIDDEN_PARENT and name.split("(")[0] in HIDDEN_PARENT_METHODS:
                level = 1
            if level is None:
                problems.append(f"{plain}.{name}: not part of Android")
            elif level > min_sdk:
                problems.append(f"{plain}.{name}: needs Android API {level:g}")
    for line in problems:
        print("  " + line)
    print(f"API check: {checked} platform references, {len(problems)} not available on API {min_sdk:g}")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
