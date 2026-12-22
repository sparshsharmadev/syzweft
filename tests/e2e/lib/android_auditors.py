"""ADB device controller, API 36 parsers, safety guardrails, and PIL AMOLED/layout auditors."""

from dataclasses import dataclass
import io
import re
import subprocess
import time
import xml.etree.ElementTree as ET
from PIL import Image

PROTECTED_PACKAGES = frozenset({"dev.syzweft.preview", "dev.syzweft.signingtest"})


class SafetyError(RuntimeError):
    """Raised when an operation attempts to mutate a protected package or user data."""


@dataclass
class Rect:
    x1: int
    y1: int
    x2: int
    y2: int

    @property
    def width(self) -> int:
        return max(0, self.x2 - self.x1)

    @property
    def height(self) -> int:
        return max(0, self.y2 - self.y1)

    @property
    def cx(self) -> int:
        return (self.x1 + self.x2) // 2

    @property
    def cy(self) -> int:
        return (self.y1 + self.y2) // 2


@dataclass
class UiNode:
    package: str
    cls: str
    res_id: str
    text: str
    hint: str
    content_desc: str
    clickable: bool
    scrollable: bool
    enabled: bool
    checked: bool
    bounds: Rect


def parse_bounds(raw: str) -> Rect:
    m = re.match(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]", raw or "")
    if not m:
        return Rect(0, 0, 0, 0)
    return Rect(int(m.group(1)), int(m.group(2)), int(m.group(3)), int(m.group(4)))


def parse_uiautomator_xml(raw_output: str) -> list[UiNode]:
    end_idx = raw_output.find("</hierarchy>")
    if end_idx == -1:
        raise ValueError("Missing </hierarchy> in uiautomator dump output")
    start_idx = raw_output.find("<?xml")
    if start_idx == -1:
        start_idx = raw_output.find("<hierarchy")
    if start_idx == -1:
        raise ValueError("Missing XML start tag in uiautomator dump output")
    xml_str = raw_output[start_idx : end_idx + len("</hierarchy>")]
    root = ET.fromstring(xml_str)
    nodes = []
    for elem in root.iter("node"):
        nodes.append(
            UiNode(
                package=elem.attrib.get("package", ""),
                cls=elem.attrib.get("class", ""),
                res_id=elem.attrib.get("resource-id", ""),
                text=elem.attrib.get("text", ""),
                hint=elem.attrib.get("hint", ""),
                content_desc=elem.attrib.get("content-desc", ""),
                clickable=elem.attrib.get("clickable") == "true",
                scrollable=elem.attrib.get("scrollable") == "true",
                enabled=elem.attrib.get("enabled") == "true",
                checked=elem.attrib.get("checked") == "true",
                bounds=parse_bounds(elem.attrib.get("bounds", "")),
            )
        )
    return nodes


def parse_insets_state(dumpsys_window_displays: str) -> dict:
    insets = {}
    pattern = re.compile(
        r"InsetsSource\s+id=\S+\s+type=(\w+)\s+frame=\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\].*?visible=(true|false)"
    )
    for m in pattern.finditer(dumpsys_window_displays):
        itype = m.group(1)
        rect = Rect(int(m.group(2)), int(m.group(3)), int(m.group(4)), int(m.group(5)))
        visible = m.group(6) == "true"
        insets[itype] = {"frame": rect, "visible": visible}
    return insets


def is_ime_visible(dumpsys_input_method: str, insets: dict) -> bool:
    # Vivo OEM quirk: mIsInputViewShown can be true while hidden; require BOTH mInputShown=true AND InsetsSource ime visible=true.
    m_shown = bool(re.search(r"\bmInputShown=true\b", dumpsys_input_method))
    ime_inset = insets.get("ime")
    inset_vis = bool(ime_inset and ime_inset["visible"] and ime_inset["frame"].height > 0)
    return m_shown and inset_vis


def safe_bounds_from_insets(insets: dict, display_h: int, ime_vis: bool = False) -> tuple[int, int]:
    status_bottom = insets.get("statusBars", {}).get("frame", Rect(0, 0, 0, 0)).y2
    cutout_bottom = insets.get("displayCutout", {}).get("frame", Rect(0, 0, 0, 0)).y2
    nav_top = insets.get("navigationBars", {}).get("frame", Rect(0, display_h, 0, display_h)).y1 or display_h
    ime_top = insets.get("ime", {}).get("frame", Rect(0, display_h, 0, display_h)).y1 if ime_vis else display_h

    safe_top = max(0, status_bottom, cutout_bottom)
    safe_bottom = min(display_h, nav_top, ime_top if ime_vis and ime_top > safe_top else display_h)
    if safe_bottom <= safe_top:
        return 0, display_h
    return safe_top, safe_bottom


def parse_gfxinfo_framestats(raw: str) -> dict:
    if "has been frozen" in raw:
        return {"status": "frozen", "total_frames": 0, "janky_frames": 0, "jank_pct": 0.0, "p95_ms": 0.0}

    total_m = re.search(r"Total frames rendered:\s*(\d+)", raw)
    janky_m = re.search(r"Janky frames:\s*(\d+)\s*\(([\d.]+)%\)", raw)
    p95_m = re.search(r"95th percentile:\s*(\d+)ms", raw)

    total_summary = int(total_m.group(1)) if total_m else 0
    janky_summary = int(janky_m.group(1)) if janky_m else 0
    jank_pct_summary = float(janky_m.group(2)) if janky_m else 0.0
    p95_summary = float(p95_m.group(1)) if p95_m else 0.0

    frame_times = []
    missed = 0
    in_csv = False
    for line in raw.splitlines():
        line = line.strip()
        if line == "---PROFILEDATA---":
            in_csv = True
            continue
        if not in_csv:
            continue
        if line.startswith("Flags,"):
            continue
        if not line or line.startswith("---"):
            if frame_times:
                break
            continue
        cols = [c for c in line.split(",") if c != ""]
        if len(cols) < 18:
            continue
        try:
            flags = int(cols[0])
            intended_vsync = int(cols[2])
            frame_deadline = int(cols[9])
            frame_interval = int(cols[11])
            frame_completed = int(cols[17])
        except ValueError:
            continue
        if (flags & ~0x3) != 0:
            continue
        if frame_completed <= intended_vsync or (frame_completed - intended_vsync) > 30_000_000_000:
            continue
        ft_ms = (frame_completed - intended_vsync) / 1e6
        frame_times.append(ft_ms)
        if frame_deadline > 0:
            if frame_completed > frame_deadline:
                missed += 1
        elif frame_interval > 0 and (frame_completed - intended_vsync) > frame_interval:
            missed += 1

    if frame_times:
        sorted_ft = sorted(frame_times)
        n = len(sorted_ft)
        p50 = sorted_ft[int(0.50 * (n - 1))]
        p95 = sorted_ft[int(0.95 * (n - 1))]
        p99 = sorted_ft[int(0.99 * (n - 1))]
        jank_pct = (100.0 * missed / n) if n else 0.0
    else:
        p50 = 0.0
        p95 = p95_summary
        p99 = p95_summary
        jank_pct = jank_pct_summary

    return {
        "status": "ok",
        "total_frames": max(total_summary, len(frame_times)),
        "csv_frames": len(frame_times),
        "janky_frames": max(janky_summary, missed),
        "jank_pct": round(max(jank_pct, jank_pct_summary) if total_summary else jank_pct, 2),
        "p50_ms": round(p50, 2),
        "p95_ms": round(max(p95, p95_summary), 2),
        "p99_ms": round(p99, 2),
    }


def audit_amoled_pixels(
    png_bytes: bytes,
    insets: dict,
    ime_vis: bool = False,
    exclude_rects: list[Rect] | None = None,
    require_ice: bool = True,
) -> dict:
    img = Image.open(io.BytesIO(png_bytes)).convert("RGB")
    w, h = img.size

    safe_top, safe_bottom = safe_bounds_from_insets(insets, h, ime_vis=ime_vis)

    px = img.load()
    total = 0
    pure_black = 0
    light_leak = 0
    ice_hits = 0
    indigo_hits = 0
    lums = []
    excludes = exclude_rects or []

    for y in range(safe_top, safe_bottom, 2):
        for x in range(0, w, 2):
            if any(r.x1 <= x <= r.x2 and r.y1 <= y <= r.y2 for r in excludes):
                continue
            r, g, b = px[x, y]
            total += 1
            lum = 0.2126 * r + 0.7152 * g + 0.0722 * b
            lums.append(lum)
            if r <= 3 and g <= 3 and b <= 3:
                pure_black += 1
            if b >= 248 and b > g > r and (215 <= r <= 230 and g >= 225 or 174 <= r <= 186 and 198 <= g <= 210):
                ice_hits += 1
            elif b >= 140 and (b - r) >= 40 and b > g + 55:
                indigo_hits += 1
            elif lum > 210:
                light_leak += 1

    lums.sort()
    median_lum = lums[len(lums) // 2] if lums else 0.0
    black_ratio = pure_black / total if total else 0.0
    light_ratio = light_leak / total if total else 0.0
    indigo_ratio = indigo_hits / total if total else 0.0

    violations = []
    if black_ratio < 0.45:
        violations.append(f"AMOLED #000000 ratio {black_ratio:.3f} < 0.45")
    if median_lum > 18.0:
        violations.append(f"Median luminance {median_lum:.1f} > 18.0")
    if light_ratio >= 0.04:
        violations.append(f"Light-mode leak ratio {light_ratio:.3f} >= 0.04")
    if indigo_ratio >= 0.0005:
        violations.append(f"Legacy indigo leak ratio {indigo_ratio:.5f} >= 0.0005")
    if require_ice and ice_hits == 0:
        violations.append("No ice accent pixels detected")

    return {
        "ok": len(violations) == 0,
        "violations": violations,
        "safe_crop": [0, safe_top, w, safe_bottom],
        "sampled_pixels": total,
        "black_ratio": round(black_ratio, 4),
        "median_luminance": round(median_lum, 2),
        "light_leak_ratio": round(light_ratio, 4),
        "ice_hits": ice_hits,
        "indigo_ratio": round(indigo_ratio, 5),
    }


def audit_layout_bounds(
    nodes: list[UiNode],
    package: str,
    display_w: int,
    safe_top: int,
    safe_bottom: int,
    density_dpi: int,
    ignore_small_ids: tuple[str, ...] = (),
) -> dict:
    scale = density_dpi / 160.0
    min_touch_px = round(44 * scale)
    clipped = []
    small_targets = []
    zero_text = []

    for n in nodes:
        if n.package != package:
            continue
        b = n.bounds
        if b.width == 0 and b.height == 0:
            if n.text.strip():
                zero_text.append(n.text[:40])
            continue
        if b.x1 < -2 or b.x2 > display_w + 2 or b.y1 < safe_top - 6 or b.y2 > safe_bottom + 6:
            # Skip scrollable off-screen list items partially scrolled off top/bottom edge
            if not ("ListView" in n.cls or "ScrollView" in n.cls or "RecyclerView" in n.cls):
                clipped.append({"id": n.res_id, "text": n.text[:30], "bounds": [b.x1, b.y1, b.x2, b.y2]})
        if n.clickable and n.enabled and min(b.width, b.height) < min_touch_px:
            if b.width > 0 and b.height > 0 and not any(n.res_id.endswith(suffix) for suffix in ignore_small_ids):
                small_targets.append({"id": n.res_id, "desc": n.content_desc[:30], "size": [b.width, b.height], "min_px": min_touch_px})
        if "TextView" in n.cls and n.text.strip() and (b.height <= 0 or b.width <= 0):
            zero_text.append(n.text[:40])

    return {
        "ok": len(clipped) == 0 and len(zero_text) == 0 and len(small_targets) == 0,
        "clipped_count": len(clipped),
        "small_touch_target_count": len(small_targets),
        "clipped": clipped[:10],
        "small_touch_targets": small_targets[:10],
        "zero_text": zero_text[:10],
    }


class AdbDevice:
    def __init__(self, adb_bin: str, serial: str):
        self.adb_bin = adb_bin
        self.serial = serial

    @staticmethod
    def assert_mutable_package(package: str, op: str):
        if package in PROTECTED_PACKAGES:
            raise SafetyError(f"REFUSED destructive/mutating operation '{op}' on protected package '{package}'")

    def run(self, *args: str, check: bool = True, timeout: int = 30, text: bool = True):
        cmd = [self.adb_bin, *([] if self.serial == "auto" else ["-s", self.serial]), *args]
        return subprocess.run(cmd, capture_output=True, text=text, check=check, timeout=timeout)

    def shell(self, cmd_str: str, check: bool = True, timeout: int = 30) -> str:
        return self.run("shell", cmd_str, check=check, timeout=timeout, text=True).stdout

    def exec_out_bytes(self, *args: str, timeout: int = 30) -> bytes:
        res = self.run("exec-out", *args, check=True, timeout=timeout, text=False)
        return res.stdout

    def dump_ui(self) -> list[UiNode]:
        raw = self.exec_out_bytes("uiautomator", "dump", "/dev/tty").decode("utf-8", errors="replace")
        return parse_uiautomator_xml(raw)

    def screencap_png(self) -> bytes:
        data = self.exec_out_bytes("screencap", "-p")
        if not data.startswith(b"\x89PNG\r\n\x1a\n"):
            raise RuntimeError(f"Invalid PNG header from screencap: {data[:16]!r}")
        return data

    def insets(self) -> dict:
        return parse_insets_state(self.shell("dumpsys window displays"))

    def ime_visible(self) -> tuple[bool, dict]:
        ins = self.insets()
        im = self.shell("dumpsys input_method")
        return is_ime_visible(im, ins), ins

    def check_unlocked_awake(self) -> tuple[bool, str]:
        power = self.shell("dumpsys power")
        trust = self.shell("dumpsys trust")
        win = self.shell("dumpsys window")
        awake = "mWakefulness=Awake" in power
        locked = "deviceLocked=1" in trust or "isKeyguardLocked=true" in win
        if not awake or locked:
            return False, f"Device {self.serial} is locked or asleep (awake={awake}, locked={locked}); unlock screen and keep awake before running probe/full"
        return True, "ok"

    def get_font_scale(self) -> float:
        raw = self.shell("settings get system font_scale").strip()
        try:
            return float(raw)
        except ValueError:
            return 0.85

    def set_font_scale(self, scale: float):
        self.shell(f"settings put system font_scale {scale}")
        time.sleep(0.5)

    def pm_clear(self, package: str):
        self.assert_mutable_package(package, "pm clear")
        self.shell(f"pm clear {package}")

    def pm_uninstall(self, package: str):
        self.assert_mutable_package(package, "pm uninstall")
        self.shell(f"pm uninstall {package}", check=False)

    def am_force_stop(self, package: str):
        self.assert_mutable_package(package, "am force-stop")
        self.shell(f"am force-stop {package}")

    def pm_grant(self, package: str, permission: str):
        self.assert_mutable_package(package, f"pm grant {permission}")
        self.shell(f"pm grant {package} {permission}", check=False)

    def pm_revoke(self, package: str, permission: str):
        self.assert_mutable_package(package, f"pm revoke {permission}")
        self.shell(f"pm revoke {package} {permission}", check=False)

    def launch_activity(self, package: str, activity: str = "dev.syzweft.signingtest.ChatActivity"):
        self.shell(f"am start -W -n {package}/{activity}")

    def tap_node(self, node: UiNode):
        self.shell(f"input tap {node.bounds.cx} {node.bounds.cy}")

    def swipe(self, x1: int, y1: int, x2: int, y2: int, duration_ms: int = 200):
        self.shell(f"input swipe {x1} {y1} {x2} {y2} {duration_ms}")

    def input_text(self, text: str):
        escaped = text.replace(" ", "%s").replace('"', '\\"').replace("'", "\\'")
        self.shell(f'input text "{escaped}"')

    def keyevent(self, code: str):
        self.shell(f"input keyevent {code}")

    def find_node(
        self,
        nodes: list[UiNode],
        package: str,
        *,
        res_id: str | None = None,
        desc_re: str | None = None,
        text_re: str | None = None,
        hint_re: str | None = None,
        cls_substr: str | None = None,
        clickable: bool | None = None,
    ) -> UiNode | None:
        # Priority 1: exact resource-id (<pkg>:id/<name>)
        if res_id:
            full_id = f"{package}:id/{res_id}"
            for n in nodes:
                if n.res_id == full_id:
                    return n
        # Priority 2: content-desc
        if desc_re:
            rx = re.compile(desc_re, re.IGNORECASE)
            for n in nodes:
                if n.package == package and n.content_desc and rx.search(n.content_desc):
                    return n
        # Priority 3: text / hint
        if text_re:
            rx = re.compile(text_re, re.IGNORECASE)
            for n in nodes:
                if n.package == package and n.text and rx.search(n.text):
                    return n
        if hint_re:
            rx = re.compile(hint_re, re.IGNORECASE)
            for n in nodes:
                if n.package == package and n.hint and rx.search(n.hint):
                    return n
        # Priority 4: semantic class + clickable fallback
        if cls_substr:
            for n in nodes:
                if n.package == package and cls_substr in n.cls and (clickable is None or n.clickable == clickable):
                    return n
        return None
