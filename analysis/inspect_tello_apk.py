import hashlib
import json
import pathlib
import re
import struct
import zipfile

ROOT = pathlib.Path(r"C:\Users\breno\Desktop\Tello")
APK_PATH = ROOT / "software" / "tello.apk"
OUT_JSON = ROOT / "analysis" / "deep_static_report.json"


def read_uleb128(buf, off):
    res, shift = 0, 0
    while True:
        b = buf[off]
        off += 1
        res |= (b & 0x7F) << shift
        if not (b & 0x80):
            break
        shift += 7
    return res, off


def parse_elf_details(data: bytes):
    if len(data) < 52 or data[:4] != b"\x7fELF":
        return {"valid_elf": False}
    ei_class = data[4]
    e_machine = struct.unpack_from("<H", data, 18)[0]
    arch = {40: "ARM (32-bit)", 183: "AArch64 (64-bit)", 3: "x86", 62: "x86_64"}.get(
        e_machine, f"machine_{e_machine}"
    )
    pt_loads = []
    if ei_class == 2 and len(data) >= 64:
        e_phoff = struct.unpack_from("<Q", data, 32)[0]
        e_phentsize, e_phnum = struct.unpack_from("<HH", data, 54)
        for i in range(e_phnum):
            off = e_phoff + i * e_phentsize
            if off + e_phentsize <= len(data):
                p_type = struct.unpack_from("<I", data, off)[0]
                if p_type == 1:
                    p_align = struct.unpack_from("<Q", data, off + 48)[0]
                    pt_loads.append(hex(p_align))
    elif ei_class == 1 and len(data) >= 52:
        e_phoff = struct.unpack_from("<I", data, 28)[0]
        e_phentsize, e_phnum = struct.unpack_from("<HH", data, 42)
        for i in range(e_phnum):
            off = e_phoff + i * e_phentsize
            if off + e_phentsize <= len(data):
                p_type = struct.unpack_from("<I", data, off)[0]
                if p_type == 1:
                    p_align = struct.unpack_from("<I", data, off + 28)[0]
                    pt_loads.append(hex(p_align))

    jnis = sorted(set(m.decode("ascii", "ignore") for m in re.findall(rb"Java_[A-Za-z0-9_]+", data)))
    dt_needed = sorted(set(m.decode("ascii", "ignore") for m in re.findall(rb"lib[A-Za-z0-9_.-]+\.so", data)))
    return {
        "valid_elf": True,
        "bits": 64 if ei_class == 2 else 32,
        "arch": arch,
        "e_machine": e_machine,
        "pt_load_align": pt_loads,
        "so_refs": dt_needed,
        "jni_count": len(jnis),
        "jni_exports": jnis,
    }


def extract_crc_table(dex: bytes, cls_data_off: int, meth_off: int, str_off: int):
    p = cls_data_off
    sf, p = read_uleb128(dex, p)
    inf, p = read_uleb128(dex, p)
    dm, p = read_uleb128(dex, p)
    vm, p = read_uleb128(dex, p)
    for _ in range(sf + inf):
        _, p = read_uleb128(dex, p)
        _, p = read_uleb128(dex, p)
    midx = 0
    for _ in range(dm):
        diff, p = read_uleb128(dex, p)
        midx += diff
        _, p = read_uleb128(dex, p)
        coff, p = read_uleb128(dex, p)
        _, _, nidx = struct.unpack_from("<HHI", dex, meth_off + midx * 8)
        d_off = struct.unpack_from("<I", dex, str_off + nidx * 4)[0]
        _, sp = read_uleb128(dex, d_off)
        mname = dex[sp : dex.index(0, sp)].decode("utf-8", "replace")
        if mname == "<clinit>" and coff:
            sz = struct.unpack_from("<I", dex, coff + 12)[0]
            ins = dex[coff + 16 : coff + 16 + sz * 2]
            idx0 = ins.find(b"\x00\x03")
            if idx0 != -1:
                ew, elen = struct.unpack_from("<HI", ins, idx0 + 2)
                fmt = "<" + ("I" if ew == 4 else "H" if ew == 2 else "B") * elen
                return list(struct.unpack_from(fmt, ins, idx0 + 8))
    return []


def verify_crc_tables(crc16_tbl, crc8_tbl):
    # CRC-16/MCRF4XX or Kermit poly 0x8408 (reversed 0x1021)
    gen16 = []
    for i in range(256):
        c = i
        for _ in range(8):
            c = (c >> 1) ^ 0x8408 if (c & 1) else (c >> 1)
        gen16.append(c)
    # CRC-8/MAXIM (poly 0x8C reversed 0x31)
    gen8 = []
    for i in range(256):
        c = i
        for _ in range(8):
            c = (c >> 1) ^ 0x8C if (c & 1) else (c >> 1)
        gen8.append(c)
    return {
        "crc16_matches_poly_0x8408": crc16_tbl == gen16,
        "crc8_matches_poly_0x8C": crc8_tbl == gen8,
    }


def main():
    report = {"apk_sha256": hashlib.sha256(APK_PATH.read_bytes()).hexdigest(), "apk_size": APK_PATH.stat().st_size}
    with zipfile.ZipFile(APK_PATH, "r") as z:
        binaries = []
        for name in sorted(z.namelist()):
            if name.startswith(("lib/", "assets/ijm_lib/")) or name in (
                "classes.dex",
                "resources.arsc",
                "AndroidManifest.xml",
                "assets/ijiami.ajm",
                "assets/af.bin",
                "assets/signed.bin",
                "assets/asr/common.jet",
            ):
                data = z.read(name)
                entry = {
                    "path": name,
                    "size": len(data),
                    "sha256": hashlib.sha256(data).hexdigest(),
                }
                if name.endswith(".so"):
                    entry["elf"] = parse_elf_details(data)
                binaries.append(entry)
        report["binaries"] = binaries

        dex = z.read("classes.dex")
        str_cnt, str_off, type_cnt, type_off, proto_cnt, proto_off, field_cnt, field_off, meth_cnt, meth_off, cls_cnt, cls_off = struct.unpack_from(
            "<12I", dex, 56
        )

        def get_str(idx):
            d_off = struct.unpack_from("<I", dex, str_off + idx * 4)[0]
            _, sp = read_uleb128(dex, d_off)
            return dex[sp : dex.index(0, sp)].decode("utf-8", "replace")

        def get_type(idx):
            return get_str(struct.unpack_from("<I", dex, type_off + idx * 4)[0])

        def get_field(idx):
            cidx, tidx, nidx = struct.unpack_from("<HHI", dex, field_off + idx * 8)
            return get_type(cidx), get_type(tidx), get_str(nidx)

        def get_proto(idx):
            _, ret, p_off = struct.unpack_from("<III", dex, proto_off + idx * 12)
            params = []
            if p_off:
                cnt = struct.unpack_from("<I", dex, p_off)[0]
                for j in range(cnt):
                    params.append(get_type(struct.unpack_from("<H", dex, p_off + 4 + j * 2)[0]))
            return f"({''.join(params)}){get_type(ret)}"

        def get_meth(idx):
            cidx, pidx, nidx = struct.unpack_from("<HHI", dex, meth_off + idx * 8)
            return get_type(cidx), get_str(nidx), get_proto(pidx)

        pkg_stats = {}
        crc16_tbl = []
        crc8_tbl = []
        core_classes = {}

        for i in range(cls_cnt):
            tidx = struct.unpack_from("<I", dex, cls_off + i * 32)[0]
            cd_off = struct.unpack_from("<I", dex, cls_off + i * 32 + 24)[0]
            desc = get_type(tidx)
            parts = desc.lstrip("L").rstrip(";").split("/")
            top = "/".join(parts[:3]) if len(parts) >= 3 else "/".join(parts[:-1])
            if cd_off == 0:
                continue
            p = cd_off
            sf, p = read_uleb128(dex, p)
            inf, p = read_uleb128(dex, p)
            dm, p = read_uleb128(dex, p)
            vm, p = read_uleb128(dex, p)
            fields = []
            for kind, cnt in [("static", sf), ("instance", inf)]:
                fidx = 0
                for _ in range(cnt):
                    diff, p = read_uleb128(dex, p)
                    fidx += diff
                    fl, p = read_uleb128(dex, p)
                    _, ft, fn = get_field(fidx)
                    fields.append({"kind": kind, "name": fn, "type": ft, "flags": hex(fl)})
            methods = []
            w_c, ok_c = 0, 0
            for kind, cnt in [("direct", dm), ("virtual", vm)]:
                midx = 0
                for _ in range(cnt):
                    diff, p = read_uleb128(dex, p)
                    midx += diff
                    fl, p = read_uleb128(dex, p)
                    coff, p = read_uleb128(dex, p)
                    _, mn, mp = get_meth(midx)
                    sz = struct.unpack_from("<I", dex, coff + 12)[0] if coff else 0
                    wiped = False
                    if coff and sz > 2:
                        ins = dex[coff + 16 : coff + 16 + sz * 2]
                        wiped = all(b == 0 for b in ins[4:])
                    if coff:
                        if wiped:
                            w_c += 1
                        else:
                            ok_c += 1
                    methods.append({"kind": kind, "name": mn, "sig": mp, "insns_units": sz, "wiped": wiped})
            st = pkg_stats.setdefault(top, {"wiped": 0, "intact": 0})
            st["wiped"] += w_c
            st["intact"] += ok_c

            if desc == "Lcom/ryzerobotics/tello/gcs/core/a;":
                crc16_tbl = extract_crc_table(dex, cd_off, meth_off, str_off)
            elif desc == "Lcom/ryzerobotics/tello/gcs/core/b;":
                crc8_tbl = extract_crc_table(dex, cd_off, meth_off, str_off)

            if any(
                desc.startswith(pfx)
                for pfx in (
                    "Lcom/ryzerobotics/tello/gcs/core/",
                    "Lcom/ryzerobotics/tello/gcs/engine/video/",
                    "Lcom/ryzerobotics/tello/gcs/ui/bean/",
                    "Lcom/sdk/DreamDroneParser",
                    "Ls/h/e/l/l/",
                )
            ):
                core_classes[desc] = {"fields": fields, "methods": methods}

        urls = sorted(
            set(
                get_str(i)
                for i in range(str_cnt)
                if any(
                    k in get_str(i).lower()
                    for k in ("http://", "https://", "192.168.", "ryzerobotics", "dji", "aasky", "udp", "rtmp", "rtsp")
                )
                and len(get_str(i)) < 220
            )
        )

        report["dex_summary"] = {
            "strings": str_cnt,
            "types": type_cnt,
            "methods": meth_cnt,
            "classes": cls_cnt,
            "total_wiped": sum(v["wiped"] for v in pkg_stats.values()),
            "total_intact": sum(v["intact"] for v in pkg_stats.values()),
            "top_packages": dict(
                sorted(pkg_stats.items(), key=lambda x: -(x[1]["wiped"] + x[1]["intact"]))[:30]
            ),
        }
        report["crc_verification"] = verify_crc_tables(crc16_tbl, crc8_tbl)
        report["crc16_table_hex"] = [f"0x{x:04x}" for x in crc16_tbl]
        report["crc8_table_hex"] = [f"0x{x:02x}" for x in crc8_tbl]
        report["core_classes"] = core_classes
        report["urls_and_endpoints"] = urls

    OUT_JSON.write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")
    print(f"Wrote {OUT_JSON} ({OUT_JSON.stat().st_size} bytes)")
    print("CRC verification:", report["crc_verification"])
    print("Total wiped vs intact:", report["dex_summary"]["total_wiped"], report["dex_summary"]["total_intact"])


if __name__ == "__main__":
    main()
