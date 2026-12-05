"""Jeevan's single-account sync host. Runs on the Mac's private network."""
import argparse
import hashlib
import hmac
import ipaddress
import json
import os
from pathlib import Path
import secrets
import socket
import ssl
import subprocess
from http.server import BaseHTTPRequestHandler, HTTPServer

LIMIT = 2 * 1024 * 1024
COLLECTIONS = ("opportunities", "goals", "sessions", "targets", "focus")
EMPTY = {"format": "opportunity-desk", "version": 1}


def read(path, default):
    if not path.exists():
        return default
    with path.open("rb") as source:
        data = source.read(LIMIT + 1)
    if len(data) > LIMIT:
        raise ValueError("Planner data exceeds the limit.")
    return json.loads(data)


def write(path, value):
    data = json.dumps(value, ensure_ascii=False).encode()
    if len(data) > LIMIT:
        raise ValueError("Planner data exceeds the limit.")
    temporary = path.with_suffix(".pending")
    temporary.write_bytes(data)
    temporary.replace(path)


def phone_plan(data):
    if not isinstance(data, dict) or data.get("format") != EMPTY["format"] or data.get("version") != 1:
        raise ValueError("Invalid planner data.")
    lists = data.get("workLists", {})
    if not isinstance(lists, dict) or not isinstance(lists.get("android", ""), str) or len(lists.get("android", "")) > 20_000:
        raise ValueError("Invalid work list.")
    result = {**EMPTY, "workLists": {"android": lists.get("android", "")}}
    checklists = data.get("checklists")
    if isinstance(checklists, dict) and all(isinstance(value, list) and all(isinstance(label, str) for label in value) for value in checklists.values()):
        result["checklists"] = checklists
    for key in COLLECTIONS:
        rows = data.get(key, [])
        if not isinstance(rows, list) or any(not isinstance(row, dict) for row in rows):
            raise ValueError("Invalid planner items.")
        result[key] = [row for row in rows if key != "sessions" or row.get("type") != "Mac focus"]
    return result


def combined(phone, mac):
    entries = {row["id"]: row for row in phone.get("sessions", []) if isinstance(row.get("id"), str)}
    entries.update({row["id"]: row for row in mac.get("sessions", []) if isinstance(row.get("id"), str)})
    lists = {**phone.get("workLists", {}), "mac": mac.get("workLists", {}).get("mac", "")}
    return {**phone, "sessions": list(entries.values()), "workLists": lists}


def handler(root, secret):
    class SyncHandler(BaseHTTPRequestHandler):
        def setup(self):
            super().setup()
            self.connection.settimeout(5)

        def log_message(self, *args):
            pass

        def reply(self, status, value):
            data = json.dumps(value, ensure_ascii=False).encode()
            if len(data) > LIMIT * 2:
                return self.send_error(413)
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def allowed(self):
            if self.path != "/sync":
                self.send_error(404)
                return False
            if not hmac.compare_digest(self.headers.get("Authorization", "").encode(), ("Bearer " + secret).encode()):
                self.send_error(401)
                return False
            return True

        def do_GET(self):
            if not self.allowed():
                return
            try:
                self.reply(200, combined(read(root / "android.json", EMPTY), read(root / "mac.json", EMPTY)))
            except (ValueError, OSError):
                self.send_error(503)

        def do_POST(self):
            if not self.allowed():
                return
            try:
                size = int(self.headers.get("Content-Length", "0"))
                if not 0 < size <= LIMIT:
                    self.send_error(413)
                    return
                plan = phone_plan(json.loads(self.rfile.read(size)))
                mac = read(root / "mac.json", EMPTY)
                result = combined(plan, mac)
                write(root / "android.json", plan)
                self.reply(200, result)
            except (ValueError, OSError, TypeError, KeyError):
                self.send_error(400)

    return SyncHandler


def serve(root, host, port):
    address = ipaddress.IPv4Address(host)
    if not any(address in ipaddress.IPv4Network(network) for network in ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")):
        raise ValueError("Jeevan requires a private network address.")
    os.umask(0o077)
    root.mkdir(mode=0o700, parents=True, exist_ok=True)
    key, cert = root / "tls.key", root / "tls.crt"
    if not key.exists() or not cert.exists():
        subprocess.run(["/usr/bin/openssl", "req", "-new", "-newkey", "rsa:2048", "-x509", "-sha256", "-nodes",
                        "-days", "3650", "-subj", "/CN=Jeevan Private Sync", "-keyout", str(key), "-out", str(cert)],
                       check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    token_path = root / "account-token.json"
    token = read(token_path, {}).get("token") or secrets.token_urlsafe(32)
    write(token_path, {"token": token})
    mac = root / "mac.json"
    if not mac.exists():
        write(mac, EMPTY)
    fingerprint = hashlib.sha256(ssl.PEM_cert_to_DER_cert(cert.read_text())).hexdigest()
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.load_cert_chain(cert, key)
    parent = os.getppid()
    class PrivateServer(HTTPServer):
        def handle_error(self, request, client_address):
            # A client may abandon a connection after comparing its certificate pin.
            pass

    with PrivateServer((host, port), handler(root, token)) as server:
        server.timeout = 2
        # Wrap after accept so connections without a TLS handshake cannot block the listening socket.
        accept = server.get_request

        def tls_request():
            connection, address = accept()
            connection.settimeout(5)
            try:
                return context.wrap_socket(connection, server_side=True), address
            except OSError:
                connection.close()
                raise

        server.get_request = tls_request
        actual_port = server.server_port
        write(root / "pairing.json", {"code": f"jeevan1|{host}|{actual_port}|{fingerprint}|{token}"})
        while os.getppid() == parent:
            server.handle_request()


def private_ip():
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as probe:
        probe.connect(("192.0.2.1", 9))
        return probe.getsockname()[0]


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("root", type=Path)
    cli.add_argument("--host")
    cli.add_argument("--port", type=int, default=8874)
    args = cli.parse_args()
    serve(args.root, args.host or private_ip(), args.port)
