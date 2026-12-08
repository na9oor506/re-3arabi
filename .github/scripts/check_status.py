#!/usr/bin/env python3
import os
import re
import json
import ssl
import socket
import time
import urllib.request
import urllib.error
from datetime import datetime, timezone
from concurrent.futures import ThreadPoolExecutor, as_completed

REPO_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

def get_disabled_folders():
    sg = os.path.join(REPO_DIR, "settings.gradle.kts")
    if not os.path.exists(sg):
        return set()
    txt = open(sg, encoding="utf-8", errors="ignore").read()
    m = re.search(r"val\s+disabled\s*=\s*listOf[^(]*\((.*?)\)", txt, re.S)
    if not m:
        return set()
    return set(re.findall(r'"([^"]+)"', m.group(1)))

def extract_plugins():
    disabled_folders = get_disabled_folders()
    plugins = []
    for entry in sorted(os.listdir(REPO_DIR)):
        pdir = os.path.join(REPO_DIR, entry)
        bfile = os.path.join(pdir, "build.gradle.kts")
        if not os.path.isdir(pdir) or not os.path.exists(bfile):
            continue
        btxt = open(bfile, encoding="utf-8", errors="ignore").read()
        m_status = re.search(r"status\s*=\s*(\d+)", btxt)
        m_ver = re.search(r"version\s*=\s*(\d+)", btxt)
        status = int(m_status.group(1)) if m_status else 1
        version = int(m_ver.group(1)) if m_ver else 1
        types = re.findall(r'"([A-Za-z]+)"', btxt.split("tvTypes")[-1].split(")")[0]) if "tvTypes" in btxt else []

        pname = entry
        murl = ""
        for root, _, files in os.walk(pdir):
            for fn in files:
                if not fn.endswith(".kt"):
                    continue
                txt = open(os.path.join(root, fn), encoding="utf-8", errors="ignore").read()
                if "MainAPI" not in txt:
                    continue
                mn = re.search(r'override\s+var\s+name\s*=\s*"([^"]+)"', txt)
                mu = re.search(r'override\s+var\s+mainUrl\s*=\s*"([^"]+)"', txt)
                if not mu:
                    mu = re.search(r'private\s+val\s+defaultUrl\s*=\s*"([^"]+)"', txt)
                if mn:
                    pname = mn.group(1)
                if mu:
                    murl = mu.group(1)
                if mu:
                    break
        plugins.append({
            "folder": entry,
            "name": pname,
            "version": version,
            "status": status,
            "excluded": entry in disabled_folders,
            "types": types,
            "url": murl,
        })
    return plugins

def doh_resolve(host):
    try:
        req = urllib.request.Request(
            f"https://cloudflare-dns.com/dns-query?name={host}&type=A",
            headers={"Accept": "application/dns-json", "User-Agent": UA}
        )
        with urllib.request.urlopen(req, timeout=5) as r:
            d = json.loads(r.read().decode())
            return [a["data"] for a in d.get("Answer", []) if a.get("type") == 1]
    except Exception:
        return []

def probe_plugin(p):
    if p["folder"].lower() in ("cinemana", "cee", "vodu"):
        return {**p, "badge": "🟣 خارج النطاق (العراق)", "state": "REGION", "ms": 0, "note": "مخصص لشبكات داخل العراق فقط (مستبعد من التطبيق)"}
    if p["status"] == 0 or p.get("excluded"):
        return {**p, "badge": "⚪ مستبعد", "state": "DISABLED", "ms": 0, "note": "موجود في المستودع ومستبعد من البناء في التطبيق"}
    url = p["url"]
    if not url or not url.startswith("http"):
        return {**p, "badge": "🟡 ديناميكي", "state": "DYNAMIC", "ms": 0, "note": "يُجلب الرابط وقت التشغيل"}
    host = url.split("://", 1)[1].split("/", 1)[0].split(":", 1)[0]
    t0 = time.perf_counter()
    dns_ok = True
    try:
        socket.gethostbyname(host)
    except Exception:
        dns_ok = False

    if not dns_ok:
        ips = doh_resolve(host)
        if not ips:
            return {**p, "badge": "🔴 منتهي", "state": "DEAD", "ms": int((time.perf_counter()-t0)*1000), "note": "فشل DNS المحلي وDoH"}
        try:
            ctx = ssl.create_default_context()
            s = ctx.wrap_socket(socket.create_connection((ips[0], 443), timeout=5), server_hostname=host)
            s.sendall(f"HEAD / HTTP/1.1\r\nHost: {host}\r\nUser-Agent: {UA}\r\nConnection: close\r\n\r\n".encode())
            resp = s.recv(512).decode("utf-8", "ignore")
            s.close()
            ms = int((time.perf_counter()-t0)*1000)
            first = resp.splitlines()[0] if resp else ""
            if "403" in first:
                return {**p, "badge": "🟡 DoH + CF", "state": "BYPASS", "ms": ms, "note": f"محجوب DNS + Cloudflare ({first})"}
            return {**p, "badge": "🟡 يحتاج DoH", "state": "BYPASS", "ms": ms, "note": f"DNS محجوب، يعمل عبر DoH ({first})"}
        except Exception as e:
            ms = int((time.perf_counter()-t0)*1000)
            return {**p, "badge": "🟡 DoH + DPI", "state": "BYPASS", "ms": ms, "note": f"حجب مزدوج DNS+DPI ({str(e)[:40]})"}

    try:
        req = urllib.request.Request(url, headers={"User-Agent": UA})
        with urllib.request.urlopen(req, timeout=8) as r:
            ms = int((time.perf_counter()-t0)*1000)
            body = r.read(2048).decode("utf-8", "ignore")
            final_url = r.geturl()
            if "suspendedpage" in final_url:
                return {**p, "badge": "🔴 موقوف", "state": "DEAD", "ms": ms, "note": "الموقع موقوف من الاستضافة"}
            if "Just a moment" in body or "cf-browser-verification" in body:
                return {**p, "badge": "🟡 Cloudflare", "state": "BYPASS", "ms": ms, "note": "تحدي Cloudflare"}
            note = f"HTTP {r.status}"
            if final_url.rstrip("/") != url.rstrip("/"):
                note += f" -> {final_url.split('/')[2]}"
            return {**p, "badge": "🟢 يعمل", "state": "OK", "ms": ms, "note": note}
    except urllib.error.HTTPError as e:
        ms = int((time.perf_counter()-t0)*1000)
        if e.code == 403:
            return {**p, "badge": "🟡 Cloudflare", "state": "BYPASS", "ms": ms, "note": "HTTP 403 (Cloudflare)"}
        if e.code == 404 and ("/api" in url or p["folder"].lower() == "animerift"):
            return {**p, "badge": "🟢 API نشط", "state": "OK", "ms": ms, "note": "نقطة API نشطة (تستجيب عبر مساراتها الداخلية)"}
        return {**p, "badge": "🔴 خطأ HTTP", "state": "ERROR", "ms": ms, "note": f"HTTP {e.code}"}
    except Exception as e:
        ms = int((time.perf_counter()-t0)*1000)
        return {**p, "badge": "🟡 يحتاج DPI", "state": "BYPASS", "ms": ms, "note": f"حجب DPI/مهلة ({str(e)[:40]})"}

def load_verified_status():
    vpath = os.path.join(os.path.dirname(__file__), "verified_status.json")
    if not os.path.exists(vpath):
        return {}
    try:
        with open(vpath, encoding="utf-8") as f:
            data = json.load(f)
            return data if isinstance(data, dict) else {}
    except Exception:
        return {}

def main():
    plugins = extract_plugins()
    verified = load_verified_status()
    results = []
    with ThreadPoolExecutor(max_workers=14) as ex:
        futs = [ex.submit(probe_plugin, p) for p in plugins]
        for fut in as_completed(futs):
            res = fut.result()
            v = verified.get(res["folder"])
            if isinstance(v, dict):
                if v.get("state") and res["state"] in ("OK", "BYPASS"):
                    res["state"] = v["state"]
                    if v.get("badge"):
                        res["badge"] = v["badge"]
                if v.get("note"):
                    res["note"] = v["note"]
                if v.get("updated"):
                    res["note"] = f"{res['note']} (تحديث: {v['updated']})"
            results.append(res)

    order = {"OK": 0, "BYPASS": 1, "DYNAMIC": 2, "REGION": 3, "ERROR": 4, "DEAD": 5, "DISABLED": 6}
    results.sort(key=lambda x: (order.get(x["state"], 9), x["name"].lower()))

    counts = {k: sum(1 for r in results if r["state"] == k) for k in order}
    now = datetime.now(timezone.utc).strftime("%Y-%m-%d %H:%M UTC")

    lines = [
        "# 📊 لوحة حالة الإضافات والمواقع (`na9oor506/re-3arabi`)",
        "",
        f"**آخر فحص:** `{now}` • **إجمالي الإضافات:** `{len(results)}`",
        "",
        f"- 🟢 **يعمل مباشرة:** {counts['OK']}",
        f"- 🟡 **يعمل بتخطي الحجب (DoH / SmartDPI / Cloudflare):** {counts['BYPASS'] + counts['DYNAMIC']}",
        f"- 🟣 **خارج النطاق (شبكات العراق فقط):** {counts['REGION']}",
        f"- 🔴 **به خطأ أو منتهي:** {counts['ERROR'] + counts['DEAD']}",
        f"- ⚪ **معطّل (`status = 0`):** {counts['DISABLED']}",
        "",
        "| الإضافة | الحالة | النوع | الإصدار | النطاق الحالي | الزمن | الملاحظات |",
        "|---|---|---|---|---|---|---|",
    ]
    for r in results:
        types_str = ", ".join(r["types"]) if r["types"] else "-"
        url_str = f"`{r['url']}`" if r["url"] else "-"
        ms_str = f"{r['ms']}ms" if r["ms"] else "-"
        lines.append(f"| **{r['name']}** (`{r['folder']}`) | {r['badge']} | {types_str} | v{r['version']} | {url_str} | {ms_str} | {r['note']} |")

    out_path = os.path.join(REPO_DIR, "STATUS.md")
    with open(out_path, "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")
    print(f"Wrote {out_path} ({len(results)} plugins)")

if __name__ == "__main__":
    main()
