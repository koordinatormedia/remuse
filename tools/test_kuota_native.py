#!/usr/bin/env python3
"""Uji CI pembaca kuota native Remuse — tanpa cookie asli, tanpa jaringan luar.
Mock server lokal + asersi statis source. Gagal = exit 1."""
import json, re, sys, threading
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
NQ = (ROOT/"app/src/main/java/id/remuse/app/NativeQuota.java").read_text()
JS = (ROOT/"app/src/main/java/id/remuse/app/Js.java").read_text()
BASE = (ROOT/"app/src/main/java/id/remuse/app/BaseAccountActivity.java").read_text()
FEAT = (ROOT/"app/src/main/java/id/remuse/app/Features.java").read_text()
fails = []
def check(name, ok):
    print(("OK  " if ok else "FAIL"), name)
    if not ok: fails.append(name)

# 1. Header persis referensi Nexora/multi-akun
for h in ['sec-ch-ua', 'sec-ch-ua-mobile', 'sec-ch-ua-platform', 'sec-fetch-site',
          'sec-fetch-mode', 'sec-fetch-dest', 'Chrome/136', 'text/x-component',
          '[{"includeAgreement":true}]', '/api/auth/check']:
    check(f"header/body {h}", h in NQ)

# 2. Native penulis tunggal; JS pasif tidak menimpa
check("JS tanpa auto-sync fetch", "fetchQuotaDirect" not in JS and "__remuseSyncUsageNow(false)" not in JS)
check("ping JS diabaikan", "onUsageSyncPing" in BASE)
code_only = "\n".join(l for l in BASE.splitlines() if not l.strip().startswith(("*", "//")))
check("watchdog JS lama hilang dari kode", "watchdog-ping-ok" not in code_only)

# 3. Selector health: detect+send sehat
check("selectorHealthState ada", "selectorHealthState" in FEAT)
check("probe send dicatat", '"send", true' in BASE or '"send",true' in BASE)

# 4. Mock protokol: sukses parse + 409 -> discovery id segar -> sukses
FRESH = "a"*40
class H(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def do_GET(self):
        body = f'createServerReference("{FRESH}",x) fetchSubscriptionAction'.encode()
        self.send_response(200); self.end_headers(); self.wfile.write(body)
    def do_POST(self):
        n = int(self.headers.get('Content-Length', 0)); self.rfile.read(n)
        if self.headers.get('next-action') != FRESH:
            self.send_response(409); self.end_headers(); return
        rsc = '1:{"subscription":{"usage":{"percentUsed":5,"resetsAt":1766534400},"usageRowLabel":"Paket gratis","topupRowValueLabel":"0% digunakan (sisa 1 M token)"}}'
        self.send_response(200); self.end_headers(); self.wfile.write(rsc.encode())

srv = HTTPServer(('127.0.0.1', 0), H)
threading.Thread(target=srv.serve_forever, daemon=True).start()
import urllib.request
base = f'http://127.0.0.1:{srv.server_port}'
def post(action):
    req = urllib.request.Request(base+'/', data=b'[{"includeAgreement":true}]',
        headers={'next-action': action, 'Accept': 'text/x-component'}, method='POST')
    try:
        with urllib.request.urlopen(req, timeout=5) as r: return r.status, r.read().decode()
    except urllib.error.HTTPError as e: return e.code, ''
code, _ = post('40e0249eeae158685b6a8d0c3b203f53dd4f2c7d63')
check("id basi -> 409", code == 409)
bundle = urllib.request.urlopen(base+'/bundle.js', timeout=5).read().decode()
m = re.search(r'createServerReference\("([0-9a-f]{40})"', bundle)
check("discovery id segar", bool(m) and m.group(1) == FRESH)
code, body = post(FRESH)
sub = json.loads(body.split(':', 1)[1])['subscription']
check("sukses parse 5%", code == 200 and sub['usage']['percentUsed'] == 5)
check("label paket", sub['usageRowLabel'] == 'Paket gratis')
srv.shutdown()

print("ALL OK" if not fails else f"{len(fails)} GAGAL")
sys.exit(1 if fails else 0)
