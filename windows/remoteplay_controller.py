"""Remote Play Controller for Windows.

Controls the Android "Remote Play" receiver phones on the same Wi-Fi/network:
PLAY / STOP the looping video, close all apps, lock the phone, and send a video.
Only Python's standard library is used.
"""

import json
import os
import queue
import socket
import threading
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

TCP_PORT = 8765
UDP_PORT = 8766
APP_VERSION = 5  # version of the Android app this controller is made for
CONFIG = Path.home() / ".remoteplay_windows.json"


# ---------------------------------------------------------------- protocol


def read_line(sock):
    """Reads one text line from a socket (up to the newline)."""
    data = b""
    while True:
        ch = sock.recv(1)
        if not ch:
            return data.decode(errors="replace").strip() if data else None
        if ch == b"\n":
            return data.decode(errors="replace").strip()
        if ch != b"\r":
            data += ch
        if len(data) > 512:
            return None


def talk(ip, line, payload=None, read_timeout=5.0, port=None):
    """Sends one command line (plus optional raw bytes) and returns the one-line reply."""
    with socket.create_connection((ip, port or TCP_PORT), timeout=2) as s:
        s.settimeout(read_timeout)
        s.sendall((line + "\n").encode())
        if payload is not None:
            payload(s)
        return read_line(s) or "NO_REPLY"


def ask_version(ip, connect_timeout=2.0, port=None):
    """Asks a receiver which app version it runs. Returns 0 if it doesn't say."""
    try:
        with socket.create_connection((ip, port or TCP_PORT), timeout=connect_timeout) as s:
            s.settimeout(1.5)
            s.sendall(b"VERSION\n")
            reply = read_line(s) or ""
        if reply.startswith("VERSION "):
            return int(reply[8:].strip())
    except (OSError, ValueError):
        pass
    return 0


def hello(ip, connect_timeout=2.0, port=None):
    """Asks one address who it is.

    A current receiver answers 'HERE id name' without needing the PIN. Older versions of the
    app don't know HELLO but still answer with an error line, which shows a receiver is there:
      BAD_PIN     -> an earlier pairing version (can still PLAY / STOP / send video)
      BAD_REQUEST -> the very first version (can only PLAY / STOP)
    """
    try:
        with socket.create_connection((ip, port or TCP_PORT), timeout=connect_timeout) as s:
            s.settimeout(1.5)
            s.sendall(b"HELLO\n")
            reply = read_line(s)
    except OSError:
        return None
    if not reply:
        return None
    parts = reply.split(" ", 2)
    if len(parts) == 3 and parts[0] == "HERE":
        version = ask_version(ip, connect_timeout, port) or 4
        return {"id": parts[1], "name": parts[2], "ip": ip, "version": version}
    if reply == "BAD_PIN":
        return {"id": "", "name": "Older app version", "ip": ip, "version": 3}
    if reply == "BAD_REQUEST":
        return {"id": "", "name": "Very old app version", "ip": ip, "version": 1}
    return None


def version_note(version):
    if not version:
        return ""
    if version >= APP_VERSION:
        return f" (app v{version})"
    return f" (older app v{version})"


def local_ips():
    """This PC's private IPv4 addresses (Wi-Fi / Ethernet)."""
    found = []

    def add(ip):
        if (
            ip
            and ip not in found
            and not ip.startswith(("127.", "169.254."))
            and (ip.startswith(("192.168.", "10.")) or ip.split(".")[0] == "172")
        ):
            found.append(ip)

    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))  # no packet is sent; this just picks the main interface
        add(s.getsockname()[0])
        s.close()
    except OSError:
        pass
    try:
        for ip in socket.gethostbyname_ex(socket.gethostname())[2]:
            add(ip)
    except OSError:
        pass
    return found


def discover(timeout=2.5, udp_port=None):
    """Shouts 'who is there?' on every network and collects the answering phones."""
    import select

    port = udp_port or UDP_PORT
    socks = []
    for ip in local_ips() or ["0.0.0.0"]:
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            s.bind((ip, 0))
            targets = ["255.255.255.255"]
            if ip != "0.0.0.0":
                targets.insert(0, ".".join(ip.split(".")[:3] + ["255"]))
            for _ in range(2):
                for t in targets:
                    try:
                        s.sendto(b"REMOTEPLAY_WHO", (t, port))
                    except OSError:
                        pass
            socks.append(s)
        except OSError:
            pass

    found = {}
    import time

    end = time.time() + timeout
    while socks and time.time() < end:
        ready, _, _ = select.select(socks, [], [], 0.3)
        for s in ready:
            try:
                data, addr = s.recvfrom(256)
            except OSError:
                continue
            text = data.decode(errors="replace").strip()
            if text.startswith("REMOTEPLAY_HERE "):
                parts = text.split(" ", 2)
                if len(parts) == 3:
                    found[parts[1]] = {"id": parts[1], "name": parts[2], "ip": addr[0]}
    for s in socks:
        s.close()
    return list(found.values())


def scan():
    """Backup search: tries every address from x.x.x.1 to x.x.x.254 on this PC's network."""
    found = {}
    lock = threading.Lock()

    def probe(ip):
        info = hello(ip, 0.4)
        if info:
            with lock:
                found[info["id"] or info["ip"]] = info

    with ThreadPoolExecutor(max_workers=64) as pool:
        for mine in local_ips():
            base = ".".join(mine.split(".")[:3])
            for i in range(1, 255):
                pool.submit(probe, f"{base}.{i}")
    return list(found.values())


def send_command(phone, line, payload=None, read_timeout=5.0):
    """Sends a command to a saved phone. If its IP changed, finds it again and retries once."""
    ip = phone["ip"]
    try:
        return talk(ip, line, payload, read_timeout)
    except OSError:
        pass
    for found in discover(2.5) or scan():
        if found["id"] == phone["id"]:
            phone["ip"] = found["ip"]
            try:
                return talk(found["ip"], line, payload, read_timeout)
            except OSError:
                break
    return "UNREACHABLE"


def upload_video(phone, path, progress=None):
    size = os.path.getsize(path)
    last = [-1]

    def payload(sock):
        sent = 0
        with open(path, "rb") as f:
            while True:
                chunk = f.read(64 * 1024)
                if not chunk:
                    break
                sock.sendall(chunk)
                sent += len(chunk)
                pct = int(sent * 100 / size)
                if progress and pct != last[0]:
                    last[0] = pct
                    progress(pct)

    return send_command(phone, f"UPLOAD {phone['pin']} {size}", payload, read_timeout=120.0)


def describe(cmd, reply):
    if reply.startswith("OK"):
        return {
            "PLAY": "Playing",
            "STOP": "Stopped",
            "CLOSEAPPS": "Closing all apps",
            "SLEEP": "Closing apps and locking",
            "UPLOAD": "Video sent",
        }.get(cmd, "OK")
    return {
        "BAD_REQUEST": "That phone has an older app version that can't do this. Update its app.",
        "NO_VIDEO": "No video on phone yet. Use Send video.",
        "BAD_PIN": "PIN no longer matches. Remove and add again.",
        "NO_ACCESS": "Phone control is off on that phone (Allow phone control)",
        "UNREACHABLE": "Can't reach the phone (same Wi-Fi? receiver running?)",
        "ERROR": "Phone couldn't save the video (storage full?)",
    }.get(reply, f"Reply: {reply}")


def load_phones():
    try:
        return json.loads(CONFIG.read_text(encoding="utf-8"))
    except Exception:
        return []


def save_phones(phones):
    try:
        CONFIG.write_text(json.dumps(phones, indent=2), encoding="utf-8")
    except OSError:
        pass


# --------------------------------------------------------------------- GUI


def main():
    import tkinter as tk
    from tkinter import filedialog, messagebox, simpledialog, ttk

    root = tk.Tk()
    root.title("Remote Play Controller")
    root.geometry("820x540")
    root.minsize(700, 460)

    phones = load_phones()
    inbox = queue.Queue()

    def post(fn):
        inbox.put(fn)

    def pump():
        try:
            while True:
                inbox.get_nowait()()
        except queue.Empty:
            pass
        root.after(100, pump)

    # -- list of phones
    top = ttk.Frame(root, padding=10)
    top.pack(fill="x")
    ttk.Button(top, text="Find phones", command=lambda: find_phones()).pack(side="left")
    ttk.Button(top, text="Add by IP address", command=lambda: add_manual()).pack(side="left", padx=6)
    ttk.Button(top, text="Remove selected", command=lambda: remove_selected()).pack(side="left")

    tree = ttk.Treeview(root, columns=("name", "ip", "status"), show="headings", selectmode="extended")
    tree.heading("name", text="Phone")
    tree.heading("ip", text="IP address")
    tree.heading("status", text="Status")
    tree.column("name", width=200)
    tree.column("ip", width=130)
    tree.column("status", width=420)
    tree.pack(fill="both", expand=True, padx=10)

    hint = ttk.Label(
        root,
        text="Select one or more phones, then press a button. With nothing selected, it applies to all phones.",
    )
    hint.pack(anchor="w", padx=10, pady=(4, 0))

    # -- action buttons
    actions = ttk.Frame(root, padding=10)
    actions.pack(fill="x")
    big = ttk.Style()
    big.configure("Big.TButton", font=("Segoe UI", 12, "bold"), padding=10)
    for text, cmd in [
        ("PLAY", "PLAY"),
        ("STOP", "STOP"),
        ("Close all apps", "CLOSEAPPS"),
        ("Close apps + lock", "SLEEP"),
    ]:
        ttk.Button(actions, text=text, style="Big.TButton", command=lambda c=cmd: run_cmd(c)).pack(
            side="left", expand=True, fill="x", padx=3
        )
    ttk.Button(actions, text="Send video...", style="Big.TButton", command=lambda: send_video()).pack(
        side="left", expand=True, fill="x", padx=3
    )

    status = tk.StringVar(value="Ready.")
    ttk.Label(root, textvariable=status, padding=(10, 0, 10, 10)).pack(anchor="w")

    # -- helpers
    def refresh_tree():
        keep = set(tree.selection())
        tree.delete(*tree.get_children())
        for p in phones:
            tree.insert(
                "",
                "end",
                iid=p["id"],
                values=(p["name"] + version_note(p.get("version")), p["ip"], p.get("last", "")),
            )
        for iid in keep:
            if tree.exists(iid):
                tree.selection_add(iid)

    def set_phone_status(pid, text):
        for p in phones:
            if p["id"] == pid:
                p["last"] = text
        if tree.exists(pid):
            tree.set(pid, "status", text)

    def targets():
        sel = set(tree.selection()) or {p["id"] for p in phones}
        return [p for p in phones if p["id"] in sel]

    def add_phone(info, pin):
        # Very old apps can't tell us an id, so the IP address stands in for it.
        pid = info["id"] or "ip-" + info["ip"]
        for p in phones:
            if p["id"] == pid:
                p.update(name=info["name"], ip=info["ip"], pin=pin, version=info.get("version"))
                break
        else:
            phones.append(
                {
                    "id": pid,
                    "name": info["name"],
                    "ip": info["ip"],
                    "pin": pin,
                    "version": info.get("version"),
                }
            )
        save_phones(phones)
        refresh_tree()

    # -- finding / adding phones
    def find_phones():
        status.set("Looking for phones on your network...")

        def work():
            found = discover(2.5)
            if not found:
                post(lambda: status.set("Still looking (checking every address, about 10 seconds)..."))
                found = scan()
            post(lambda: found_phones(found))

        threading.Thread(target=work, daemon=True).start()

    def found_phones(found):
        if not found:
            status.set(
                "No phone found. Make sure the receiver is running on the phone and both are on the "
                "same Wi-Fi, or use 'Add by IP address'."
            )
            return
        status.set(f"Found {len(found)} phone(s).")
        for info in found:
            pid = info["id"] or "ip-" + info["ip"]
            known = next((p for p in phones if p["id"] == pid), None)
            if known:
                known["ip"] = info["ip"]
                continue
            pin = simpledialog.askstring(
                "Pair phone",
                f"PIN for {info['name']} ({info['ip']}):\n(shown on the phone under 'This phone plays')",
                parent=root,
            )
            if pin:
                check_and_add(info, pin.strip())
        save_phones(phones)
        refresh_tree()

    def check_and_add(info, pin):
        status.set(f"Pairing with {info['name']}...")

        def work():
            try:
                reply = talk(info["ip"], f"PING {pin}")
            except OSError:
                reply = "UNREACHABLE"

            def done():
                # BAD_REQUEST: the very first app version, which can't check PINs but does answer.
                if reply.startswith("OK") or reply == "BAD_REQUEST":
                    add_phone(info, pin)
                    status.set(f"Paired with {info['name']}{version_note(info.get('version'))}.")
                elif reply == "BAD_PIN":
                    status.set("Wrong PIN.")
                else:
                    status.set("Couldn't connect to that phone.")

            post(done)

        threading.Thread(target=work, daemon=True).start()

    def add_manual():
        ip = simpledialog.askstring("Add phone", "IP address shown on the phone:", parent=root)
        if not ip:
            return
        pin = simpledialog.askstring("Add phone", "Pairing PIN shown on the phone:", parent=root)
        if not pin:
            return
        ip, pin = ip.strip(), pin.strip()
        status.set(f"Connecting to {ip}...")

        def work():
            info = hello(ip)
            if info is None:
                post(
                    lambda: status.set(
                        f"Couldn't reach {ip}. Check the IP, that the receiver is running, and that "
                        "this PC and the phone are on the same Wi-Fi."
                    )
                )
                return
            post(lambda: check_and_add(info, pin))

        threading.Thread(target=work, daemon=True).start()

    def remove_selected():
        sel = set(tree.selection())
        if not sel:
            messagebox.showinfo("Remove", "Select the phone(s) to remove first.")
            return
        phones[:] = [p for p in phones if p["id"] not in sel]
        save_phones(phones)
        refresh_tree()

    # -- commands
    def run_cmd(cmd):
        chosen = targets()
        if not chosen:
            status.set("No phones yet. Press 'Find phones' or 'Add by IP address'.")
            return
        status.set(f"Sending {cmd} to {len(chosen)} phone(s)...")
        for p in chosen:
            set_phone_status(p["id"], "Sending...")

            def work(phone=p):
                reply = send_command(phone, f"{cmd} {phone['pin']}")
                text = describe(cmd, reply)

                def done():
                    set_phone_status(phone["id"], text)
                    if tree.exists(phone["id"]):
                        tree.set(phone["id"], "ip", phone["ip"])
                    save_phones(phones)

                post(done)

            threading.Thread(target=work, daemon=True).start()

    def send_video():
        chosen = targets()
        if not chosen:
            status.set("No phones yet. Press 'Find phones' or 'Add by IP address'.")
            return
        path = filedialog.askopenfilename(
            title="Choose the video to send",
            filetypes=[("Video", "*.mp4 *.mkv *.mov *.webm *.3gp *.avi"), ("All files", "*.*")],
        )
        if not path:
            return
        status.set(f"Sending {os.path.basename(path)}...")

        def work():
            for phone in chosen:
                post(lambda ph=phone: set_phone_status(ph["id"], "Sending video... 0%"))
                reply = upload_video(
                    phone,
                    path,
                    lambda pct, ph=phone: post(
                        lambda: set_phone_status(ph["id"], f"Sending video... {pct}%")
                    ),
                )
                text = describe("UPLOAD", reply)
                post(lambda ph=phone, t=text: set_phone_status(ph["id"], t))
            post(lambda: (save_phones(phones), refresh_tree(), status.set("Done sending.")))

        threading.Thread(target=work, daemon=True).start()

    refresh_tree()
    pump()
    if not phones:
        status.set("No phones yet. Press 'Find phones' (or 'Add by IP address').")
    root.mainloop()


if __name__ == "__main__":
    main()
