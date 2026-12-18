# fc-ingest capacity

Ingest is bounded by packaging, not by its HTTP surface. Measured on an M1 Max (10 cores), 2026-12-17/18.

| Date | Input | Plan | Result |
|---|---|---|---|
| 2026-12-17 | 2 h 9 min, 4.2 GB, 1080p60 H.264 + AAC | `remux` (ffmpeg, as fc-ingest runs it) | **9.5 s**, 3.9 GB |
| 2026-12-17 | 60 s of the same file | `ladder` (fc-packager, 5 rungs, x264 veryfast) | 27.5 s wall, 226 CPU-s: **~59 min and ~11 GB** for the whole file, plus ~21 CPU-min of VMAF analysis |
| 2026-12-18 | E2E: two 6 s clips | `remux`, `remux+audio` | drop to live in the catalog in ~3.6 s including the 1 s scan interval and settle scan; packaging 42 ms and 147 ms |
| 2026-12-18 | 20 s, 1080p30 VP9 2 Mbps + Opus | `ladder` (real fc-packager via fc-ingest) | packaging 56 s (VMAF analysis + encode): 540p@400k, 720p@800k, 1080p@2,067k (capped at the source), AAC 128k |
| 2026-12-18 | k6, 10 VUs, 15 s, local | status API | 38,071 checks/s, 0 failures |

One worker runs one job at a time: a queue of `ladder` jobs waits for this machine's cores. Decision 004 says when that
stops being acceptable and what replaces it.
