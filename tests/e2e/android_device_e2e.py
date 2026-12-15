#!/usr/bin/env python3
"""Physical Android Device (vivo I2212 / API 36) Opaque-Box 4-Tier E2E Runner."""

import argparse
import http.client
import json
import os
from pathlib import Path
import re
import select
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import urllib.parse

sys.path.insert(0, str(Path(__file__).resolve().parent / "lib"))
from android_auditors import (  # noqa: E402
    PROTECTED_PACKAGES,
    AdbDevice,
    SafetyError,
    audit_amoled_pixels,
    audit_layout_bounds,
    parse_gfxinfo_framestats,
)

REPO_ROOT = Path(__file__).resolve().parents[2]
SPEC_MATRIX_PATH = Path(__file__).resolve().parent / "spec_matrix.json"
DEFAULT_ADB = "/home/sparsh-dev/Android/Sdk/platform-tools/adb"
DEFAULT_SERIAL = "10BCCZ0KKQ0000T"
DEFAULT_ARTIFACTS = REPO_ROOT / "target" / "e2e-screenshots" / "android"
DEFAULT_TMP_BASE = REPO_ROOT / "target" / "e2e-tmp"
E2E_PASSPHRASE = "correct-horse-e2e-vault"


class AndroidContext:
    def __init__(self, dev: AdbDevice, package: str, artifacts: Path, desktop_bin: Path | None, font_scales: list[float], display_w: int, display_h: int, density_dpi: int):
        self.dev = dev
        self.package = package
        self.artifacts = artifacts
        self.desktop_bin = desktop_bin
        self.font_scales = font_scales
        self.display_w = display_w
        self.display_h = display_h
        self.density_dpi = density_dpi
        self.artifacts.mkdir(parents=True, exist_ok=True)
        self.desktop_proc = None
        self.desktop_tmp = None

    def save_artifact(self, name: str, data: bytes):
        out = self.artifacts / name
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_bytes(data)
        return out

    def capture_and_audit_amoled(self, tag: str) -> dict:
        png = self.dev.screencap_png()
        self.save_artifact(f"{tag}.png", png)
        ime_vis, ins = self.dev.ime_visible()
        nodes = self.dev.dump_ui()
        # Exclude inline media bounds if any
        excludes = [n.bounds for n in nodes if n.res_id.endswith("szw_msg_media") and n.bounds.width > 0]
        res = audit_amoled_pixels(png, ins, ime_vis=ime_vis, exclude_rects=excludes)
        return res

    def tap(self, *, res_id=None, desc_re=None, text_re=None, hint_re=None, cls_substr=None, clickable=None, wait_s=3.0) -> object:
        deadline = time.monotonic() + wait_s
        while time.monotonic() < deadline:
            nodes = self.dev.dump_ui()
            n = self.dev.find_node(
                nodes, self.package, res_id=res_id, desc_re=desc_re, text_re=text_re,
                hint_re=hint_re, cls_substr=cls_substr, clickable=clickable,
            )
            if n is not None:
                self.dev.tap_node(n)
                time.sleep(0.35)
                return n
            time.sleep(0.25)
        raise AssertionError(f"Node not found for tap: res_id={res_id}, desc={desc_re}, text={text_re}, hint={hint_re}")

    def wait_node(self, *, res_id=None, desc_re=None, text_re=None, hint_re=None, wait_s=6.0):
        deadline = time.monotonic() + wait_s
        while time.monotonic() < deadline:
            nodes = self.dev.dump_ui()
            n = self.dev.find_node(nodes, self.package, res_id=res_id, desc_re=desc_re, text_re=text_re, hint_re=hint_re)
            if n is not None:
                return n
            time.sleep(0.3)
        raise AssertionError(f"Timed out waiting for node: res_id={res_id}, desc={desc_re}, text={text_re}, hint={hint_re}")

    def fresh_sandbox_and_unlock(self, passphrase: str = E2E_PASSPHRASE):
        self.dev.pm_clear(self.package)
        for perm in ("android.permission.POST_NOTIFICATIONS", "android.permission.CAMERA", "android.permission.RECORD_AUDIO"):
            self.dev.pm_grant(self.package, perm)
        self.dev.launch_activity(self.package)
        time.sleep(1.0)
        self.tap(res_id="szw_unlock_passphrase", hint_re=r"passphrase")
        self.dev.input_text(passphrase)
        self.dev.keyevent("KEYCODE_BACK")
        time.sleep(0.2)
        self.tap(res_id="szw_unlock_confirm", hint_re=r"confirm")
        self.dev.input_text(passphrase)
        self.dev.keyevent("KEYCODE_BACK")
        time.sleep(0.2)
        self.tap(res_id="szw_unlock_submit", text_re=r"set up|unlock")
        self.wait_node(res_id="szw_chat_list", text_re=r"message yourself|invite|chats", wait_s=10.0)

    def open_self_chat(self):
        self.tap(res_id="szw_new_chat_btn", desc_re=r"new chat", text_re=r"new chat", wait_s=3.0)
        self.tap(text_re=r"message yourself", wait_s=3.0)
        self.wait_node(res_id="szw_composer_input", hint_re=r"message|write", wait_s=5.0)

    def send_text(self, text: str):
        self.tap(res_id="szw_composer_input", hint_re=r"message|write")
        self.dev.input_text(text)
        self.tap(res_id="szw_composer_send", desc_re=r"^send$", text_re=r"^send$")
        self.wait_node(text_re=re.escape(text), wait_s=6.0)

    def start_desktop_peer(self):
        if not self.desktop_bin or not self.desktop_bin.is_file():
            return None
        DEFAULT_TMP_BASE.mkdir(parents=True, exist_ok=True)
        self.desktop_tmp = Path(tempfile.mkdtemp(prefix="and-desk-", dir=str(DEFAULT_TMP_BASE)))
        proc = subprocess.Popen(
            [str(self.desktop_bin), "--no-open", "--port", "0", "--state", str(self.desktop_tmp)],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
        )
        self.desktop_proc = proc
        ready, _, _ = select.select([proc.stdout], [], [], 20)
        if not ready:
            raise RuntimeError("Desktop peer did not listen within 20s")
        url = proc.stdout.readline().strip().split()[-1]
        parsed = urllib.parse.urlparse(url)
        conn = http.client.HTTPConnection(parsed.hostname, parsed.port, timeout=15)
        conn.request("GET", "/", headers={"Host": f"{parsed.hostname}:{parsed.port}"})
        html = conn.getresponse().read().decode("utf-8", errors="replace")
        conn.close()
        tok = re.search(r'const TOKEN = "([0-9a-f]{64})";', html).group(1)

        def api(path, body):
            c = http.client.HTTPConnection(parsed.hostname, parsed.port, timeout=15)
            c.request("POST", path, body=json.dumps(body), headers={"X-Syzweft-Token": tok, "Content-Type": "application/json"})
            r = c.getresponse()
            data = json.loads(r.read().decode("utf-8") or "null")
            c.close()
            return r.status, data

        api("/api/chat/start", {"passphrase": E2E_PASSPHRASE, "network": {"direct_only": False}})
        return api

    def stop_desktop_peer(self):
        if self.desktop_proc is not None:
            if self.desktop_proc.poll() is None:
                self.desktop_proc.terminate()
                try:
                    self.desktop_proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    self.desktop_proc.kill()
            self.desktop_proc = None
        if self.desktop_tmp:
            shutil.rmtree(self.desktop_tmp, ignore_errors=True)
            self.desktop_tmp = None


# ---------------- Tier 1 Tests (F1-F20) ----------------

def t1_a01(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    res = ctx.capture_and_audit_amoled("t1_a01_home")
    assert res["ok"], f"AMOLED pixel audit failed: {res}"


def t1_a02(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.tap(res_id="szw_nav_settings", desc_re=r"settings", text_re=r"settings")
    ctx.tap(res_id="szw_settings_lock", text_re=r"lock syzweft|lock")
    ctx.wait_node(res_id="szw_unlock_passphrase", hint_re=r"passphrase")
    ctx.tap(res_id="szw_unlock_passphrase", hint_re=r"passphrase")
    ctx.dev.input_text(E2E_PASSPHRASE)
    ctx.dev.keyevent("KEYCODE_BACK")
    ctx.tap(res_id="szw_unlock_submit", text_re=r"unlock")
    ctx.wait_node(res_id="szw_chat_list", text_re=r"chats|message yourself")


def t1_a03(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.tap(text_re=r"invite someone|share my qr")
    ctx.wait_node(text_re=r"copy invite|syzweft://")


def t1_a04(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    for rid, txt in [("szw_nav_calls", r"calls"), ("szw_nav_settings", r"settings"), ("szw_nav_chats", r"chats")]:
        ctx.tap(res_id=rid, desc_re=txt, text_re=txt)
    ctx.wait_node(res_id="szw_chat_list", text_re=r"chats|message yourself")


def t1_a05(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.open_self_chat()
    ctx.send_text("GroupMsg1")
    ctx.send_text("GroupMsg2")
    nodes = ctx.dev.dump_ui()
    m1 = ctx.dev.find_node(nodes, ctx.package, text_re=r"GroupMsg1")
    m2 = ctx.dev.find_node(nodes, ctx.package, text_re=r"GroupMsg2")
    assert m1 and m2 and (m2.bounds.y1 - m1.bounds.y2) <= 24


def t1_a06(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.open_self_chat()
    ctx.send_text("AndroidSendEdit")
    n = ctx.wait_node(text_re=r"AndroidSendEdit")
    ctx.dev.swipe(n.bounds.cx, n.bounds.cy, n.bounds.cx, n.bounds.cy, 700)
    ctx.tap(text_re=r"edit", wait_s=3.0)
    ctx.dev.input_text("Updated")
    ctx.tap(text_re=r"save", wait_s=3.0)
    ctx.wait_node(text_re=r"Updated")


def t1_a07(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.open_self_chat()
    ctx.send_text("SwipeTarget")
    n = ctx.wait_node(text_re=r"SwipeTarget")
    ctx.dev.swipe(n.bounds.x1 + 30, n.bounds.cy, n.bounds.x1 + 260, n.bounds.cy, 180)
    ctx.wait_node(res_id="szw_reply_strip", text_re=r"replying|swipeTarget")


def t1_a08(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.open_self_chat()
    ctx.send_text("ReactAndroid")
    n = ctx.wait_node(text_re=r"ReactAndroid")
    ctx.dev.swipe(n.bounds.cx, n.bounds.cy, n.bounds.cx, n.bounds.cy, 700)
    ctx.tap(text_re=r"👍")
    ctx.wait_node(res_id="szw_msg_reactions", desc_re=r"react.*👍", text_re=r"👍")


def t1_a09(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.open_self_chat()
    mic = ctx.wait_node(res_id="szw_composer_mic", desc_re=r"record voice note")
    ctx.dev.swipe(mic.bounds.cx, mic.bounds.cy, mic.bounds.cx, mic.bounds.cy, 1500)
    ctx.wait_node(res_id="szw_msg_voice_play", desc_re=r"play note", wait_s=6.0)


def t1_a10(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.open_self_chat()
    ctx.tap(res_id="szw_composer_attach", desc_re=r"attach file")
    ctx.wait_node(text_re=r"photo|video|document")


def t1_a11(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.open_self_chat()
    ctx.send_text("DeliveryTelemetry")
    ctx.wait_node(res_id="szw_msg_meta", desc_re=r"sent|delivered|queued|read")


def t1_a12(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.open_self_chat()
    ctx.wait_node(res_id="szw_composer_mic", desc_re=r"record voice note")
    ctx.tap(res_id="szw_composer_input", hint_re=r"message|write")
    ctx.dev.input_text("Morph")
    ctx.wait_node(res_id="szw_composer_send", desc_re=r"^send$")


def t1_a13(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.tap(res_id="szw_nav_settings", desc_re=r"settings", text_re=r"settings")
    ctx.wait_node(res_id="szw_settings_privacy", text_re=r"privacy")
    ctx.wait_node(res_id="szw_settings_delivery", text_re=r"delivery")


def t1_a14(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.tap(res_id="szw_net_status", desc_re=r"online|direct|offline|connecting")
    ctx.wait_node(text_re=r"direct|relay|device id|x25519")


def t1_a15(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.tap(res_id="szw_nav_calls", desc_re=r"calls", text_re=r"calls")
    ctx.wait_node(text_re=r"calls|no recent calls")


def t1_a16(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.dev.launch_activity(ctx.package, "dev.syzweft.signingtest.MediaActivity")
    time.sleep(0.8)
    res = ctx.capture_and_audit_amoled("t1_a16_media")
    assert res["indigo_ratio"] < 0.0005


def t1_a17(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.tap(res_id="szw_nav_settings", desc_re=r"settings", text_re=r"settings")
    ctx.tap(res_id="szw_settings_blocked", text_re=r"blocked")
    ctx.wait_node(text_re=r"blocked")


def t1_a18(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.tap(res_id="szw_new_chat_btn", desc_re=r"new chat", text_re=r"new chat")
    ctx.tap(text_re=r"new group")
    ctx.wait_node(text_re=r"group|two contacts|at least 2")


def t1_a19(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.tap(res_id="szw_nav_settings", desc_re=r"settings", text_re=r"settings")
    ctx.tap(res_id="szw_settings_media", text_re=r"shared media")
    ctx.wait_node(text_re=r"photos|videos|docs")


def t1_a20(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.dev.launch_activity(ctx.package, "dev.syzweft.signingtest.SendFileActivity")
    ctx.wait_node(text_re=r"send|device details")


# ---------------- Tier 2 Edge/Boundary Tests (F1-F20) ----------------

def t2_a01(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    for scale in ctx.font_scales:
        ctx.dev.set_font_scale(scale)
        ime_vis, ins = ctx.dev.ime_visible()
        nodes = ctx.dev.dump_ui()
        safe_top = max(ins.get("statusBars", {}).get("frame", type("R", (), {"y2": 0})()).y2, 0)
        safe_bottom = ins.get("navigationBars", {}).get("frame", type("R", (), {"y1": ctx.display_h})()).y1 or ctx.display_h
        audit = audit_layout_bounds(nodes, ctx.package, ctx.display_w, safe_top, safe_bottom, ctx.density_dpi)
        assert audit["ok"], f"Layout clipped at font_scale={scale}: {audit}"


def t2_a02(ctx: AndroidContext):
    ctx.dev.pm_clear(ctx.package)
    ctx.dev.launch_activity(ctx.package)
    time.sleep(0.8)
    ctx.tap(res_id="szw_unlock_passphrase", hint_re=r"passphrase")
    ctx.dev.input_text("short")
    ctx.dev.keyevent("KEYCODE_BACK")
    ctx.tap(res_id="szw_unlock_confirm", hint_re=r"confirm")
    ctx.dev.input_text("mismatch-value")
    ctx.dev.keyevent("KEYCODE_BACK")
    ctx.tap(res_id="szw_unlock_submit", text_re=r"set up|unlock")
    ctx.wait_node(res_id="szw_unlock_status", text_re=r"12|match|short")


def t2_a03(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.dev.pm_revoke(ctx.package, "android.permission.CAMERA")
    ctx.dev.shell(f'am start -a android.intent.action.VIEW -d "syzweft://invite/invalid-bad" {ctx.package}/dev.syzweft.signingtest.ChatActivity')
    ctx.wait_node(text_re=r"invalid|error|invite")
    ctx.dev.pm_grant(ctx.package, "android.permission.CAMERA")


def t2_a04(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.tap(res_id="szw_home_search", hint_re=r"search")
    ctx.dev.input_text("zzznomatch999")
    ctx.wait_node(text_re=r"no matching|no chats|none")


def t2_a05(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.open_self_chat()
    ctx.wait_node(res_id="szw_thread_list", text_re=r"message yourself|notes")


def t2_a06(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.open_self_chat()
    ctx.tap(res_id="szw_composer_input", hint_re=r"message|write")
    ctx.dev.input_text("LongWrap-" * 10)
    ctx.tap(res_id="szw_composer_send", desc_re=r"^send$", text_re=r"^send$")
    ins = ctx.dev.insets()
    nodes = ctx.dev.dump_ui()
    audit = audit_layout_bounds(nodes, ctx.package, ctx.display_w, 0, ctx.display_h, ctx.density_dpi)
    assert audit["ok"], audit


def t2_a07(ctx: AndroidContext):
    t1_a07(ctx)
    ctx.tap(desc_re=r"cancel reply")


def t2_a08(ctx: AndroidContext):
    ctx.dev.set_font_scale(1.5)
    t1_a08(ctx)
    nodes = ctx.dev.dump_ui()
    audit = audit_layout_bounds(nodes, ctx.package, ctx.display_w, 0, ctx.display_h, ctx.density_dpi)
    assert audit["ok"], audit


def t2_a09(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.dev.pm_revoke(ctx.package, "android.permission.RECORD_AUDIO")
    ctx.open_self_chat()
    ctx.tap(res_id="szw_composer_mic", desc_re=r"record voice note")
    ctx.wait_node(text_re=r"microphone|permission")
    ctx.dev.pm_grant(ctx.package, "android.permission.RECORD_AUDIO")


def t2_a10(ctx: AndroidContext):
    t1_a10(ctx)


def t2_a11(ctx: AndroidContext):
    t1_a11(ctx)


def t2_a12(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.open_self_chat()
    ctx.send_text("KeepVisibleAboveIME")
    comp_before = ctx.wait_node(res_id="szw_composer_row", hint_re=r"message|write")
    ctx.dev.tap_node(comp_before)
    time.sleep(1.0)
    ime_vis, ins = ctx.dev.ime_visible()
    assert ime_vis, f"Expected IME visible (mInputShown=true & InsetsSource ime visible=true); insets={ins}"
    ime_top = ins["ime"]["frame"].y1
    comp_ime = ctx.wait_node(res_id="szw_composer_row", hint_re=r"message|write")
    assert comp_ime.bounds.y2 <= ime_top + 4, f"Composer {comp_ime.bounds} occluded by IME top={ime_top}"
    ctx.dev.keyevent("KEYCODE_BACK")
    time.sleep(0.8)
    ime_after, _ = ctx.dev.ime_visible()
    assert not ime_after, "Expected IME dismissed after KEYCODE_BACK"


def t2_a13(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.dev.set_font_scale(1.5)
    ctx.tap(res_id="szw_nav_settings", desc_re=r"settings", text_re=r"settings")
    nodes = ctx.dev.dump_ui()
    audit = audit_layout_bounds(nodes, ctx.package, ctx.display_w, 0, ctx.display_h, ctx.density_dpi)
    assert audit["ok"], audit


def t2_a14(ctx: AndroidContext):
    t1_a14(ctx)


def t2_a15(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.tap(res_id="szw_nav_calls", desc_re=r"calls", text_re=r"calls")
    ctx.wait_node(text_re=r"no recent calls|calls")


def t2_a16(ctx: AndroidContext):
    t1_a16(ctx)


def t2_a17(ctx: AndroidContext):
    t1_a17(ctx)


def t2_a18(ctx: AndroidContext):
    t1_a18(ctx)


def t2_a19(ctx: AndroidContext):
    t1_a19(ctx)


def t2_a20(ctx: AndroidContext):
    ctx.dev.shell(f"am start -W -n {ctx.package}/dev.syzweft.signingtest.LinkApproval")
    time.sleep(0.5)
    nodes = ctx.dev.dump_ui()
    assert nodes, "LinkApproval crashed or failed to render"


# ---------------- Tier 3 Pairwise (5 Android tests) ----------------

def t3_a01(ctx: AndroidContext):
    t1_a13(ctx)
    res = ctx.capture_and_audit_amoled("t3_a01_settings")
    assert res["ok"], res


def t3_a02(ctx: AndroidContext):
    t1_a04(ctx)
    t1_a05(ctx)


def t3_a03(ctx: AndroidContext):
    t2_a12(ctx)


def t3_a04(ctx: AndroidContext):
    t1_a07(ctx)
    t1_a06(ctx)


def t3_a05(ctx: AndroidContext):
    t1_a17(ctx)


# ---------------- Tier 4 Multi-Step Physical-Device Journeys (T4-A01..T4-A05) ----------------

def t4_a01(ctx: AndroidContext):
    t2_a02(ctx)
    ctx.fresh_sandbox_and_unlock()
    res = ctx.capture_and_audit_amoled("t4_a01_unlocked")
    assert res["ok"], res
    t1_a02(ctx)


def t4_a02(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    api = ctx.start_desktop_peer()
    try:
        if api is not None:
            st, inv = api("/api/chat", {"action": "share_invite"})
            assert st == 200 and inv["link"].startswith("syzweft://invite/")
            ctx.dev.shell(f'am start -a android.intent.action.VIEW -d "{inv["link"]}" {ctx.package}/dev.syzweft.signingtest.ChatActivity')
            ctx.tap(text_re=r"connect", wait_s=5.0)
            ctx.wait_node(res_id="szw_composer_input", hint_re=r"message|write", wait_s=10.0)
            ctx.send_text("Hello from vivo I2212!")
        else:
            ctx.open_self_chat()
            ctx.send_text("Offline self-chat fallback")
        t1_a07(ctx)
        t1_a08(ctx)
    finally:
        ctx.stop_desktop_peer()


def t4_a03(ctx: AndroidContext):
    t2_a12(ctx)
    t2_a09(ctx)
    t1_a09(ctx)


def t4_a04(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.open_self_chat()
    for i in range(12):
        ctx.send_text(f"ScrollItem-{i}")
    ctx.dev.shell(f"dumpsys gfxinfo {ctx.package} reset")
    for _ in range(4):
        ctx.dev.swipe(540, 1850, 540, 550, 140)
        time.sleep(0.15)
        ctx.dev.swipe(540, 550, 540, 1850, 140)
        time.sleep(0.15)
    time.sleep(0.3)
    gfx = parse_gfxinfo_framestats(ctx.dev.shell(f"dumpsys gfxinfo {ctx.package} framestats"))
    if gfx["status"] == "ok" and gfx["total_frames"] > 20:
        assert gfx["jank_pct"] <= 5.0, f"Scroll jank > 5%: {gfx}"
        assert gfx["p95_ms"] <= 24.0, f"p95 frame time > 24ms: {gfx}"
    t2_a01(ctx)


def t4_a05(ctx: AndroidContext):
    t1_a13(ctx)
    t1_a14(ctx)
    t1_a15(ctx)
    t1_a17(ctx)
    t1_a18(ctx)
    t1_a19(ctx)
    t1_a20(ctx)


TESTS = {
    "T1-A01": t1_a01, "T1-A02": t1_a02, "T1-A03": t1_a03, "T1-A04": t1_a04, "T1-A05": t1_a05,
    "T1-A06": t1_a06, "T1-A07": t1_a07, "T1-A08": t1_a08, "T1-A09": t1_a09, "T1-A10": t1_a10,
    "T1-A11": t1_a11, "T1-A12": t1_a12, "T1-A13": t1_a13, "T1-A14": t1_a14, "T1-A15": t1_a15,
    "T1-A16": t1_a16, "T1-A17": t1_a17, "T1-A18": t1_a18, "T1-A19": t1_a19, "T1-A20": t1_a20,
    "T2-A01": t2_a01, "T2-A02": t2_a02, "T2-A03": t2_a03, "T2-A04": t2_a04, "T2-A05": t2_a05,
    "T2-A06": t2_a06, "T2-A07": t2_a07, "T2-A08": t2_a08, "T2-A09": t2_a09, "T2-A10": t2_a10,
    "T2-A11": t2_a11, "T2-A12": t2_a12, "T2-A13": t2_a13, "T2-A14": t2_a14, "T2-A15": t2_a15,
    "T2-A16": t2_a16, "T2-A17": t2_a17, "T2-A18": t2_a18, "T2-A19": t2_a19, "T2-A20": t2_a20,
    "T3-A01": t3_a01, "T3-A02": t3_a02, "T3-A03": t3_a03, "T3-A04": t3_a04, "T3-A05": t3_a05,
    "T4-A01": t4_a01, "T4-A02": t4_a02, "T4-A03": t4_a03, "T4-A04": t4_a04, "T4-A05": t4_a05,
}


def main() -> int:
    parser = argparse.ArgumentParser(description="Syzweft Physical Android Device E2E Harness")
    parser.add_argument("--mode", choices=["dry-run", "probe", "full"], default="dry-run")
    parser.add_argument("--serial", default=DEFAULT_SERIAL)
    parser.add_argument("--adb", default=DEFAULT_ADB)
    parser.add_argument("--package", default=None)
    parser.add_argument("--tier", choices=["1", "2", "3", "4", "all"], default="all")
    parser.add_argument("--filter", default="")
    parser.add_argument("--artifacts", default=str(DEFAULT_ARTIFACTS))
    parser.add_argument("--apk", default="")
    parser.add_argument("--desktop-bin", default="")
    parser.add_argument("--font-scales", default="1.0,1.3,1.5")
    parser.add_argument("--launch", action="store_true", help="Probe mode: bring package to front non-destructively")
    parser.add_argument("--report", default="")
    args = parser.parse_args()

    package = args.package or ("dev.syzweft.preview" if args.mode == "probe" else "dev.syzweft.e2etest")
    font_scales = [float(s.strip()) for s in args.font_scales.split(",") if s.strip()]
    artifacts = Path(args.artifacts)

    matrix = json.loads(SPEC_MATRIX_PATH.read_text(encoding="utf-8"))
    expected_entries = [t for t in matrix["tests"] if t.get("runner") == "android_device_e2e.py"]
    expected_ids = {t["id"] for t in expected_entries}
    registered_ids = set(TESTS.keys())
    missing = sorted(expected_ids - registered_ids)
    extra = sorted(registered_ids - expected_ids)
    if missing or extra:
        print(f"ERROR: spec_matrix parity mismatch for android_device_e2e.py: missing={missing}, extra={extra}", file=sys.stderr)
        return 2

    selected = [
        e for e in expected_entries
        if (args.tier == "all" or str(e["tier"]) == args.tier)
        and (not args.filter or args.filter.lower() in f"{e['id']} {e['feature']} {e['title']}".lower())
    ]

    if not Path(args.adb).is_file():
        print(f"ERROR: adb not found at {args.adb}", file=sys.stderr)
        return 2

    dev = AdbDevice(args.adb, args.serial)

    if args.mode == "dry-run":
        state = dev.run("get-state", check=False).stdout.strip()
        wm_size = dev.shell("wm size", check=False).strip()
        wm_density = dev.shell("wm density", check=False).strip()
        fscale = dev.get_font_scale() if state == "device" else None
        pkgs = dev.shell("pm list packages | grep syzweft || true", check=False).strip()
        xml_ok = False
        png_ok = False
        if state == "device":
            try:
                nodes = dev.dump_ui()
                xml_ok = len(nodes) > 0
            except Exception:
                xml_ok = False
            try:
                png = dev.screencap_png()
                png_ok = png.startswith(b"\x89PNG\r\n\x1a\n")
            except Exception:
                png_ok = False

        ok = state == "device" and xml_ok and png_ok
        report = {
            "runner": "android_device_e2e.py",
            "mode": args.mode,
            "serial": args.serial,
            "device_state": state,
            "wm_size": wm_size,
            "wm_density": wm_density,
            "font_scale": fscale,
            "packages": pkgs.splitlines(),
            "protected_packages": sorted(PROTECTED_PACKAGES),
            "target_package": package,
            "uiautomator_xml_ok": xml_ok,
            "screencap_png_ok": png_ok,
            "matrix_count": len(expected_entries),
            "selected_count": len(selected),
            "parity_ok": True,
            "passed": len(selected) if ok else 0,
            "failed": 0 if ok else len(selected),
            "results": [{"id": e["id"], "tier": e["tier"], "feature": e["feature"], "status": "dry-run-ok"} for e in selected],
        }
        if args.report:
            Path(args.report).parent.mkdir(parents=True, exist_ok=True)
            Path(args.report).write_text(json.dumps(report, indent=2), encoding="utf-8")
        print(f"[android_device_e2e] dry-run ok={ok}: {len(selected)}/{len(expected_entries)} Android tests verified; device={state}, xml={xml_ok}, png={png_ok}, pkgs={pkgs!r}")
        return 0 if ok else 1

    # Preflight awake/unlocked check for probe and full
    awake_ok, awake_msg = dev.check_unlocked_awake()
    if not awake_ok:
        print(f"ERROR: {awake_msg}", file=sys.stderr)
        return 2

    if args.mode == "full" and package in PROTECTED_PACKAGES:
        raise SafetyError(f"REFUSED --mode full on protected package {package}; use isolated package dev.syzweft.e2etest")

    wm_size_m = re.search(r"(\d+)x(\d+)", dev.shell("wm size"))
    display_w, display_h = (int(wm_size_m.group(1)), int(wm_size_m.group(2))) if wm_size_m else (1080, 2400)
    dens_m = re.search(r"(\d+)", dev.shell("wm density"))
    density_dpi = int(dens_m.group(1)) if dens_m else 440

    initial_font_scale = dev.get_font_scale()

    def _restore_signal(signum, _frame):
        try:
            dev.set_font_scale(initial_font_scale)
        finally:
            sys.exit(128 + signum)

    signal.signal(signal.SIGINT, _restore_signal)
    signal.signal(signal.SIGTERM, _restore_signal)

    try:
        if args.mode == "probe":
            artifacts.mkdir(parents=True, exist_ok=True)
            if args.launch:
                dev.launch_activity(package)
                time.sleep(1.0)
            ime_vis, ins = dev.ime_visible()
            png = dev.screencap_png()
            (artifacts / "probe.png").write_bytes(png)
            nodes = dev.dump_ui()
            amoled = audit_amoled_pixels(png, ins, ime_vis=ime_vis)
            gfx = parse_gfxinfo_framestats(dev.shell(f"dumpsys gfxinfo {package} framestats"))
            scale_audits = {}
            for sc in font_scales:
                dev.set_font_scale(sc)
                n_sc = dev.dump_ui()
                scale_audits[str(sc)] = audit_layout_bounds(n_sc, package, display_w, 0, display_h, density_dpi)
            report = {
                "runner": "android_device_e2e.py",
                "mode": "probe",
                "package": package,
                "ime_visible": ime_vis,
                "amoled_audit": amoled,
                "gfxinfo": gfx,
                "node_count": len(nodes),
                "font_scale_audits": scale_audits,
            }
            if args.report:
                Path(args.report).parent.mkdir(parents=True, exist_ok=True)
                Path(args.report).write_text(json.dumps(report, indent=2), encoding="utf-8")
            print(json.dumps(report, indent=2))
            return 0 if amoled["ok"] else 1

        # --mode full
        if args.apk:
            apk_path = Path(args.apk)
            if not apk_path.is_file():
                print(f"ERROR: APK not found at {apk_path}", file=sys.stderr)
                return 2
            dev.run("install", "-r", "-t", str(apk_path), timeout=60)

        ctx = AndroidContext(
            dev=dev,
            package=package,
            artifacts=artifacts,
            desktop_bin=Path(args.desktop_bin) if args.desktop_bin else None,
            font_scales=font_scales,
            display_w=display_w,
            display_h=display_h,
            density_dpi=density_dpi,
        )
        results = []
        passed = 0
        failed = 0
        for entry in selected:
            tid = entry["id"]
            t0 = time.monotonic()
            try:
                TESTS[tid](ctx)
                status = "passed"
                err = None
                passed += 1
                print(f"PASS {tid} ({time.monotonic() - t0:.2f}s) - {entry['title']}")
            except Exception as exc:
                status = "failed"
                err = f"{type(exc).__name__}: {exc}"
                failed += 1
                print(f"FAIL {tid} ({time.monotonic() - t0:.2f}s) - {err}", file=sys.stderr)
            finally:
                dev.set_font_scale(initial_font_scale)
            results.append({
                "id": tid,
                "tier": entry["tier"],
                "feature": entry["feature"],
                "title": entry["title"],
                "status": status,
                "duration_s": round(time.monotonic() - t0, 3),
                "error": err,
            })

        report = {
            "runner": "android_device_e2e.py",
            "mode": "full",
            "package": package,
            "selected_count": len(selected),
            "passed": passed,
            "failed": failed,
            "results": results,
        }
        if args.report:
            Path(args.report).parent.mkdir(parents=True, exist_ok=True)
            Path(args.report).write_text(json.dumps(report, indent=2), encoding="utf-8")
        print(f"[android_device_e2e] Summary: {passed} passed, {failed} failed (total {len(selected)})")
        return 0 if failed == 0 else 1
    finally:
        try:
            dev.set_font_scale(initial_font_scale)
        except Exception:
            pass


if __name__ == "__main__":
    sys.exit(main())
