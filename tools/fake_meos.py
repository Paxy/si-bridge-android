#!/usr/bin/env python3
"""Fake MeOS online-punch server: proves the Android bridge sends what MeOS expects.

Usage:  python3 tools/fake_meos.py [port]
Then in the app: MeOS IP = IP of this machine, port = same port, tap "Connect MeOS"
and "Test card" (or read a real SI-Card on the Reader BT).

Parsing follows MeOS code/SportIdent.cpp MonitorTCPSI():
  15 byte little-endian header: Type(1), CodeNo(2), SICardNo(4), CodeDay(4), CodeTime(4)
  Type 64 -> CodeNo is the punch count and 8*CodeNo bytes follow: {Code(4), Time(4)}
"""
import socket
import struct
import sys

MSG_START, MSG_FINISH, MSG_CHECK = 1, 2, 3


def fmt_time(t100):
    ms = t100 * 10
    s, ms = divmod(ms, 1000)
    m, s = divmod(s, 60)
    h, m = divmod(m, 60)
    return f"{h:02d}:{m:02d}:{s:02d}.{ms:03d}"


def handle(client, addr):
    print(f"--- client {addr[0]}:{addr[1]}", flush=True)
    buf = b""
    while True:
        while len(buf) < 15:
            chunk = client.recv(65536)
            if not chunk:
                print("--- client closed the connection", flush=True)
                return
            buf += chunk
        typ, code_no, card_no, day, code_time = struct.unpack("<BHIII", buf[:15])
        buf = buf[15:]
        if typ == 64 and 2 <= code_no <= 192 and code_time == 0:
            need = 8 * code_no
            while len(buf) < need:
                chunk = client.recv(65536)
                if not chunk:
                    print("!!! connection dropped in the middle of the punch block", flush=True)
                    return
                buf += chunk
            block, buf = buf[:need], buf[need:]
            punches = [struct.unpack("<II", block[i * 8:(i + 1) * 8]) for i in range(code_no)]
            print(f"card #{card_no}  punches={code_no}  (CodeDay={day} ignored)", flush=True)
            for code, t in punches:
                kind = {MSG_START: "START", MSG_FINISH: "FINISH", MSG_CHECK: "CHECK"}.get(code, "control")
                print(f"   {kind:8s} code={code:<5d} {fmt_time(t)}", flush=True)
        else:
            print(f"single punch: type={typ} code={code_no} card={card_no} "
                  f"time={code_time}", flush=True)


def main():
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 10000
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("0.0.0.0", port))
    srv.listen(5)
    print(f"fake MeOS listening on 0.0.0.0:{port} (Ctrl+C to stop)", flush=True)
    try:
        while True:
            client, addr = srv.accept()
            try:
                handle(client, addr)
            finally:
                client.close()
    except KeyboardInterrupt:
        print("\ndone")
    finally:
        srv.close()


if __name__ == "__main__":
    main()
