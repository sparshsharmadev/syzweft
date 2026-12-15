#!/usr/bin/env node
"use strict";

const assert = require("node:assert/strict");
const { existsSync, mkdirSync, readFileSync, writeFileSync } = require("node:fs");
const path = require("node:path");
const {
  REPO_ROOT,
  CHROMIUM_ARGS,
  TestCluster,
  resolvePlaywright,
  resolveChromium,
  resolveDesktopBinary,
} = require("./lib/desktop_helpers.cjs");
const { makePart1Tests } = require("./lib/desktop_t1_t2_part1.cjs");
const { makePart2Tests } = require("./lib/desktop_t1_t2_part2.cjs");
const { makeTier3And4Tests } = require("./lib/desktop_t3_t4.cjs");

const SPEC_MATRIX_PATH = path.join(__dirname, "spec_matrix.json");

function parseArgs(argv) {
  const opts = {
    tier: "all",
    mode: "full",
    filter: "",
    profile: process.env.SYZWEFT_PROFILE || "debug",
    screenshots: path.join(REPO_ROOT, "target", "e2e-screenshots", "desktop"),
    report: "",
  };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === "--tier" && argv[i + 1]) opts.tier = argv[++i];
    else if (a === "--mode" && argv[i + 1]) opts.mode = argv[++i];
    else if (a === "--filter" && argv[i + 1]) opts.filter = argv[++i];
    else if (a === "--profile" && argv[i + 1]) opts.profile = argv[++i];
    else if (a === "--screenshots" && argv[i + 1]) opts.screenshots = path.resolve(argv[++i]);
    else if (a === "--report" && argv[i + 1]) opts.report = path.resolve(argv[++i]);
    else if (a === "-h" || a === "--help") {
      console.log(
        "Usage: node tests/e2e/desktop_tiers.cjs [--tier 1|2|3|4|all] [--mode dry-run|baseline|full] [--filter <substr>] [--profile debug|release] [--screenshots <dir>] [--report <json>]"
      );
      process.exit(0);
    } else {
      throw new Error(`Unknown or incomplete argument: ${a}`);
    }
  }
  if (!["1", "2", "3", "4", "all"].includes(opts.tier)) throw new Error(`Invalid --tier: ${opts.tier}`);
  if (!["dry-run", "baseline", "full"].includes(opts.mode)) throw new Error(`Invalid --mode: ${opts.mode}`);
  if (!["debug", "release"].includes(opts.profile)) throw new Error(`Invalid --profile: ${opts.profile}`);
  return opts;
}

function buildRegistry() {
  return {
    ...makePart1Tests(),
    ...makePart2Tests(),
    ...makeTier3And4Tests(),
  };
}

async function main() {
  const opts = parseArgs(process.argv.slice(2));
  const matrix = JSON.parse(readFileSync(SPEC_MATRIX_PATH, "utf8"));
  const registry = buildRegistry();

  const expectedEntries = matrix.tests.filter((t) => t.runner === "desktop_tiers.cjs");
  const expectedIds = new Set(expectedEntries.map((t) => t.id));
  const registeredIds = new Set(Object.keys(registry));

  const missing = [...expectedIds].filter((id) => !registeredIds.has(id)).sort();
  const extra = [...registeredIds].filter((id) => !expectedIds.has(id)).sort();
  if (missing.length || extra.length) {
    console.error(`spec_matrix parity error for desktop_tiers.cjs: missing=${JSON.stringify(missing)} extra=${JSON.stringify(extra)}`);
    process.exit(2);
  }

  const selected = expectedEntries.filter((e) => {
    if (opts.tier !== "all" && String(e.tier) !== opts.tier) return false;
    if (opts.filter) {
      if (/^F\d+$/i.test(opts.filter)) {
        if (e.feature.toUpperCase() !== opts.filter.toUpperCase()) return false;
      } else {
        const hay = `${e.id} ${e.feature} ${e.title}`.toLowerCase();
        if (!hay.includes(opts.filter.toLowerCase())) return false;
      }
    }
    return true;
  });

  const desktopBin = resolveDesktopBinary(opts.profile);
  const chromiumPath = resolveChromium();
  let playwrightOk = false;
  try {
    resolvePlaywright();
    playwrightOk = true;
  } catch {
    playwrightOk = false;
  }

  if (opts.mode === "dry-run") {
    const ok = existsSync(desktopBin) && playwrightOk && Boolean(chromiumPath && existsSync(chromiumPath));
    const report = {
      runner: "desktop_tiers.cjs",
      mode: opts.mode,
      profile: opts.profile,
      desktop_bin: desktopBin,
      desktop_bin_exists: existsSync(desktopBin),
      playwright_available: playwrightOk,
      chromium_path: chromiumPath || null,
      chromium_exists: Boolean(chromiumPath && existsSync(chromiumPath)),
      matrix_count: expectedEntries.length,
      selected_count: selected.length,
      parity_ok: true,
      passed: ok ? selected.length : 0,
      failed: ok ? 0 : selected.length,
      results: selected.map((e) => ({ id: e.id, tier: e.tier, feature: e.feature, status: "dry-run-ok" })),
    };
    if (opts.report) {
      mkdirSync(path.dirname(opts.report), { recursive: true });
      writeFileSync(opts.report, JSON.stringify(report, null, 2));
    }
    console.log(
      `[desktop_tiers] dry-run ok: ${selected.length}/${expectedEntries.length} Desktop tests verified against spec_matrix.json; bin=${existsSync(desktopBin)}, playwright=${playwrightOk}, chromium=${Boolean(chromiumPath)}`
    );
    process.exit(ok ? 0 : 1);
  }

  if (!existsSync(desktopBin)) throw new Error(`Missing syzweft-desktop binary at ${desktopBin}`);
  if (!playwrightOk) throw new Error("Playwright module not found (set NODE_PATH)");
  if (!chromiumPath || !existsSync(chromiumPath)) throw new Error(`Chromium headless shell not found (${chromiumPath})`);

  const { chromium } = resolvePlaywright();
  const browser = await chromium.launch({ executablePath: chromiumPath, args: CHROMIUM_ARGS });
  let activeCluster = null;

  const cleanupSignal = async () => {
    if (activeCluster) await activeCluster.cleanup().catch(() => {});
    await browser.close().catch(() => {});
    process.exit(130);
  };
  process.once("SIGINT", cleanupSignal);
  process.once("SIGTERM", cleanupSignal);

  const results = [];
  let passed = 0;
  let failed = 0;

  try {
    for (const entry of selected) {
      const t0 = Date.now();
      const cluster = new TestCluster({
        profile: opts.profile,
        mode: opts.mode,
        screenshotsDir: opts.screenshots,
        browser,
      });
      activeCluster = cluster;
      let status = "passed";
      let error = null;
      try {
        await registry[entry.id](cluster);
        assert.deepEqual(cluster.errors, [], `Uncaught browser pageerror(s): ${cluster.errors.join("; ")}`);
        passed++;
        console.log(`PASS ${entry.id} (${((Date.now() - t0) / 1000).toFixed(2)}s) - ${entry.title}`);
      } catch (err) {
        status = "failed";
        error = err?.message || String(err);
        failed++;
        console.error(`FAIL ${entry.id} (${((Date.now() - t0) / 1000).toFixed(2)}s) - ${error}`);
      } finally {
        await cluster.cleanup().catch(() => {});
        activeCluster = null;
      }
      results.push({
        id: entry.id,
        tier: entry.tier,
        feature: entry.feature,
        title: entry.title,
        status,
        duration_s: Number(((Date.now() - t0) / 1000).toFixed(3)),
        error,
      });
    }
  } finally {
    await browser.close().catch(() => {});
  }

  const report = {
    runner: "desktop_tiers.cjs",
    mode: opts.mode,
    profile: opts.profile,
    selected_count: selected.length,
    passed,
    failed,
    results,
  };
  if (opts.report) {
    mkdirSync(path.dirname(opts.report), { recursive: true });
    writeFileSync(opts.report, JSON.stringify(report, null, 2));
  }

  console.log(`[desktop_tiers] Summary (${opts.mode}): ${passed} passed, ${failed} failed (total ${selected.length})`);
  process.exit(failed === 0 ? 0 : 1);
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
