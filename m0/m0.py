#!/usr/bin/env python3
"""M0 spike driver: send one command to the pocket-agent M0 host over adb and print the JSON result.

  python3 m0/m0.py -s SERIAL dump name=t1        # tree -> m0/out/SERIAL/t1.json
  python3 m0/m0.py -s SERIAL shot name=s1        # screenshot -> m0/out/SERIAL/s1.jpg
  python3 m0/m0.py -s SERIAL settext ref=9 "text=深色 主题"
Ints go as --ei, true/false as --ez, everything else as --es.
"""
import argparse, json, pathlib, re, shlex, subprocess, sys

PKG = "dev.pocketagent.m0host"
OUT = pathlib.Path(__file__).resolve().parent / "out"


def send(serial, op, kv):
    parts = ["am", "broadcast", "-a", "dev.pocketagent.m0.CMD", "-p", PKG, "--es", "op", op]
    for k, v in kv.items():
        if re.fullmatch(r"-?\d+", v):
            parts += ["--ei", k, v]
        elif v in ("true", "false"):
            parts += ["--ez", k, v]
        else:
            parts += ["--es", k, v]
    # adb joins its arguments and hands them to the device shell, so quote once more for that shell.
    remote = " ".join(shlex.quote(p) for p in parts)
    out = subprocess.run(["adb", "-s", serial, "shell", remote], capture_output=True, text=True).stdout
    m = re.search(r'data="(.*)"\s*$', out, re.S)
    if not m:
        return {"ok": False, "error": "no result (service off?)", "raw": out.strip()}
    res = json.loads(m.group(1))
    if res.get("file"):
        dest = OUT / serial
        dest.mkdir(parents=True, exist_ok=True)
        subprocess.run(["adb", "-s", serial, "pull", f"/sdcard/Android/data/{PKG}/files/out/{res['file']}",
                        str(dest / res["file"])], capture_output=True)
        res["local"] = str(dest / res["file"])
    return res


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("-s", "--serial", required=True)
    ap.add_argument("op")
    ap.add_argument("kv", nargs="*")
    a = ap.parse_args()
    kv = dict(x.split("=", 1) for x in a.kv)
    print(json.dumps(send(a.serial, a.op, kv), ensure_ascii=False))


if __name__ == "__main__":
    sys.exit(main())
