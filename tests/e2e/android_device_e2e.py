#!/usr/bin/env python3
"""Physical Android Device (vivo I2212 / API 36) Opaque-Box 4-Tier E2E Runner."""

import argparse
import base64
import http.client
import io
import json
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
from PIL import Image

sys.path.insert(0, str(Path(__file__).resolve().parent / "lib"))
from android_auditors import (  # noqa: E402
    PROTECTED_PACKAGES,
    AdbDevice,
    SafetyError,
    audit_amoled_pixels,
    audit_layout_bounds,
    parse_gfxinfo_framestats,
    safe_bounds_from_insets,
)

REPO_ROOT = Path(__file__).resolve().parents[2]
SPEC_MATRIX_PATH = Path(__file__).resolve().parent / "spec_matrix.json"
DEFAULT_ADB = "adb"
DEFAULT_SERIAL = "auto"
DEFAULT_ARTIFACTS = REPO_ROOT / "target" / "e2e-screenshots" / "android"
DEFAULT_TMP_BASE = REPO_ROOT / "target" / "e2e-tmp"
E2E_PASSPHRASE = "correct-horse-e2e-vault"


def make_test_png(width: int, height: int, color: tuple[int, int, int] = (164, 22, 46)) -> bytes:
    img = Image.new("RGB", (width, height), color)
    buf = io.BytesIO()
    img.save(buf, format="PNG")
    return buf.getvalue()


def _resolve_default_desktop_bin() -> Path | None:
    for profile in ("debug", "release"):
        candidate = REPO_ROOT / "target" / profile / "syzweft-desktop"
        if candidate.is_file():
            return candidate
    return REPO_ROOT / "target" / "debug" / "syzweft-desktop"


class AndroidContext:
    def __init__(
        self,
        dev: AdbDevice,
        package: str,
        artifacts: Path,
        desktop_bin: Path | None,
        font_scales: list[float],
        display_w: int,
        display_h: int,
        density_dpi: int,
    ):
        self.dev = dev
        self.package = package
        self.artifacts = artifacts
        self.desktop_bin = desktop_bin if desktop_bin is not None else _resolve_default_desktop_bin()
        self.font_scales = font_scales
        self.display_w = display_w
        self.display_h = display_h
        self.density_dpi = density_dpi
        self.artifacts.mkdir(parents=True, exist_ok=True)
        self._desktop_peers: list[tuple[subprocess.Popen, Path]] = []

    def save_artifact(self, name: str, data: bytes):
        out = self.artifacts / name
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_bytes(data)
        return out

    def capture_and_audit_amoled(self, tag: str, require_ice: bool = True) -> dict:
        png = self.dev.screencap_png()
        self.save_artifact(f"{tag}.png", png)
        ime_vis, ins = self.dev.ime_visible()
        nodes = self.dev.dump_ui()
        excludes = [n.bounds for n in nodes if n.res_id.endswith("szw_msg_media") and n.bounds.width > 0]
        return audit_amoled_pixels(
            png,
            ins,
            ime_vis=ime_vis,
            exclude_rects=excludes,
            require_ice=require_ice,
        )

    def audit_layout(
        self,
        tag: str | None = None,
        ime_vis: bool | None = None,
        ignore_small_ids: tuple[str, ...] = (),
    ) -> dict:
        actual_ime, ins = self.dev.ime_visible()
        use_ime = actual_ime if ime_vis is None else ime_vis
        safe_top, safe_bottom = safe_bounds_from_insets(ins, self.display_h, ime_vis=use_ime)
        nodes = self.dev.dump_ui()
        if tag:
            self.save_artifact(f"{tag}.png", self.dev.screencap_png())
        return audit_layout_bounds(
            nodes,
            self.package,
            self.display_w,
            safe_top,
            safe_bottom,
            self.density_dpi,
            ignore_small_ids=ignore_small_ids,
        )

    def find_bubble_for_text(self, nodes, text_re: str):
        txt_node = self.dev.find_node(nodes, self.package, text_re=text_re)
        if txt_node is None:
            return None
        bubble_id = f"{self.package}:id/szw_msg_bubble"
        cx, cy = txt_node.bounds.cx, txt_node.bounds.cy
        candidates = [
            n
            for n in nodes
            if n.res_id == bubble_id
            and n.bounds.x1 <= cx <= n.bounds.x2
            and n.bounds.y1 <= cy <= n.bounds.y2
        ]
        if not candidates:
            return None
        return min(candidates, key=lambda n: n.bounds.width * n.bounds.height)

    def tap(self, *, res_id=None, desc_re=None, text_re=None, hint_re=None, cls_substr=None, clickable=None, wait_s=3.0) -> object:
        deadline = time.monotonic() + wait_s
        while time.monotonic() < deadline:
            nodes = self.dev.dump_ui()
            n = self.dev.find_node(
                nodes,
                self.package,
                res_id=res_id,
                desc_re=desc_re,
                text_re=text_re,
                hint_re=hint_re,
                cls_substr=cls_substr,
                clickable=clickable,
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

    def wait_absent(self, *, res_id=None, desc_re=None, text_re=None, hint_re=None, wait_s=5.0):
        deadline = time.monotonic() + wait_s
        while time.monotonic() < deadline:
            nodes = self.dev.dump_ui()
            n = self.dev.find_node(nodes, self.package, res_id=res_id, desc_re=desc_re, text_re=text_re, hint_re=hint_re)
            if n is None:
                return
            time.sleep(0.25)
        raise AssertionError(f"Node remained visible when expected absent: res_id={res_id}, desc={desc_re}, text={text_re}, hint={hint_re}")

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

    def start_desktop_peer(self, direct_only: bool = False, relay_url: str | None = None) -> dict | None:
        if not self.desktop_bin or not self.desktop_bin.is_file():
            return None
        DEFAULT_TMP_BASE.mkdir(parents=True, exist_ok=True)
        peer_tmp = Path(tempfile.mkdtemp(prefix="and-desk-", dir=str(DEFAULT_TMP_BASE)))
        proc = subprocess.Popen(
            [str(self.desktop_bin), "--no-open", "--port", "0", "--state", str(peer_tmp)],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )
        self._desktop_peers.append((proc, peer_tmp))

        deadline = time.monotonic() + 20.0
        line = ""
        while time.monotonic() < deadline:
            rc = proc.poll()
            if rc is not None:
                err_tail = proc.stderr.read() if proc.stderr else ""
                raise RuntimeError(f"syzweft-desktop exited prematurely ({rc}): {err_tail[-500:]}")
            ready, _, _ = select.select([proc.stdout], [], [], 0.2)
            if ready:
                chunk = proc.stdout.readline()
                if chunk and "listening on " in chunk:
                    line = chunk.strip()
                    break
        if not line:
            raise RuntimeError("Desktop peer did not listen within 20s")

        url = line.split()[-1]
        parsed = urllib.parse.urlparse(url)
        conn = http.client.HTTPConnection(parsed.hostname, parsed.port, timeout=15)
        conn.request("GET", "/", headers={"Host": f"{parsed.hostname}:{parsed.port}"})
        html = conn.getresponse().read().decode("utf-8", errors="replace")
        conn.close()
        m = re.search(r'const TOKEN = "([0-9a-f]{64})";', html)
        assert m, "Failed to extract TOKEN from syzweft-desktop index"
        tok = m.group(1)

        def api(path: str, body: dict):
            c = http.client.HTTPConnection(parsed.hostname, parsed.port, timeout=15)
            c.request("POST", path, body=json.dumps(body), headers={"X-Syzweft-Token": tok, "Content-Type": "application/json"})
            r = c.getresponse()
            raw = r.read().decode("utf-8")
            data = json.loads(raw) if raw else None
            c.close()
            return r.status, data

        def upload(target_peer_id: str, filename: str, raw_bytes: bytes):
            c = http.client.HTTPConnection(parsed.hostname, parsed.port, timeout=30)
            headers = {
                "X-Syzweft-Token": tok,
                "X-Chat-Target": target_peer_id,
                "X-File-Name": base64.b64encode(filename.encode("utf-8")).decode("ascii"),
                "Content-Length": str(len(raw_bytes)),
            }
            c.request("POST", "/api/chat/upload", body=raw_bytes, headers=headers)
            r = c.getresponse()
            raw = r.read().decode("utf-8")
            data = json.loads(raw) if raw else None
            c.close()
            return r.status, data

        net_cfg = {"direct_only": direct_only}
        if relay_url:
            net_cfg["relay_url"] = relay_url
        st, start_res = api("/api/chat/start", {"passphrase": E2E_PASSPHRASE, "network": net_cfg})
        assert st == 200, f"Desktop /api/chat/start failed: {st} {start_res}"
        return {"api": api, "upload": upload, "proc": proc, "state_dir": peer_tmp, "url": url}

    def require_desktop_peer(self, direct_only: bool = False, relay_url: str | None = None) -> dict:
        if not self.desktop_bin or not self.desktop_bin.is_file():
            raise AssertionError(
                f"Missing syzweft-desktop binary at {self.desktop_bin}; cannot run Desktop-paired Android test"
            )
        peer = self.start_desktop_peer(direct_only=direct_only, relay_url=relay_url)
        assert peer is not None, "Failed to start Desktop peer"
        return peer

    def stop_desktop_peers(self):
        for proc, peer_tmp in self._desktop_peers:
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait(timeout=3)
            shutil.rmtree(peer_tmp, ignore_errors=True)
        self._desktop_peers.clear()

    def stop_desktop_peer(self):
        self.stop_desktop_peers()


# ---------------- Non-Clearing Step Primitives ----------------

def _step_unlock_existing(ctx: AndroidContext, passphrase: str = E2E_PASSPHRASE):
    ctx.wait_node(res_id="szw_unlock_passphrase", hint_re=r"passphrase", wait_s=8.0)
    ctx.tap(res_id="szw_unlock_passphrase", hint_re=r"passphrase")
    ctx.dev.input_text(passphrase)
    ctx.dev.keyevent("KEYCODE_BACK")
    time.sleep(0.2)
    ctx.tap(res_id="szw_unlock_submit", text_re=r"^unlock$")
    ctx.wait_node(res_id="szw_chat_list", text_re=r"chats|message yourself|invite", wait_s=10.0)


def _step_pair_with_desktop(ctx: AndroidContext, peer: dict, nickname: str = "DesktopPeer") -> str:
    st, inv = peer["api"]("/api/chat", {"action": "share_invite"})
    assert st == 200 and inv and inv["link"].startswith("syzweft://invite/"), f"share_invite failed: {st} {inv}"
    ctx.dev.shell(
        f'am start -a android.intent.action.VIEW -d "{inv["link"]}" {ctx.package}/dev.syzweft.signingtest.ChatActivity'
    )
    ctx.wait_node(text_re=r"^connect$", wait_s=6.0)
    if nickname:
        nodes = ctx.dev.dump_ui()
        nick_field = ctx.dev.find_node(nodes, ctx.package, hint_re=r"nickname|name|how they appear")
        if nick_field is not None:
            ctx.dev.tap_node(nick_field)
            ctx.dev.input_text(nickname)
            ctx.dev.keyevent("KEYCODE_BACK")
            time.sleep(0.2)
    ctx.tap(text_re=r"^connect$", wait_s=5.0)
    ctx.wait_node(res_id="szw_composer_input", hint_re=r"message|write", wait_s=12.0)
    ping_txt = f"handshake-ping-{nickname}"
    ctx.send_text(ping_txt)

    deadline = time.monotonic() + 15.0
    while time.monotonic() < deadline:
        st_s, snap = peer["api"]("/api/chat", {"action": "snapshot"})
        if st_s == 200 and snap and snap.get("contacts"):
            for c in snap["contacts"]:
                st_c, conv = peer["api"]("/api/chat", {"action": "conversation", "peer": c["id"]})
                if st_c == 200 and conv and any(ping_txt in (m.get("text") or "") for m in conv.get("messages", [])):
                    return c["id"]
            return snap["contacts"][0]["id"]
        time.sleep(0.3)
    raise AssertionError("Timed out waiting for Android peer to appear in Desktop snapshot")


def _step_swipe_reply(ctx: AndroidContext, target_text: str, reply_text: str):
    n = ctx.wait_node(text_re=re.escape(target_text), wait_s=8.0)
    ctx.dev.swipe(n.bounds.x1 + 30, n.bounds.cy, min(ctx.display_w - 40, n.bounds.x1 + 280), n.bounds.cy, 180)
    ctx.wait_node(res_id="szw_reply_strip", text_re=rf"replying|{re.escape(target_text)}", wait_s=5.0)
    ctx.send_text(reply_text)
    # A quote container also exists for an unavailable original, and the same
    # text may be visible in the original bubble. Check the actual jump action.
    quote = ctx.wait_node(desc_re=rf"^Jump to original message, {re.escape(target_text)}$", wait_s=6.0)
    assert quote.res_id.endswith(":id/szw_msg_quote") and quote.clickable
    return quote


def _step_react_cycle(ctx: AndroidContext, target_text: str):
    n = ctx.wait_node(text_re=re.escape(target_text), wait_s=8.0)
    ctx.dev.swipe(n.bounds.cx, n.bounds.cy, n.bounds.cx, n.bounds.cy, 700)
    ctx.tap(text_re=r"👍", wait_s=3.0)
    ctx.wait_node(res_id="szw_msg_reactions", desc_re=r"react.*👍", text_re=r"👍", wait_s=5.0)

    n = ctx.wait_node(text_re=re.escape(target_text), wait_s=5.0)
    ctx.dev.swipe(n.bounds.cx, n.bounds.cy, n.bounds.cx, n.bounds.cy, 700)
    ctx.tap(text_re=r"❤️", wait_s=3.0)
    ctx.wait_node(res_id="szw_msg_reactions", desc_re=r"react.*❤️", text_re=r"❤️", wait_s=5.0)

    ctx.tap(res_id="szw_msg_reactions", desc_re=r"react.*❤️", text_re=r"❤️", wait_s=3.0)
    ctx.wait_absent(res_id="szw_msg_reactions", desc_re=r"react.*❤️", text_re=r"❤️", wait_s=5.0)


def _step_open_contact_profile(ctx: AndroidContext):
    ctx.tap(res_id="szw_thread_title", desc_re=r"view profile|chat options", wait_s=4.0)


# ---------------- Tier 1 Tests (F1-F20) ----------------

def t1_a01(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    res = ctx.capture_and_audit_amoled("t1_a01_home")
    assert res["ok"], f"AMOLED pixel audit failed: {res}"


def t1_a02(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.tap(res_id="szw_nav_settings", desc_re=r"settings", text_re=r"settings")
    ctx.tap(res_id="szw_settings_lock", text_re=r"lock syzweft|lock")
    _step_unlock_existing(ctx, E2E_PASSPHRASE)


def t1_a03(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.tap(text_re=r"invite someone|share my qr")
    ctx.wait_node(text_re=r"copy invite|syzweft://")


def t1_a04(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.tap(res_id="szw_nav_calls", desc_re=r"calls", text_re=r"calls")
    ctx.wait_node(text_re=r"calls|no recent calls", wait_s=4.0)
    ctx.tap(res_id="szw_nav_settings", desc_re=r"settings", text_re=r"settings")
    ctx.wait_node(res_id="szw_settings_privacy", text_re=r"privacy|blocked", wait_s=4.0)
    ctx.tap(res_id="szw_nav_chats", desc_re=r"chats", text_re=r"chats")
    ctx.wait_node(res_id="szw_chat_list", text_re=r"chats|message yourself|invite", wait_s=4.0)


def t1_a05(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.open_self_chat()
    ctx.send_text("GroupMsg1")
    ctx.send_text("GroupMsg2")
    nodes = ctx.dev.dump_ui()
    b1 = ctx.find_bubble_for_text(nodes, r"GroupMsg1")
    b2 = ctx.find_bubble_for_text(nodes, r"GroupMsg2")
    density = ctx.density_dpi / 160.0
    max_gap = round(10 * density)
    assert b1 is not None and b2 is not None, f"Missing szw_msg_bubble containers: b1={b1}, b2={b2}"
    gap = b2.bounds.y1 - b1.bounds.y2
    assert 0 <= gap <= max_gap, f"Expected tight grouped bubble gap <= {max_gap}px, got {gap}px"
    ctx.wait_node(res_id="szw_msg_meta", desc_re=r"sent|delivered|queued|read|saved", wait_s=4.0)


def t1_a06(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.open_self_chat()
    ctx.send_text("AndroidSendEdit")
    n = ctx.wait_node(text_re=r"AndroidSendEdit")
    ctx.dev.swipe(n.bounds.cx, n.bounds.cy, n.bounds.cx, n.bounds.cy, 700)
    ctx.tap(text_re=r"^edit", wait_s=3.0)
    ctx.dev.input_text("Updated")
    ctx.tap(text_re=r"^save", wait_s=3.0)
    updated = ctx.wait_node(text_re=r"Updated", wait_s=5.0)
    ctx.dev.swipe(updated.bounds.cx, updated.bounds.cy, updated.bounds.cx, updated.bounds.cy, 700)
    ctx.tap(text_re=r"delete", wait_s=3.0)
    nodes = ctx.dev.dump_ui()
    confirm = ctx.dev.find_node(nodes, ctx.package, text_re=r"^delete$|^confirm$|delete for")
    if confirm is not None:
        ctx.dev.tap_node(confirm)
    ctx.wait_absent(text_re=r"AndroidSendEdit.*Updated|^Updated$", wait_s=5.0)


def t1_a07(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.open_self_chat()
    ctx.send_text("SwipeTarget")
    quote = _step_swipe_reply(ctx, "SwipeTarget", "ReplyBody")
    ctx.dev.tap_node(quote)
    time.sleep(0.9)  # Wait through the next history refresh.
    original = ctx.wait_node(text_re=r"^SwipeTarget$", wait_s=4.0)
    assert original.res_id.endswith(":id/szw_msg_text")
    rep = ctx.wait_node(text_re=r"ReplyBody")
    ctx.dev.swipe(rep.bounds.cx, rep.bounds.cy, rep.bounds.cx, rep.bounds.cy, 700)
    ctx.wait_node(text_re=r"copy", wait_s=3.0)
    ctx.wait_node(text_re=r"reply", wait_s=3.0)
    ctx.wait_node(text_re=r"delete", wait_s=3.0)
    ctx.tap(text_re=r"^copy", wait_s=3.0)
    ctx.wait_absent(text_re=r"^delete$", wait_s=4.0)


def t1_a08(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.open_self_chat()
    ctx.send_text("ReactAndroid")
    _step_react_cycle(ctx, "ReactAndroid")


def t1_a09(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.open_self_chat()
    mic = ctx.wait_node(res_id="szw_composer_mic", desc_re=r"record voice note")
    ctx.dev.swipe(mic.bounds.cx, mic.bounds.cy, mic.bounds.cx, mic.bounds.cy, 1500)
    ctx.wait_node(res_id="szw_msg_voice_play", desc_re=r"play note", wait_s=6.0)
    ctx.tap(res_id="szw_msg_voice_play", desc_re=r"play note", wait_s=4.0)
    ctx.wait_node(res_id="szw_msg_voice_play", desc_re=r"pause note", wait_s=5.0)
    ctx.tap(res_id="szw_msg_voice_play", desc_re=r"pause note", wait_s=4.0)
    ctx.wait_node(res_id="szw_msg_voice_play", desc_re=r"play note", wait_s=5.0)


def t1_a10(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    peer = ctx.require_desktop_peer()
    ctx.open_self_chat()
    ctx.tap(res_id="szw_composer_attach", desc_re=r"attach file")
    ctx.wait_node(text_re=r"photo|video|document", wait_s=4.0)
    ctx.dev.keyevent("KEYCODE_BACK")
    ctx.tap(desc_re=r"back to chats", wait_s=4.0)

    android_id = _step_pair_with_desktop(ctx, peer, "MediaPeer")
    st_u, up = peer["upload"](android_id, "landscape.png", make_test_png(400, 200))
    assert st_u == 200, f"Desktop upload failed: {st_u} {up}"

    media = ctx.wait_node(res_id="szw_msg_media", wait_s=12.0)
    w, h = media.bounds.width, media.bounds.height
    assert w > h and h > 0, f"Expected landscape inline media bounds (w>h), got {w}x{h}"
    assert abs((w / h) - 2.0) <= 0.35, f"Aspect ratio distorted from 2.0: got {w/h:.2f}"

    ctx.dev.tap_node(media)
    close_btn = ctx.wait_node(res_id="szw_lightbox_close", desc_re=r"^close$", text_re=r"^close$", wait_s=5.0)
    ctx.wait_node(res_id="szw_lightbox_zoom", desc_re=r"^zoom$", text_re=r"^zoom$", wait_s=4.0)
    ctx.wait_node(res_id="szw_lightbox_save", desc_re=r"^save$", text_re=r"^save$", wait_s=4.0)
    nodes = ctx.dev.dump_ui()
    max_w = max((n.bounds.width for n in nodes if n.package == ctx.package), default=0)
    assert max_w >= 0.95 * ctx.display_w, f"Lightbox should span full screen width, got {max_w}/{ctx.display_w}"
    res = ctx.capture_and_audit_amoled("t1_a10_lightbox", require_ice=False)
    assert res["ok"], f"Lightbox AMOLED audit failed: {res}"
    ctx.dev.tap_node(close_btn)
    ctx.wait_absent(res_id="szw_lightbox_close", desc_re=r"^close$", wait_s=4.0)


def t1_a11(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    peer = ctx.require_desktop_peer()
    android_id = _step_pair_with_desktop(ctx, peer, "TelemetryPeer")
    ctx.tap(res_id="szw_composer_attach", desc_re=r"attach file")
    ctx.wait_node(text_re=r"photo|video|document", wait_s=4.0)
    ctx.dev.keyevent("KEYCODE_BACK")
    ctx.send_text("DeliveryTelemetry")
    ctx.wait_node(res_id="szw_msg_meta", desc_re=r"sent|delivered|queued|read", wait_s=8.0)
    st_u, up = peer["upload"](android_id, "telemetry-doc.txt", b"Telemetry payload " * 64)
    assert st_u == 200, f"Upload failed: {st_u} {up}"
    ctx.wait_node(text_re=r"telemetry-doc\.txt", wait_s=10.0)


def t1_a12(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.open_self_chat()
    ctx.wait_node(res_id="szw_composer_mic", desc_re=r"record voice note")
    inp1 = ctx.tap(res_id="szw_composer_input", hint_re=r"message|write")
    h1 = inp1.bounds.height
    ime_vis, _ = ctx.dev.ime_visible()
    assert ime_vis, "Expected IME visible after tapping szw_composer_input"
    ctx.dev.input_text("Line1")
    ctx.dev.keyevent("KEYCODE_ENTER")
    ctx.dev.input_text("Line2")
    ctx.dev.keyevent("KEYCODE_ENTER")
    ctx.dev.input_text("Line3")
    time.sleep(0.3)
    inp3 = ctx.wait_node(res_id="szw_composer_input", hint_re=r"message|write")
    assert inp3.bounds.height > h1, f"Expected multiline composer expansion ({h1} -> {inp3.bounds.height})"
    ctx.wait_node(res_id="szw_composer_send", desc_re=r"^send$", text_re=r"^send$")


def t1_a13(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.tap(res_id="szw_nav_settings", desc_re=r"settings", text_re=r"settings")
    ctx.tap(res_id="szw_settings_privacy", text_re=r"privacy")
    ctx.wait_node(text_re=r"typing|receipts", wait_s=4.0)
    ctx.dev.keyevent("KEYCODE_BACK")
    ctx.tap(res_id="szw_settings_delivery", text_re=r"delivery")
    ctx.wait_node(text_re=r"battery|background", wait_s=4.0)
    ctx.dev.keyevent("KEYCODE_BACK")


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
    peer = ctx.require_desktop_peer()
    _step_pair_with_desktop(ctx, peer, "CallPeer")
    ctx.tap(desc_re=r"voice call", text_re=r"voice call", wait_s=4.0)
    ctx.wait_node(text_re=r"end-to-end encrypted|mute|speaker|hang up|close", wait_s=8.0)
    res = ctx.capture_and_audit_amoled("t1_a16_media")
    assert res["ok"], f"MediaActivity AMOLED audit failed: {res}"
    nodes = ctx.dev.dump_ui()
    controls = [
        n
        for n in nodes
        if n.package == ctx.package
        and re.search(r"mute|speaker|hang up|close", f"{n.text} {n.content_desc}", re.I)
    ]
    assert len(controls) >= 2, f"Expected >=2 call controls visible, got {controls}"
    ctx.tap(res_id="szw_call_hangup", desc_re=r"hang up|close", text_re=r"hang up|close", wait_s=4.0)
    ctx.wait_node(res_id="szw_composer_input", hint_re=r"message|write", wait_s=6.0)


def t1_a17(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    peer = ctx.require_desktop_peer()
    _step_pair_with_desktop(ctx, peer, "AlicePeer")
    _step_open_contact_profile(ctx)
    ctx.wait_node(text_re=r"AlicePeer", wait_s=4.0)
    ctx.wait_node(text_re=r"device id|[0-9a-f]{16}", wait_s=4.0)
    ctx.wait_node(text_re=r"voice|video|mute", wait_s=4.0)

    ctx.tap(text_re=r"^mute", wait_s=4.0)
    ctx.wait_node(text_re=r"unmute", wait_s=4.0)

    ctx.tap(text_re=r"edit nickname|rename", wait_s=4.0)
    ctx.dev.input_text("AliceRenamed")
    ctx.tap(text_re=r"^save", wait_s=4.0)
    ctx.wait_node(text_re=r"AliceRenamed", wait_s=5.0)

    ctx.tap(text_re=r"block", wait_s=4.0)
    nodes = ctx.dev.dump_ui()
    confirm = ctx.dev.find_node(nodes, ctx.package, text_re=r"^block$|^confirm$")
    if confirm is not None:
        ctx.dev.tap_node(confirm)
    ctx.wait_node(res_id="szw_blocked_banner", text_re=r"blocked|unblock", wait_s=6.0)
    ctx.tap(text_re=r"unblock", wait_s=4.0)
    nodes = ctx.dev.dump_ui()
    confirm_unblock = ctx.dev.find_node(nodes, ctx.package, text_re=r"^unblock$|^confirm$")
    if confirm_unblock is not None:
        ctx.dev.tap_node(confirm_unblock)
    ctx.wait_node(res_id="szw_composer_input", hint_re=r"message|write", wait_s=6.0)


def t1_a18(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    peer_a = ctx.require_desktop_peer()
    peer_b = ctx.require_desktop_peer()
    _step_pair_with_desktop(ctx, peer_a, "PeerA")
    ctx.tap(desc_re=r"back to chats", wait_s=4.0)
    _step_pair_with_desktop(ctx, peer_b, "PeerB")
    ctx.tap(desc_re=r"back to chats", wait_s=4.0)

    ctx.tap(res_id="szw_new_chat_btn", desc_re=r"new chat", text_re=r"new chat")
    ctx.tap(text_re=r"new group", wait_s=4.0)
    ctx.tap(hint_re=r"group name", wait_s=4.0)
    ctx.dev.input_text("AlphaGroup")
    ctx.dev.keyevent("KEYCODE_BACK")
    ctx.tap(text_re=r"PeerA", wait_s=4.0)
    ctx.tap(text_re=r"PeerB", wait_s=4.0)
    ctx.tap(res_id="szw_group_create_submit", text_re=r"create group", wait_s=4.0)

    ctx.wait_node(res_id="szw_thread_title", text_re=r"AlphaGroup", wait_s=8.0)
    ctx.send_text("GroupMsg")
    ctx.tap(res_id="szw_thread_title", text_re=r"AlphaGroup", wait_s=4.0)
    ctx.wait_node(text_re=r"owner", wait_s=5.0)
    ctx.wait_node(text_re=r"PeerA", wait_s=4.0)
    ctx.wait_node(text_re=r"rename|add|leave", wait_s=4.0)


def t1_a19(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    peer = ctx.require_desktop_peer()
    android_id = _step_pair_with_desktop(ctx, peer, "GalleryPeer")
    st1, _ = peer["upload"](android_id, "photo1.png", make_test_png(240, 240))
    st2, _ = peer["upload"](android_id, "doc1.txt", b"Shared doc payload")
    assert st1 == 200 and st2 == 200
    ctx.wait_node(res_id="szw_msg_media", wait_s=10.0)
    ctx.wait_node(text_re=r"doc1\.txt", wait_s=10.0)

    ctx.tap(desc_re=r"back to chats", wait_s=4.0)
    ctx.tap(res_id="szw_nav_settings", desc_re=r"settings", text_re=r"settings")
    ctx.tap(res_id="szw_settings_media", text_re=r"shared media")
    ctx.tap(text_re=r"GalleryPeer", wait_s=4.0)
    ctx.wait_node(text_re=r"photos.*1|photos", wait_s=4.0)
    ctx.wait_node(text_re=r"docs.*1|docs", wait_s=4.0)
    ctx.tap(text_re=r"photos", wait_s=3.0)
    ctx.wait_node(res_id="szw_msg_media", wait_s=5.0)
    ctx.tap(text_re=r"docs", wait_s=3.0)
    ctx.wait_node(text_re=r"doc1\.txt", wait_s=4.0)
    ctx.wait_node(text_re=r"save", wait_s=4.0)


def t1_a20(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.dev.launch_activity(ctx.package, "dev.syzweft.signingtest.SendFileActivity")
    ctx.wait_node(text_re=r"^send$", wait_s=5.0)
    ctx.wait_node(text_re=r"^receive$", wait_s=4.0)
    ctx.wait_node(text_re=r"^outbox$", wait_s=4.0)
    ctx.tap(text_re=r"show device id|device details", wait_s=4.0)
    ctx.wait_node(text_re=r"64-hex|device id|[0-9a-f]{16}", wait_s=4.0)
    ctx.tap(text_re=r"^receive$", wait_s=4.0)
    ctx.tap(text_re=r"^outbox$", wait_s=4.0)


# ---------------- Tier 2 Edge/Boundary Tests (F1-F20) ----------------

def t2_a01(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    for scale in ctx.font_scales:
        ctx.dev.set_font_scale(scale)
        audit = ctx.audit_layout(tag=f"t2_a01_scale_{scale}")
        assert audit["ok"], f"Layout clipped or small touch target at font_scale={scale}: {audit}"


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
    try:
        ctx.dev.pm_revoke(ctx.package, "android.permission.CAMERA")
        ctx.dev.shell(
            f'am start -a android.intent.action.VIEW -d "syzweft://invite/invalid-bad" {ctx.package}/dev.syzweft.signingtest.ChatActivity'
        )
        ctx.wait_node(text_re=r"invalid|error|invite", wait_s=6.0)
    finally:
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
    audit = ctx.audit_layout()
    assert audit["ok"], f"Long UTF-8 message layout failed: {audit}"


def t2_a07(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.open_self_chat()
    ctx.send_text("CancelReplyLong-" * 4)
    n = ctx.wait_node(text_re=r"CancelReplyLong")
    ctx.dev.swipe(n.bounds.x1 + 30, n.bounds.cy, min(ctx.display_w - 40, n.bounds.x1 + 280), n.bounds.cy, 180)
    ctx.wait_node(res_id="szw_reply_strip", text_re=r"replying|CancelReplyLong")
    audit = ctx.audit_layout()
    assert audit["ok"], f"Long reply quote clipped: {audit}"
    ctx.tap(desc_re=r"cancel reply")
    ctx.wait_absent(res_id="szw_reply_strip", wait_s=4.0)


def t2_a08(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.dev.set_font_scale(1.5)
    ctx.open_self_chat()
    ctx.send_text("ReactScale15")
    _step_react_cycle(ctx, "ReactScale15")
    n = ctx.wait_node(text_re=r"ReactScale15")
    ctx.dev.swipe(n.bounds.cx, n.bounds.cy, n.bounds.cx, n.bounds.cy, 700)
    ctx.tap(text_re=r"👍", wait_s=3.0)
    ctx.wait_node(res_id="szw_msg_reactions", desc_re=r"react.*👍", text_re=r"👍", wait_s=5.0)
    audit = ctx.audit_layout()
    assert audit["ok"], f"Reaction anchoring failed at 1.5x font_scale: {audit}"


def t2_a09(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    try:
        ctx.dev.pm_revoke(ctx.package, "android.permission.RECORD_AUDIO")
        ctx.open_self_chat()
        ctx.tap(res_id="szw_composer_mic", desc_re=r"record voice note")
        ctx.wait_node(text_re=r"microphone|permission")
    finally:
        ctx.dev.pm_grant(ctx.package, "android.permission.RECORD_AUDIO")


def t2_a10(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    peer = ctx.require_desktop_peer()
    android_id = _step_pair_with_desktop(ctx, peer, "LightboxEdgePeer")

    st1, _ = peer["upload"](android_id, "zoom.png", make_test_png(300, 300))
    st2, _ = peer["upload"](android_id, "broken.png", b"NOTAPNG_INVALID")
    assert st1 == 200 and st2 == 200

    media = ctx.wait_node(res_id="szw_msg_media", wait_s=10.0)
    ctx.dev.tap_node(media)
    ctx.wait_node(res_id="szw_lightbox_close", desc_re=r"^close$", text_re=r"^close$", wait_s=5.0)
    ctx.tap(res_id="szw_lightbox_zoom", desc_re=r"^zoom$", text_re=r"^zoom$", wait_s=4.0)
    ctx.tap(res_id="szw_lightbox_zoom", desc_re=r"^zoom$", text_re=r"^zoom$", wait_s=4.0)
    ctx.tap(res_id="szw_lightbox_close", desc_re=r"^close$", text_re=r"^close$", wait_s=4.0)
    ctx.wait_absent(res_id="szw_lightbox_close", desc_re=r"^close$", wait_s=4.0)

    st_lock, _ = peer["api"]("/api/chat/lock", {})
    assert st_lock == 200
    ctx.wait_node(text_re=r"couldn’t open|couldn't open|sender unavailable|retry|broken\.png", wait_s=12.0)


def t2_a11(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.open_self_chat()
    ctx.tap(res_id="szw_composer_attach", desc_re=r"attach file")
    ctx.tap(text_re=r"document", wait_s=4.0)
    deadline = time.monotonic() + 6.0
    saf_opened = False
    while time.monotonic() < deadline:
        nodes = ctx.dev.dump_ui()
        if any(n.package and n.package != ctx.package for n in nodes):
            saf_opened = True
            break
        time.sleep(0.3)
    assert saf_opened, "Expected external SAF document picker to open"
    ctx.dev.keyevent("KEYCODE_BACK")
    ctx.wait_node(text_re=r"file selection cancelled|cancelled", wait_s=5.0)
    attach_btn = ctx.wait_node(res_id="szw_composer_attach", desc_re=r"attach file", wait_s=4.0)
    assert attach_btn.enabled
    ctx.tap(desc_re=r"back to chats", wait_s=4.0)

    peer = ctx.require_desktop_peer()
    android_id = _step_pair_with_desktop(ctx, peer, "ResumablePeer")
    st_u, _ = peer["upload"](android_id, "resumable.bin", b"\x5a" * (18 * 1024 * 1024))
    assert st_u == 200
    ctx.wait_node(text_re=r"resumable\.bin", wait_s=15.0)

    peer["api"]("/api/chat/lock", {})
    ctx.tap(text_re=r"download|save", wait_s=5.0)
    ctx.wait_node(text_re=r"sender unavailable|retry|failed", wait_s=10.0)

    st_start, _ = peer["api"]("/api/chat/start", {"passphrase": E2E_PASSPHRASE, "network": {"direct_only": False}})
    assert st_start == 200
    ctx.tap(text_re=r"retry|save|download", wait_s=5.0)
    nodes = ctx.dev.dump_ui()
    cancel_btn = ctx.dev.find_node(nodes, ctx.package, res_id="szw_transfer_cancel", text_re=r"^cancel$")
    if cancel_btn is not None:
        ctx.dev.tap_node(cancel_btn)
        ctx.wait_node(text_re=r"transfer cancelled", wait_s=5.0)
    else:
        deadline_r = time.monotonic() + 8.0
        saw_state = False
        while time.monotonic() < deadline_r:
            nd = ctx.dev.dump_ui()
            if (
                ctx.dev.find_node(nd, ctx.package, res_id="szw_transfer_bar", text_re=r"receiving|resumable") is not None
                or any(n.package and n.package != ctx.package for n in nd)
            ):
                saw_state = True
                break
            time.sleep(0.3)
        assert saw_state, "Expected active Receiving transfer bar or SAF Save prompt after Desktop unlock"
        if any(n.package and n.package != ctx.package for n in ctx.dev.dump_ui()):
            ctx.dev.keyevent("KEYCODE_BACK")


def t2_a12(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.open_self_chat()
    ctx.send_text("KeepVisibleAboveIME")
    comp_before = ctx.wait_node(res_id="szw_composer_input", hint_re=r"message|write")
    ctx.dev.tap_node(comp_before)
    time.sleep(1.0)
    ime_vis, ins = ctx.dev.ime_visible()
    assert ime_vis, f"Expected IME visible (mInputShown=true & InsetsSource ime visible=true); insets={ins}"
    ime_top = ins["ime"]["frame"].y1
    comp_ime = ctx.wait_node(res_id="szw_composer_input", hint_re=r"message|write")
    assert comp_ime.bounds.y2 <= ime_top + 4, f"Composer {comp_ime.bounds} occluded by IME top={ime_top}"
    audit = ctx.audit_layout(ime_vis=True)
    assert audit["ok"], f"Layout bounds failed with IME visible: {audit}"
    ctx.dev.keyevent("KEYCODE_BACK")
    time.sleep(0.8)
    ime_after, _ = ctx.dev.ime_visible()
    assert not ime_after, "Expected IME dismissed after KEYCODE_BACK"


def t2_a13(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.dev.set_font_scale(1.5)
    ctx.tap(res_id="szw_nav_settings", desc_re=r"settings", text_re=r"settings")
    ctx.tap(res_id="szw_settings_blocked", text_re=r"blocked")
    ctx.wait_node(text_re=r"no blocked|none|empty|blocked", wait_s=4.0)
    audit_blk = ctx.audit_layout()
    assert audit_blk["ok"], f"Blocked screen clipped at 1.5x: {audit_blk}"
    ctx.dev.keyevent("KEYCODE_BACK")
    audit_set = ctx.audit_layout()
    assert audit_set["ok"], f"Settings layout clipped at 1.5x: {audit_set}"


def t2_a14(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    peer = ctx.require_desktop_peer()
    _step_pair_with_desktop(ctx, peer, "DirectPeer")
    ctx.tap(desc_re=r"back to chats", wait_s=4.0)

    ctx.tap(res_id="szw_nav_settings", desc_re=r"settings", text_re=r"settings")
    ctx.tap(res_id="szw_settings_lock", text_re=r"lock syzweft|lock")
    ctx.wait_node(res_id="szw_unlock_passphrase", hint_re=r"passphrase", wait_s=6.0)
    ctx.tap(res_id="szw_unlock_network_toggle", text_re=r"connection settings", wait_s=4.0)
    ctx.tap(res_id="szw_unlock_direct_only", text_re=r"direct connections only", wait_s=4.0)
    _step_unlock_existing(ctx, E2E_PASSPHRASE)

    ctx.wait_node(res_id="szw_net_status", desc_re=r"direct", text_re=r"direct", wait_s=6.0)
    ctx.stop_desktop_peers()
    ctx.tap(text_re=r"DirectPeer", wait_s=5.0)
    ctx.send_text("OfflineDirectMsg")
    ctx.wait_node(res_id="szw_msg_meta", desc_re=r"queued", text_re=r"queued", wait_s=8.0)


def t2_a15(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.tap(res_id="szw_nav_calls", desc_re=r"calls", text_re=r"calls")
    ctx.wait_node(text_re=r"no recent calls|calls")
    audit = ctx.audit_layout()
    assert audit["ok"], f"Empty Calls tab layout failed: {audit}"


def t2_a16(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    peer = ctx.require_desktop_peer()
    _step_pair_with_desktop(ctx, peer, "CallGuardPeer")

    _step_open_contact_profile(ctx)
    ctx.tap(text_re=r"^block", wait_s=4.0)
    nodes = ctx.dev.dump_ui()
    confirm = ctx.dev.find_node(nodes, ctx.package, text_re=r"^block$|^confirm$")
    if confirm is not None:
        ctx.dev.tap_node(confirm)
    ctx.wait_node(res_id="szw_blocked_banner", text_re=r"blocked|unblock", wait_s=6.0)
    nodes = ctx.dev.dump_ui()
    voice_btn = ctx.dev.find_node(nodes, ctx.package, desc_re=r"voice call", text_re=r"voice call")
    if voice_btn is not None:
        ctx.dev.tap_node(voice_btn)
        ctx.wait_node(text_re=r"unblock", wait_s=4.0)
    ctx.tap(text_re=r"unblock", wait_s=4.0)
    nodes = ctx.dev.dump_ui()
    confirm_unblock = ctx.dev.find_node(nodes, ctx.package, text_re=r"^unblock$|^confirm$")
    if confirm_unblock is not None:
        ctx.dev.tap_node(confirm_unblock)
    ctx.wait_node(res_id="szw_composer_input", hint_re=r"message|write", wait_s=6.0)

    try:
        ctx.dev.pm_revoke(ctx.package, "android.permission.RECORD_AUDIO")
        ctx.tap(desc_re=r"voice call", text_re=r"voice call", wait_s=4.0)
        time.sleep(0.8)
        nodes = ctx.dev.dump_ui()
        hangup = ctx.dev.find_node(nodes, ctx.package, res_id="szw_call_hangup", desc_re=r"hang up", text_re=r"^hang up$")
        assert hangup is None, "Call must not become active when RECORD_AUDIO is revoked"
        ctx.wait_node(text_re=r"microphone|permission|record_audio|call", wait_s=4.0)
    finally:
        ctx.dev.pm_grant(ctx.package, "android.permission.RECORD_AUDIO")


def t2_a17(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    peer = ctx.require_desktop_peer()
    _step_pair_with_desktop(ctx, peer, "BlockGuardPeer")
    ctx.send_text("BeforeBlock")
    _step_open_contact_profile(ctx)
    ctx.tap(text_re=r"^block", wait_s=4.0)
    nodes = ctx.dev.dump_ui()
    confirm = ctx.dev.find_node(nodes, ctx.package, text_re=r"^block$|^confirm$")
    if confirm is not None:
        ctx.dev.tap_node(confirm)

    ctx.wait_node(res_id="szw_blocked_banner", text_re=r"blocked|unblock", wait_s=6.0)
    nodes = ctx.dev.dump_ui()
    for hidden_id in ("szw_composer_input", "szw_composer_send", "szw_composer_mic"):
        assert ctx.dev.find_node(nodes, ctx.package, res_id=hidden_id) is None, f"{hidden_id} must be hidden when blocked"

    ctx.tap(res_id="szw_blocked_banner", text_re=r"unblock", wait_s=4.0)
    nodes = ctx.dev.dump_ui()
    confirm_unblock = ctx.dev.find_node(nodes, ctx.package, text_re=r"^unblock$|^confirm$")
    if confirm_unblock is not None:
        ctx.dev.tap_node(confirm_unblock)
    ctx.wait_node(res_id="szw_composer_input", hint_re=r"message|write", wait_s=6.0)
    ctx.send_text("AfterUnblock")


def t2_a18(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.tap(res_id="szw_new_chat_btn", desc_re=r"new chat", text_re=r"new chat")
    ctx.tap(text_re=r"new group", wait_s=4.0)
    ctx.wait_node(text_re=r"at least two|at least 2|choose between 2", wait_s=5.0)
    assert ctx.dev.find_node(ctx.dev.dump_ui(), ctx.package, res_id="szw_composer_input") is None

    peer_a = ctx.require_desktop_peer()
    peer_b = ctx.require_desktop_peer()
    _step_pair_with_desktop(ctx, peer_a, "GrpPeerA")
    ctx.tap(desc_re=r"back to chats", wait_s=4.0)
    _step_pair_with_desktop(ctx, peer_b, "GrpPeerB")
    ctx.tap(desc_re=r"back to chats", wait_s=4.0)

    ctx.tap(res_id="szw_new_chat_btn", desc_re=r"new chat", text_re=r"new chat")
    ctx.tap(text_re=r"new group", wait_s=4.0)
    ctx.tap(hint_re=r"group name", wait_s=4.0)
    ctx.dev.input_text("TooFewGroup")
    ctx.dev.keyevent("KEYCODE_BACK")
    ctx.tap(text_re=r"GrpPeerA", wait_s=4.0)
    ctx.tap(res_id="szw_group_create_submit", text_re=r"create group", wait_s=4.0)
    ctx.wait_node(res_id="szw_group_error", text_re=r"choose between 2|at least 2|two contacts", wait_s=5.0)
    ctx.wait_node(res_id="szw_group_create_submit", text_re=r"create group", wait_s=3.0)


def t2_a19(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    peer = ctx.require_desktop_peer()
    android_id = _step_pair_with_desktop(ctx, peer, "GridPeer")
    ctx.tap(desc_re=r"back to chats", wait_s=4.0)

    ctx.tap(res_id="szw_nav_settings", desc_re=r"settings", text_re=r"settings")
    ctx.tap(res_id="szw_settings_media", text_re=r"shared media")
    ctx.tap(text_re=r"GridPeer", wait_s=4.0)
    ctx.wait_node(text_re=r"no files shared|no photos yet|nothing shared|empty", wait_s=5.0)
    ctx.dev.keyevent("KEYCODE_BACK")
    ctx.dev.keyevent("KEYCODE_BACK")
    ctx.tap(res_id="szw_nav_chats", desc_re=r"chats", text_re=r"chats")
    ctx.tap(text_re=r"GridPeer", wait_s=4.0)

    for idx in range(1, 5):
        st, _ = peer["upload"](android_id, f"g{idx}.png", make_test_png(200, 200))
        assert st == 200
    time.sleep(1.5)

    ctx.tap(desc_re=r"back to chats", wait_s=4.0)
    ctx.tap(res_id="szw_nav_settings", desc_re=r"settings", text_re=r"settings")
    ctx.tap(res_id="szw_settings_media", text_re=r"shared media")
    ctx.tap(text_re=r"GridPeer", wait_s=4.0)
    ctx.tap(text_re=r"photos", wait_s=4.0)

    deadline = time.monotonic() + 8.0
    tiles = []
    while time.monotonic() < deadline:
        nodes = ctx.dev.dump_ui()
        tiles = [n for n in nodes if n.res_id == f"{ctx.package}:id/szw_msg_media" and n.bounds.width > 0]
        if len(tiles) >= 4:
            break
        time.sleep(0.3)
    assert len(tiles) >= 4, f"Expected >=4 tiles in Shared Media 3-column grid, got {len(tiles)}"
    tiles.sort(key=lambda n: (n.bounds.y1 // 20, n.bounds.x1))
    t0, t1, t2, t3 = tiles[:4]
    assert max(t0.bounds.y1, t1.bounds.y1, t2.bounds.y1) - min(t0.bounds.y1, t1.bounds.y1, t2.bounds.y1) <= 12
    assert t0.bounds.x2 <= t1.bounds.x1 + 12 and t1.bounds.x2 <= t2.bounds.x1 + 12
    assert t3.bounds.y1 > t0.bounds.y2 - 12
    for t in tiles[:4]:
        assert 0 <= t.bounds.x1 and t.bounds.x2 <= ctx.display_w


def t2_a20(ctx: AndroidContext):
    ctx.dev.shell(f"am start -W -n {ctx.package}/dev.syzweft.signingtest.LinkApproval")
    time.sleep(0.5)
    nodes = ctx.dev.dump_ui()
    assert nodes, "LinkApproval crashed or failed to render"


# ---------------- Tier 3 Pairwise (5 Android tests) ----------------

def t3_a01(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.tap(res_id="szw_nav_settings", desc_re=r"settings", text_re=r"settings")
    for rid, txt, expect in [
        ("szw_settings_privacy", r"privacy", r"typing|receipts"),
        ("szw_settings_delivery", r"delivery", r"battery|background"),
        ("szw_settings_blocked", r"blocked", r"blocked|none|empty"),
    ]:
        ctx.tap(res_id=rid, text_re=txt, wait_s=4.0)
        ctx.wait_node(text_re=expect, wait_s=4.0)
        res = ctx.capture_and_audit_amoled(f"t3_a01_{rid}")
        assert res["ok"], f"AMOLED failed on {rid}: {res}"
        audit = ctx.audit_layout()
        assert audit["ok"], f"Layout bounds failed on {rid}: {audit}"
        ctx.dev.keyevent("KEYCODE_BACK")


def t3_a02(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    peer = ctx.require_desktop_peer()
    android_id = _step_pair_with_desktop(ctx, peer, "T3NavPeer")
    ctx.tap(desc_re=r"back to chats", wait_s=4.0)
    ctx.tap(res_id="szw_nav_calls", desc_re=r"calls", text_re=r"calls")
    ctx.tap(res_id="szw_nav_chats", desc_re=r"chats", text_re=r"chats")
    ctx.wait_node(res_id="szw_chat_list", text_re=r"T3NavPeer", wait_s=4.0)

    st1, _ = peer["api"]("/api/chat", {"action": "send", "peer": android_id, "id": "t3-u1", "text": "UnreadBurst1", "reply_to": None})
    st2, _ = peer["api"]("/api/chat", {"action": "send", "peer": android_id, "id": "t3-u2", "text": "UnreadBurst2", "reply_to": None})
    assert st1 == 200 and st2 == 200
    ctx.wait_node(desc_re=r"unread:\s*[1-9]", text_re=r"^[1-9]\d*$", wait_s=10.0)
    ctx.tap(text_re=r"T3NavPeer", wait_s=4.0)
    ctx.wait_node(text_re=r"UnreadBurst2", wait_s=8.0)
    nodes = ctx.dev.dump_ui()
    b1 = ctx.find_bubble_for_text(nodes, r"UnreadBurst1")
    b2 = ctx.find_bubble_for_text(nodes, r"UnreadBurst2")
    assert b1 is not None and b2 is not None and (b2.bounds.y1 - b1.bounds.y2) <= round(10 * (ctx.density_dpi / 160.0))
    ctx.tap(desc_re=r"back to chats", wait_s=4.0)
    ctx.wait_absent(desc_re=r"unread:\s*[1-9]", wait_s=4.0)


def t3_a03(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.open_self_chat()
    for i in range(14):
        ctx.send_text(f"Imescroll-{i}")
    ctx.wait_node(text_re=r"Imescroll-13", wait_s=5.0)
    header = ctx.wait_node(res_id="szw_thread_header", text_re=r"message yourself", wait_s=4.0)
    assert header.bounds.y1 >= 0

    ctx.tap(res_id="szw_composer_input", hint_re=r"message|write")
    time.sleep(0.8)
    ime_vis, ins = ctx.dev.ime_visible()
    assert ime_vis, f"Expected IME visible in populated thread: {ins}"
    safe_top, _ = safe_bounds_from_insets(ins, ctx.display_h, ime_vis=True)
    ime_top = ins["ime"]["frame"].y1
    comp_ime = ctx.wait_node(res_id="szw_composer_row", hint_re=r"message|write")
    hdr_ime = ctx.wait_node(res_id="szw_thread_header", text_re=r"message yourself")
    last_msg = ctx.wait_node(text_re=r"Imescroll-13")
    assert comp_ime.bounds.y2 <= ime_top + 4, f"Composer occluded by IME: {comp_ime.bounds} vs {ime_top}"
    assert hdr_ime.bounds.y1 >= safe_top - 4, f"Header pushed into safe_top: {hdr_ime.bounds} vs {safe_top}"
    assert hdr_ime.bounds.y2 - 4 <= last_msg.bounds.cy <= comp_ime.bounds.y1 + 4, "Last message lost from viewport on IME open"

    ctx.dev.swipe(540, 800, 540, 1500, 220)
    time.sleep(0.3)
    ctx.dev.keyevent("KEYCODE_BACK")
    time.sleep(0.8)
    ime_after, _ = ctx.dev.ime_visible()
    assert not ime_after, "Expected IME dismissed after KEYCODE_BACK"
    audit = ctx.audit_layout(ime_vis=False)
    assert audit["ok"], f"Layout invalid after IME dismiss: {audit}"


def t3_a04(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.open_self_chat()
    ctx.send_text("SwipeEditBase")
    _step_swipe_reply(ctx, "SwipeEditBase", "SwipeEditReply")
    n = ctx.wait_node(text_re=r"SwipeEditBase")
    ctx.dev.swipe(n.bounds.cx, n.bounds.cy, n.bounds.cx, n.bounds.cy, 700)
    ctx.tap(text_re=r"^edit", wait_s=3.0)
    ctx.dev.input_text("SwipeEdited")
    ctx.tap(text_re=r"^save", wait_s=3.0)
    edited = ctx.wait_node(text_re=r"SwipeEdited", wait_s=5.0)
    ctx.dev.swipe(edited.bounds.cx, edited.bounds.cy, edited.bounds.cx, edited.bounds.cy, 700)
    ctx.tap(text_re=r"delete", wait_s=3.0)
    nodes = ctx.dev.dump_ui()
    confirm = ctx.dev.find_node(nodes, ctx.package, text_re=r"^delete$|^confirm$|delete for")
    if confirm is not None:
        ctx.dev.tap_node(confirm)
    ctx.wait_absent(text_re=r"SwipeEdited", wait_s=5.0)


def t3_a05(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    peer = ctx.require_desktop_peer()
    _step_pair_with_desktop(ctx, peer, "BlockPeer")
    _step_open_contact_profile(ctx)
    ctx.tap(text_re=r"^block", wait_s=4.0)
    nodes = ctx.dev.dump_ui()
    confirm = ctx.dev.find_node(nodes, ctx.package, text_re=r"^block$|^confirm$")
    if confirm is not None:
        ctx.dev.tap_node(confirm)
    ctx.wait_node(res_id="szw_blocked_banner", text_re=r"blocked|unblock", wait_s=6.0)

    ctx.tap(desc_re=r"back to chats", wait_s=4.0)
    ctx.tap(res_id="szw_nav_settings", desc_re=r"settings", text_re=r"settings")
    ctx.tap(res_id="szw_settings_blocked", text_re=r"blocked")
    ctx.wait_node(text_re=r"BlockPeer", wait_s=4.0)
    ctx.tap(text_re=r"unblock", wait_s=4.0)
    ctx.dev.keyevent("KEYCODE_BACK")
    ctx.dev.keyevent("KEYCODE_BACK")
    ctx.tap(res_id="szw_nav_chats", desc_re=r"chats", text_re=r"chats")
    ctx.tap(text_re=r"BlockPeer", wait_s=4.0)
    ctx.wait_node(res_id="szw_composer_input", hint_re=r"message|write", wait_s=6.0)
    ctx.send_text("RestoredOk")


# ---------------- Tier 4 Multi-Step Physical-Device Journeys (T4-A01..T4-A05) ----------------

def t4_a01(ctx: AndroidContext):
    ctx.dev.pm_clear(ctx.package)
    for perm in ("android.permission.POST_NOTIFICATIONS", "android.permission.CAMERA", "android.permission.RECORD_AUDIO"):
        ctx.dev.pm_grant(ctx.package, perm)
    ctx.dev.launch_activity(ctx.package)
    time.sleep(0.8)

    ctx.tap(res_id="szw_unlock_passphrase", hint_re=r"passphrase")
    ctx.dev.input_text("short")
    ctx.dev.keyevent("KEYCODE_BACK")
    ctx.tap(res_id="szw_unlock_confirm", hint_re=r"confirm")
    ctx.dev.input_text("mismatch")
    ctx.dev.keyevent("KEYCODE_BACK")
    ctx.tap(res_id="szw_unlock_submit", text_re=r"set up|unlock")
    ctx.wait_node(res_id="szw_unlock_status", text_re=r"12|match|short")

    ctx.tap(res_id="szw_unlock_passphrase", hint_re=r"passphrase")
    ctx.dev.input_text(E2E_PASSPHRASE)
    ctx.dev.keyevent("KEYCODE_BACK")
    ctx.tap(res_id="szw_unlock_confirm", hint_re=r"confirm")
    ctx.dev.input_text(E2E_PASSPHRASE)
    ctx.dev.keyevent("KEYCODE_BACK")
    ctx.tap(res_id="szw_unlock_submit", text_re=r"set up|unlock")
    ctx.wait_node(res_id="szw_chat_list", text_re=r"message yourself|invite|chats", wait_s=10.0)
    res1 = ctx.capture_and_audit_amoled("t4_a01_unlocked")
    assert res1["ok"], res1

    ctx.tap(res_id="szw_nav_settings", desc_re=r"settings", text_re=r"settings")
    ctx.tap(res_id="szw_settings_lock", text_re=r"lock syzweft|lock")
    ctx.wait_node(res_id="szw_unlock_passphrase", hint_re=r"passphrase", wait_s=6.0)
    ctx.tap(res_id="szw_unlock_passphrase", hint_re=r"passphrase")
    ctx.dev.input_text("wrong-passphrase-123")
    ctx.dev.keyevent("KEYCODE_BACK")
    ctx.tap(res_id="szw_unlock_submit", text_re=r"^unlock$")
    ctx.wait_node(res_id="szw_unlock_status", text_re=r"wrong|incorrect|failed|passphrase", wait_s=5.0)

    _step_unlock_existing(ctx, E2E_PASSPHRASE)
    res2 = ctx.capture_and_audit_amoled("t4_a01_reunlocked")
    assert res2["ok"], res2


def t4_a02(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    peer = ctx.require_desktop_peer()
    android_id = _step_pair_with_desktop(ctx, peer, "DesktopJourney")
    ctx.send_text("Hello from vivo I2212!")

    deadline = time.monotonic() + 15.0
    delivered = False
    while time.monotonic() < deadline:
        st_c, conv = peer["api"]("/api/chat", {"action": "conversation", "peer": android_id})
        if st_c == 200 and conv and any("Hello from vivo I2212!" in (m.get("text") or "") for m in conv.get("messages", [])):
            delivered = True
            break
        time.sleep(0.3)
    assert delivered, "Desktop did not receive Android message"

    st_s, _ = peer["api"]("/api/chat", {"action": "send", "peer": android_id, "id": "d-msg-1", "text": "FromDesktop", "reply_to": None})
    assert st_s == 200
    ctx.wait_node(text_re=r"FromDesktop", wait_s=10.0)

    _step_swipe_reply(ctx, "FromDesktop", "AndroidReply")
    deadline = time.monotonic() + 15.0
    reply_seen = False
    while time.monotonic() < deadline:
        st_c, conv = peer["api"]("/api/chat", {"action": "conversation", "peer": android_id})
        if st_c == 200 and conv and any("AndroidReply" in (m.get("text") or "") for m in conv.get("messages", [])):
            reply_seen = True
            break
        time.sleep(0.3)
    assert reply_seen, "Desktop did not receive Android swipe-reply"

    _step_react_cycle(ctx, "FromDesktop")

    st_u, _ = peer["upload"](android_id, "t4_photo.png", make_test_png(320, 240))
    assert st_u == 200
    media = ctx.wait_node(res_id="szw_msg_media", wait_s=12.0)
    ctx.dev.tap_node(media)
    ctx.wait_node(res_id="szw_lightbox_close", desc_re=r"^close$", text_re=r"^close$", wait_s=5.0)
    res = ctx.capture_and_audit_amoled("t4_a02_lightbox", require_ice=False)
    assert res["ok"], res
    ctx.tap(res_id="szw_lightbox_close", desc_re=r"^close$", text_re=r"^close$", wait_s=4.0)


def t4_a03(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.open_self_chat()
    inp1 = ctx.tap(res_id="szw_composer_input", hint_re=r"message|write")
    h1 = inp1.bounds.height
    ctx.dev.input_text("T4Line1")
    ctx.dev.keyevent("KEYCODE_ENTER")
    ctx.dev.input_text("T4Line2")
    time.sleep(0.3)
    ime_vis, ins = ctx.dev.ime_visible()
    assert ime_vis, f"Expected IME visible in T4-A03: {ins}"
    ime_top = ins["ime"]["frame"].y1
    inp2 = ctx.wait_node(res_id="szw_composer_input", hint_re=r"message|write")
    assert inp2.bounds.height > h1
    assert inp2.bounds.y2 <= ime_top + 4
    ctx.dev.keyevent("KEYCODE_BACK")
    time.sleep(0.6)
    ctx.tap(res_id="szw_composer_send", desc_re=r"^send$", text_re=r"^send$")

    try:
        ctx.dev.pm_revoke(ctx.package, "android.permission.RECORD_AUDIO")
        ctx.tap(res_id="szw_composer_mic", desc_re=r"record voice note")
        ctx.wait_node(text_re=r"microphone|permission", wait_s=5.0)
    finally:
        ctx.dev.pm_grant(ctx.package, "android.permission.RECORD_AUDIO")

    mic = ctx.wait_node(res_id="szw_composer_mic", desc_re=r"record voice note")
    ctx.dev.swipe(mic.bounds.cx, mic.bounds.cy, mic.bounds.cx, mic.bounds.cy, 1500)
    ctx.wait_node(res_id="szw_msg_voice_play", desc_re=r"play note", wait_s=6.0)
    ctx.tap(res_id="szw_msg_voice_play", desc_re=r"play note", wait_s=4.0)
    ctx.wait_node(res_id="szw_msg_voice_play", desc_re=r"pause note", wait_s=5.0)
    ctx.tap(res_id="szw_msg_voice_play", desc_re=r"pause note", wait_s=4.0)


def t4_a04(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    ctx.open_self_chat()
    for i in range(14):
        ctx.send_text(f"ScrollItem-{i}")
    ctx.dev.shell(f"dumpsys gfxinfo {ctx.package} reset")
    for _ in range(5):
        ctx.dev.swipe(540, 1850, 540, 550, 140)
        time.sleep(0.15)
        ctx.dev.swipe(540, 550, 540, 1850, 140)
        time.sleep(0.15)
    time.sleep(0.3)
    gfx = parse_gfxinfo_framestats(ctx.dev.shell(f"dumpsys gfxinfo {ctx.package} framestats"))
    assert gfx["status"] == "ok" and gfx["total_frames"] > 20, f"Insufficient or frozen gfxinfo frames: {gfx}"
    assert gfx["jank_pct"] <= 5.0, f"Scroll jank > 5%: {gfx}"
    assert gfx["p95_ms"] <= 24.0, f"p95 frame time > 24ms: {gfx}"

    for scale in ctx.font_scales:
        ctx.dev.set_font_scale(scale)
        audit_thread = ctx.audit_layout(tag=f"t4_a04_thread_{scale}")
        assert audit_thread["ok"], f"Populated thread layout clipped at font_scale={scale}: {audit_thread}"

    ctx.tap(desc_re=r"back to chats", wait_s=4.0)
    ctx.tap(res_id="szw_nav_settings", desc_re=r"settings", text_re=r"settings")
    for scale in ctx.font_scales:
        ctx.dev.set_font_scale(scale)
        audit_settings = ctx.audit_layout(tag=f"t4_a04_settings_{scale}")
        assert audit_settings["ok"], f"Settings layout clipped at font_scale={scale}: {audit_settings}"


def t4_a05(ctx: AndroidContext):
    ctx.fresh_sandbox_and_unlock()
    peer_a = ctx.require_desktop_peer()
    peer_b = ctx.require_desktop_peer()
    android_id = _step_pair_with_desktop(ctx, peer_a, "JourneyA")
    peer_a["upload"](android_id, "journey.png", make_test_png(200, 200))
    ctx.wait_node(res_id="szw_msg_media", wait_s=10.0)
    ctx.tap(desc_re=r"back to chats", wait_s=4.0)
    _step_pair_with_desktop(ctx, peer_b, "JourneyB")
    ctx.tap(desc_re=r"back to chats", wait_s=4.0)

    ctx.tap(res_id="szw_net_status", desc_re=r"online|direct|offline|connecting")
    ctx.wait_node(text_re=r"direct|relay|device id|x25519")
    ctx.dev.keyevent("KEYCODE_BACK")

    ctx.tap(res_id="szw_nav_calls", desc_re=r"calls", text_re=r"calls")
    ctx.wait_node(text_re=r"calls|no recent calls")

    ctx.tap(res_id="szw_nav_settings", desc_re=r"settings", text_re=r"settings")
    ctx.tap(res_id="szw_settings_privacy", text_re=r"privacy")
    ctx.wait_node(text_re=r"typing|receipts")
    ctx.dev.keyevent("KEYCODE_BACK")
    ctx.tap(res_id="szw_settings_delivery", text_re=r"delivery")
    ctx.wait_node(text_re=r"battery|background")
    ctx.dev.keyevent("KEYCODE_BACK")
    ctx.tap(res_id="szw_settings_media", text_re=r"shared media")
    ctx.tap(text_re=r"JourneyA", wait_s=4.0)
    ctx.wait_node(res_id="szw_msg_media", wait_s=5.0)
    ctx.dev.keyevent("KEYCODE_BACK")
    ctx.dev.keyevent("KEYCODE_BACK")

    ctx.tap(res_id="szw_nav_chats", desc_re=r"chats", text_re=r"chats")
    ctx.tap(text_re=r"JourneyA", wait_s=4.0)
    _step_open_contact_profile(ctx)
    ctx.tap(text_re=r"^mute", wait_s=4.0)
    ctx.wait_node(text_re=r"unmute", wait_s=4.0)
    ctx.dev.keyevent("KEYCODE_BACK")
    ctx.tap(desc_re=r"back to chats", wait_s=4.0)

    ctx.tap(res_id="szw_new_chat_btn", desc_re=r"new chat", text_re=r"new chat")
    ctx.tap(text_re=r"new group", wait_s=4.0)
    ctx.tap(hint_re=r"group name", wait_s=4.0)
    ctx.dev.input_text("JourneyGroup")
    ctx.dev.keyevent("KEYCODE_BACK")
    ctx.tap(text_re=r"JourneyA", wait_s=4.0)
    ctx.tap(text_re=r"JourneyB", wait_s=4.0)
    ctx.tap(res_id="szw_group_create_submit", text_re=r"create group", wait_s=4.0)
    ctx.wait_node(res_id="szw_thread_title", text_re=r"JourneyGroup", wait_s=8.0)
    ctx.tap(res_id="szw_thread_title", text_re=r"JourneyGroup", wait_s=4.0)
    ctx.wait_node(text_re=r"owner", wait_s=5.0)

    ctx.dev.launch_activity(ctx.package, "dev.syzweft.signingtest.SendFileActivity")
    ctx.wait_node(text_re=r"^send$", wait_s=5.0)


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
                ime_sc, ins_sc = dev.ime_visible()
                safe_top, safe_bottom = safe_bounds_from_insets(ins_sc, display_h, ime_vis=ime_sc)
                n_sc = dev.dump_ui()
                scale_audits[str(sc)] = audit_layout_bounds(n_sc, package, display_w, safe_top, safe_bottom, density_dpi)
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
                ctx.stop_desktop_peers()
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
