// E2E: fc-catalog + fc-ingest from their jars, a temporary watch folder, clips made by ffmpeg. A drop becomes a live
// series episode and a live movie in the catalog's read API, playable from the origin. Ports 18099 (catalog) and 18098.
import { execFileSync, spawn } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import os from "node:os";
import path from "node:path";

const token = "dev-only-admin-token-change-me-0123456789";
const catalogJar = process.env.CATALOG_JAR ?? "../fc-catalog/build/libs/fc-catalog-all.jar";
const tmp = mkdtempSync(path.join(os.tmpdir(), "fc-ingest-e2e-"));
const watch = path.join(tmp, "watch"), origin = path.join(tmp, "origin");
mkdirSync(watch, { recursive: true });
const procs = [];
// Stop the services however this script ends (a closed pipe or Ctrl-C included), or they keep their ports.
const stopAll = () => { for (const { p } of procs) { try { p.kill(); } catch {} } };
process.on("exit", stopAll);
for (const sig of ["SIGINT", "SIGTERM", "SIGPIPE", "SIGHUP"]) process.on(sig, () => process.exit(1));
process.stdout.on("error", () => process.exit(1));
const start = (name, jar, env) => {
  const p = spawn("java", ["-jar", jar], { env: { ...process.env, ...env }, stdio: ["ignore", "pipe", "pipe"] });
  const log = []; p.stdout.on("data", (d) => log.push(String(d))); p.stderr.on("data", (d) => log.push(String(d)));
  procs.push({ name, p, log });
};
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
async function until(fn, ms, what) {
  const end = Date.now() + ms;
  for (;;) { const v = await fn().catch(() => undefined); if (v) return v; if (Date.now() > end) throw new Error(`timed out after ${ms} ms: ${what}`); await sleep(500); }
}
const H = { Authorization: `Bearer ${token}` };
const get = async (url, auth) => { const r = await fetch(url, auth ? { headers: H } : {}); return r.ok ? r.json() : null; };
const clip = (file, encode) => {
  mkdirSync(path.dirname(file), { recursive: true });
  execFileSync("ffmpeg", ["-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=30", "-f", "lavfi", "-i", "sine=frequency=440",
    "-t", "6", ...encode, file]);
};
const steps = [];
const step = async (name, fn) => { const t0 = Date.now(); try { const d = await fn(); steps.push(name); console.log(`ok   ${name}${d ? `  (${d})` : ""}  ${Date.now() - t0} ms`); } catch (e) { console.log(`FAIL ${name}: ${e.message}`); throw e; } };

let failed = false;
try {
  start("catalog", catalogJar, { CATALOG_ENV: "dev", PORT: "18099" });
  start("ingest", "build/libs/fc-ingest-all.jar", { INGEST_ENV: "dev", PORT: "18098", INGEST_WATCH_DIR: watch, INGEST_ORIGIN_DIR: origin,
    INGEST_CATALOG_URL: "http://localhost:18099", INGEST_SCAN_EVERY_SEC: "1" });
  await step("both services are up", async () => { await Promise.all([until(() => get("http://localhost:18099/health"), 60_000, "catalog"), until(() => get("http://localhost:18098/health"), 60_000, "ingest")]); });
  await step("drop an episode and a movie into the watch folder", async () => {
    clip(path.join(watch, "E2E Show (2025)/Season 01/E2E Show - S01E01 - Pilot.mp4"), ["-c:v", "libx264", "-pix_fmt", "yuv420p", "-g", "60", "-c:a", "aac"]);
    clip(path.join(watch, "Opus Movie (2019).mkv"), ["-c:v", "libx264", "-pix_fmt", "yuv420p", "-g", "60", "-c:a", "libopus"]);
    writeFileSync(path.join(watch, "Opus Movie (2019).json"), JSON.stringify({ synopsis: "From a sidecar.", genres: ["Test"] }));
  });
  const done = await step("both jobs finish", async () => {
    const jobs = await until(async () => { const j = await get("http://localhost:18098/v1/jobs", true); return j?.length === 2 && j.every((x) => x.status === "done") && j; }, 60_000, "2 jobs done");
    return jobs.map((j) => `${j.titleId}: ${j.plan}, package ${j.timings.packageMs} ms`).join("; ");
  });
  await step("the episode is live in its series (read API), with the series created from the folder", async () => {
    const page = await get("http://localhost:18099/v1/series/e2e-show");
    if (!page || page.series.name !== "E2E Show" || page.series.year !== 2025) throw new Error(JSON.stringify(page));
    const season = await get("http://localhost:18099/v1/series/e2e-show/seasons/1");
    const ep = season.episodes[0];
    if (ep.id !== "e2e-show-s1e1" || ep.name !== "Pilot" || ep.durationSec !== 6) throw new Error(JSON.stringify(ep));
    return ep.stream.url;
  });
  await step("its stream and artwork are served by the origin", async () => {
    const ep = await get("http://localhost:18099/v1/titles/e2e-show-s1e1");
    const mpd = await (await fetch(ep.stream.url)).text();
    if (!mpd.includes("avc1") || !mpd.includes("mp4a")) throw new Error("manifest without video and audio");
    const seg = mpd.match(/initialization="([^"]+)"/)[1].replace("$RepresentationID$", "0");
    if ((await fetch(new URL(seg, ep.stream.url))).status !== 200) throw new Error("init segment missing");
    if ((await fetch(ep.artwork.thumbnail)).headers.get("content-type") !== "image/jpeg") throw new Error("thumbnail");
  });
  await step("the movie took its year from the name and the rest from its sidecar; Opus audio became AAC", async () => {
    const m = await get("http://localhost:18099/v1/titles/opus-movie");
    if (m.year !== 2019 || m.synopsis !== "From a sidecar." || m.genres[0] !== "Test") throw new Error(JSON.stringify(m));
    const job = (await get("http://localhost:18098/v1/jobs", true)).find((j) => j.titleId === "opus-movie");
    if (job.plan !== "remux+audio") throw new Error(job.plan);
  });
  await step("each title's history shows the ingest", async () => {
    const h = await get("http://localhost:18099/admin/v1/titles/opus-movie/history", true);
    const to = h.map((x) => x.to).join(" > ");
    if (to !== "received > processing > in_review > approved > published") throw new Error(to);
    return to;
  });
  await step("dropping the same file again does nothing", async () => {
    await fetch("http://localhost:18098/v1/scan", { method: "POST", headers: H }); await sleep(1500);
    const n = (await get("http://localhost:18098/v1/jobs", true)).length;
    if (n !== 2) throw new Error(`${n} jobs`);
  });
} catch { failed = true; for (const { name, log } of procs) console.log(`--- ${name}\n${log.join("").slice(-3000)}`); }
finally { for (const { p } of procs) p.kill(); rmSync(tmp, { recursive: true, force: true }); }
process.exit(failed ? 1 : 0);
