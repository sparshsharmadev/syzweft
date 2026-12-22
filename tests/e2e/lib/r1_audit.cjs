"use strict";

/**
 * Automated R1-R5 Design System & Visual Polish Auditors for Playwright pages.
 */

const FORBIDDEN_INDIGO_OR_LEGACY = [
  "#5e6ad2",
  "#8c96ff",
  "#4f46e5",
  "#4a55c8",
  "#5662d6",
  "#6d79e3",
  "#ff3b9a",
  "#ffb829",
  "rgb(94, 106, 210)",
  "rgb(140, 150, 255)",
  "rgb(79, 70, 229)",
  "rgb(74, 85, 200)",
  "rgb(255, 59, 154)",
  "rgb(255, 184, 41)",
];

const REACTION_EMOJIS = new Set(["👍", "❤️", "😂", "😮", "😢", "🙏"]);
const RAW_GLYPH_CHROME = ["×", "›", "▸", "◷", "✓✓", "♫", "▶", "Ⅱ", "⋯", "←"];

async function auditAestheticR1(page, options = {}) {
  const { checkBubbleGrouping = false, expectIce = true } = options;

  return page.evaluate(
    ({ forbiddenTokens, rawGlyphs, reactionEmojis, checkBubbleGrouping, expectIce }) => {
      const violations = [];
      const metrics = {};

      const isVisible = (el) => {
        if (!el || !(el instanceof Element)) return false;
        const cs = getComputedStyle(el);
        if (cs.display === "none" || cs.visibility === "hidden" || parseFloat(cs.opacity) === 0) return false;
        const r = el.getBoundingClientRect();
        return r.width > 0 && r.height > 0;
      };

      const parseRgb = (str) => {
        if (!str) return null;
        const m = str.match(/rgba?\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)(?:\s*,\s*([\d.]+))?\s*\)/i);
        if (!m) return null;
        return {
          r: Number(m[1]),
          g: Number(m[2]),
          b: Number(m[3]),
          a: m[4] === undefined ? 1 : Number(m[4]),
        };
      };

      const isIce = (rgb) =>
        Boolean(
          rgb &&
            rgb.a > 0.2 &&
            rgb.b >= 248 && rgb.g > rgb.r && rgb.b > rgb.g &&
            ((rgb.r >= 215 && rgb.r <= 230 && rgb.g >= 225) ||
             (rgb.r >= 174 && rgb.r <= 186 && rgb.g >= 198 && rgb.g <= 210))
        );

      // 1. Root & primary shell background must be pure AMOLED #000000
      const bodyBg = getComputedStyle(document.body).backgroundColor;
      const htmlBg = getComputedStyle(document.documentElement).backgroundColor;
      const shell = document.querySelector('[data-testid="app-shell"], .app-shell, main');
      const shellBg = shell ? getComputedStyle(shell).backgroundColor : bodyBg;
      metrics.bodyBg = bodyBg;
      metrics.shellBg = shellBg;

      if (bodyBg !== "rgb(0, 0, 0)" && htmlBg !== "rgb(0, 0, 0)") {
        violations.push(`Root background is not #000000 AMOLED (html=${htmlBg}, body=${bodyBg})`);
      }
      if (shell && shellBg !== "rgb(0, 0, 0)" && shellBg !== "rgba(0, 0, 0, 0)") {
        violations.push(`App shell background is not #000000 AMOLED (shell=${shellBg})`);
      }
      if (document.documentElement.getAttribute("data-theme") === "light") {
        violations.push('html[data-theme="light"] is present (must be dark-only)');
      }

      // 2. Zero light-mode toggle controls
      const themeToggles = [
        ...document.querySelectorAll('#theme-btn, #unlock-theme-btn, .theme-toggle, [data-testid="theme-toggle"]'),
        ...[...document.querySelectorAll("button, [role='button']")].filter((b) =>
          /^(toggle theme|switch theme|light mode|dark mode)$/i.test(
            (b.getAttribute("aria-label") || b.textContent || "").trim()
          )
        ),
      ];
      const visibleToggles = [...new Set(themeToggles)].filter(isVisible);
      metrics.lightToggleCount = visibleToggles.length;
      if (visibleToggles.length > 0) {
        violations.push(`Found ${visibleToggles.length} light-mode/theme toggle control(s)`);
      }

      // 3. Scan stylesheets & computed colors for forbidden legacy indigo/pink/yellow tokens
      const foundForbidden = new Set();
      for (const sheet of document.styleSheets) {
        try {
          for (const rule of sheet.cssRules || []) {
            const cssText = (rule.cssText || "").toLowerCase();
            for (const tok of forbiddenTokens) {
              if (cssText.includes(tok)) foundForbidden.add(tok);
            }
          }
        } catch {
          // ignore cross-origin sheets if any
        }
      }
      let iceHits = 0;
      const allVisible = [...document.querySelectorAll("*")].filter(isVisible);
      for (const el of allVisible) {
        const cs = getComputedStyle(el);
        for (const prop of ["color", "backgroundColor", "borderTopColor", "outlineColor"]) {
          const val = (cs[prop] || "").toLowerCase();
          for (const tok of forbiddenTokens) {
            if (val.includes(tok)) foundForbidden.add(tok);
          }
          const rgb = parseRgb(val);
          if (isIce(rgb)) iceHits++;
        }
      }
      metrics.forbiddenTokens = [...foundForbidden];
      metrics.iceHits = iceHits;
      if (foundForbidden.size > 0) {
        violations.push(`Forbidden legacy tokens found: ${[...foundForbidden].join(", ")}`);
      }
      if (expectIce && iceHits === 0) {
        violations.push("No ice accent color detected on visible controls/tokens");
      }

      // 4. Keep effects off large black planes. Only local controls and raised surfaces use highlights.
      const surfaceSelectors = [
        '[data-testid="app-shell"]',
        '[data-testid="nav-rail"]',
        '[data-testid="unlock-screen"]',
        '[data-testid="chat-list"]',
        '[data-testid="chat-row"]',
        '[data-testid="chat-search"]',
        '[data-testid="thread-panel"]',
        '[data-testid="thread-header"]',
        '[data-testid="message-item"]',
        '[data-testid="reply-quote"]',
        '[data-testid="composer-form"]',
        '[data-testid="composer-input"]',
        '[data-testid="attachment-preview-strip"]',
        '[data-testid="reply-draft"]',
        '[data-testid="voice-recorder"]',
        '[data-testid="voice-player"]',
        '[data-testid="transfer-list"]',
        '[data-testid="transfer-item"]',
        '[data-testid="settings-view"]',
        '[data-testid="settings-group"]',
        '[data-testid="profile-view"]',
        '[data-testid="privacy-view"]',
        '[data-testid="blocked-view"]',
        '[data-testid="shared-media-view"]',
        '[data-testid="calls-view"]',
        '[data-testid="contact-profile-view"]',
        '[data-testid="group-info-view"]',
        '[data-testid="tools-view"]',
        '[data-testid="call-panel"]',
        '[data-testid="call-row"]',
        '[data-testid="call-card"]',
        '[data-testid="share-invite-panel"]',
        '[data-testid="add-contact-panel"]',
        '[data-testid="group-create-panel"]',
        "dialog[open]",
        ".card",
        ".rebuilt-card",
        '[class*="card"]',
        ".chat-avatar",
        ".msg-bubble",
        ".chat-contacts > button",
        ".chat-contacts > .self-row",
        ".empty-workspace-card",
        ".settings-device-card",
        ".settings-profile-card",
        ".chat-group-dialog",
        ".media-panel",
        ".media-orb",
      ];
      const surfaceSelectorStr = surfaceSelectors.join(", ");
      const borderCandidates = new Set();
      for (const sel of surfaceSelectors) {
        for (const el of document.querySelectorAll(sel)) {
          const tag = el.tagName.toLowerCase();
          if (tag === "img" || tag === "svg" || tag === "canvas" || tag === "video") continue;
          if (isVisible(el)) borderCandidates.add(el);
        }
      }
      let borderViolations = 0;
      for (const el of borderCandidates) {
        const cs = getComputedStyle(el);
        const widths = ["borderTopWidth", "borderRightWidth", "borderBottomWidth", "borderLeftWidth"].map((k) =>
          parseFloat(cs[k])
        );
        const colors = ["borderTopColor", "borderRightColor", "borderBottomColor", "borderLeftColor"].map((k) =>
          parseRgb(cs[k])
        );
        const allFourBorders = widths.every((w) => w >= 0.9) && colors.every((c) => c && c.a > 0.02);
        if (allFourBorders) borderViolations++;
      }
      metrics.allAroundBorders = borderViolations;
      if (borderViolations > 0) {
        violations.push(`Found ${borderViolations} element(s) with decorative all-around 1px borders`);
      }

      let gradientHits = 0;
      let backdropHits = 0;
      let shadowHits = 0;
      const shadowSelectorStr = `${surfaceSelectorStr}, nav, aside`;
      for (const el of allVisible) {
        const tag = el.tagName.toLowerCase();
        const cs = getComputedStyle(el);
        if (tag !== "img" && tag !== "svg" && tag !== "canvas" && tag !== "video" && cs.backgroundImage && cs.backgroundImage !== "none") {
          if (/gradient\(/i.test(cs.backgroundImage) && !el.matches(".msg-bubble, .chat-avatar, .chat-composer")) gradientHits++;
        }
        const bf = cs.backdropFilter || cs.webkitBackdropFilter || "none";
        if (bf && bf !== "none") backdropHits++;

        if (
          tag !== "img" &&
          tag !== "svg" &&
          tag !== "canvas" &&
          tag !== "video" &&
          el.matches(shadowSelectorStr) &&
          !(el === document.activeElement && el.matches("input, textarea, button, a, summary"))
        ) {
          if (cs.boxShadow && cs.boxShadow !== "none" &&
              !el.matches('.msg-bubble, .chat-avatar, .chat-composer, .inbox-search, .chat-group-dialog, .chat-contacts > [aria-pressed="true"]')) shadowHits++;
        }
      }
      metrics.gradientHits = gradientHits;
      metrics.backdropHits = backdropHits;
      metrics.shadowHits = shadowHits;
      if (gradientHits > 0) violations.push(`Found ${gradientHits} CSS gradient(s)`);
      if (backdropHits > 0) violations.push(`Found ${backdropHits} backdrop-filter glassmorphism usage(s)`);
      if (shadowHits > 0) violations.push(`Found ${shadowHits} decorative box-shadow(s) on surfaces/bubbles/cards`);

      // 5. Zero emoji / raw-glyph UI chrome in buttons/labels/chrome
      const emojiRe = /\p{Extended_Pictographic}/u;
      const userContentSel = [
        '[data-testid="message-body"]',
        ".msg-text",
        ".chat-body",
        '[data-testid="reply-quote"]',
        '[data-testid="reply-draft"]',
        '[data-testid="chat-row"] .chat-name',
        '[data-testid="chat-row"] .chat-last',
        '[data-testid="chat-row"] [data-testid="chat-preview"]',
        "#chat-contacts .chat-name",
        "#chat-contacts .chat-last",
        "#chat-peer",
        '[data-testid="thread-title"]',
      ].join(", ");
      const reactionContainerSel =
        '[data-testid="reaction-picker"], #chat-reaction-choices, .reaction-choices, [data-testid="message-reactions"], .reactions';
      const chromeEmojiSet = new Set();
      const seenTextNodes = new Set();
      for (const rootEl of document.querySelectorAll("button, summary, a, label, [role='button'], h1, h2, h3, nav *")) {
        if (!isVisible(rootEl)) continue;
        const walker = document.createTreeWalker(rootEl, NodeFilter.SHOW_TEXT);
        let node;
        while ((node = walker.nextNode())) {
          if (seenTextNodes.has(node)) continue;
          seenTextNodes.add(node);
          const parent = node.parentElement;
          if (!parent || !isVisible(parent)) continue;
          if (parent.closest("svg, script, style")) continue;
          if (parent.closest(userContentSel)) continue;
          const txt = node.nodeValue.trim();
          if (!txt) continue;
          if (parent.closest(reactionContainerSel) && reactionEmojis.includes(txt)) {
            continue;
          }
          if (emojiRe.test(txt)) chromeEmojiSet.add(txt.slice(0, 40));
          for (const g of rawGlyphs) {
            if (txt.includes(g)) chromeEmojiSet.add(`${g} in "${txt.slice(0, 30)}"`);
          }
        }
      }
      const chromeEmojiViolations = [...chromeEmojiSet];
      metrics.chromeEmojiCount = chromeEmojiViolations.length;
      if (chromeEmojiViolations.length > 0) {
        violations.push(`Emoji/raw-glyph UI chrome detected: ${chromeEmojiViolations.slice(0, 5).join("; ")}`);
      }

      // Verify SVG icons have consistent stroke weights (1.3 - 2.4) when stroked
      let badSvgStrokes = 0;
      for (const svg of document.querySelectorAll("svg")) {
        if (!isVisible(svg)) continue;
        const shapes = [...svg.querySelectorAll("path, circle, rect, line, polyline, polygon")];
        const targets = shapes.length ? shapes : [svg];
        let svgBad = false;
        for (const el of targets) {
          const cs = getComputedStyle(el);
          if (cs.display === "none" || cs.visibility === "hidden" || parseFloat(cs.opacity) === 0) continue;
          const stroke = (cs.stroke || "none").trim().toLowerCase();
          if (stroke === "none" || stroke === "" || stroke === "rgba(0, 0, 0, 0)") {
            continue;
          }
          const sw = parseFloat(el.getAttribute("stroke-width") || cs.strokeWidth || "0");
          if (!Number.isFinite(sw) || sw < 1.3 || sw > 2.4) {
            svgBad = true;
            break;
          }
        }
        if (svgBad) badSvgStrokes++;
      }
      metrics.badSvgStrokes = badSvgStrokes;
      if (badSvgStrokes > 0) {
        violations.push(`Found ${badSvgStrokes} SVG icon(s) with invalid stroke-width (expected 1.3-2.4px)`);
      }

      if (checkBubbleGrouping) {
        const items = [...document.querySelectorAll('[data-testid="message-item"], #chat-log .msg')].filter(isVisible);
        metrics.visibleMessageCount = items.length;
      }

      return { ok: violations.length === 0, violations, metrics };
    },
    {
      forbiddenTokens: FORBIDDEN_INDIGO_OR_LEGACY,
      rawGlyphs: RAW_GLYPH_CHROME,
      reactionEmojis: [...REACTION_EMOJIS],
      checkBubbleGrouping,
      expectIce,
    }
  );
}

async function auditViewportOverflow(page) {
  return page.evaluate(() => {
    const docOverflow = document.documentElement.scrollWidth > window.innerWidth + 1;
    const main = document.querySelector(".main, main, [data-testid='thread-panel'], [data-testid='app-shell']");
    const mainOverflow = main ? main.scrollWidth > main.clientWidth + 1 : false;

    const clippedControls = [];
    for (const el of document.querySelectorAll("button, input, textarea, select, [role='button']")) {
      const cs = getComputedStyle(el);
      if (cs.display === "none" || cs.visibility === "hidden") continue;
      if (el.closest("[hidden]")) continue;
      const r = el.getBoundingClientRect();
      if (r.width === 0 || r.height === 0) continue;
      // Ignore elements intentionally inside closed <details> or scrolled horizontally offscreen inside hidden mobile pane
      if (el.closest("details:not([open]) .menu-sheet")) continue;
      if (r.left < -2 || r.right > window.innerWidth + 2) {
        clippedControls.push({
          tag: el.tagName.toLowerCase(),
          id: el.id || el.getAttribute("data-testid") || el.getAttribute("aria-label") || "",
          left: Math.round(r.left),
          right: Math.round(r.right),
          innerWidth: window.innerWidth,
        });
      }
    }
    return {
      ok: !docOverflow && !mainOverflow && clippedControls.length === 0,
      docScrollWidth: document.documentElement.scrollWidth,
      innerWidth: window.innerWidth,
      docOverflow,
      mainOverflow,
      clippedControls,
    };
  });
}

async function auditMessageGrouping(page) {
  return page.evaluate(() => {
    const items = [...document.querySelectorAll('[data-testid="message-item"], #chat-log .msg')].filter((el) => {
      const r = el.getBoundingClientRect();
      return r.width > 0 && r.height > 0;
    });
    if (items.length < 4) {
      return { ok: false, reason: `Expected >=4 visible messages, found ${items.length}` };
    }
    const rects = items.slice(-4).map((el) => ({
      rect: el.getBoundingClientRect(),
      outgoing: el.getAttribute("data-outgoing") ?? (el.classList.contains("out") ? "true" : "false"),
    }));
    // Expect first 3 same-side (e.g. outgoing) and 4th opposite-side
    const firstSide = rects[0].outgoing;
    const sidesOk =
      rects[1].outgoing === firstSide &&
      rects[2].outgoing === firstSide &&
      rects[3].outgoing !== firstSide;
    const gap12 = rects[1].rect.top - rects[0].rect.bottom;
    const gap23 = rects[2].rect.top - rects[1].rect.bottom;
    const gap34 = rects[3].rect.top - rects[2].rect.bottom;
    const ok = sidesOk && gap12 <= 4.5 && gap23 <= 4.5 && gap34 >= 10;
    return { ok, sidesOk, sides: rects.map((r) => r.outgoing), gap12, gap23, gap34 };
  });
}

async function auditSettingsNoModalSprawl(page) {
  return page.evaluate(() => {
    const openDialogs = [...document.querySelectorAll("dialog[open]")].length;
    const settingsView = document.querySelector('[data-testid="settings-view"]');
    const groups = document.querySelectorAll('[data-testid="settings-group"]').length;
    return {
      ok: openDialogs === 0 && Boolean(settingsView) && groups >= 3,
      openDialogs,
      hasSettingsView: Boolean(settingsView),
      groups,
    };
  });
}

module.exports = {
  auditAestheticR1,
  auditViewportOverflow,
  auditMessageGrouping,
  auditSettingsNoModalSprawl,
};
