# Testing fc-ingest

| Layer | Command | What it covers | Gates |
|---|---|---|---|
| Unit | `./gradlew test` | Identity from folders, names and sidecars; the packaging plan per codec | PR |
| Integration | `./gradlew test` | Real ffmpeg on clips it generates (no network, no private media): probe, remux, audio conversion, artwork; the whole pipeline against an in-memory catalog with the real workflow rules (movie, episode + series, guessed year, broken file, sidecar typo, re-ingest of a live title); the scanner; the job store against Postgres (Testcontainers) and in memory | PR |
| Contract | Newman, `postman/fc-ingest.postman_collection.json` | `fc-contracts` `openapi/ingest.yaml` against the running jar | PR |
| E2E | `node scripts/e2e.mjs` | fc-catalog + fc-ingest jars, a temporary watch folder: an episode and a movie dropped in become live titles in the catalog's read API, their streams and artwork are served by the origin, the sidecar applies, the same file dropped again does nothing | PR |
| Load | `k6 run load/jobs.js` | The status API and health under 10 VUs; capacity for ingest itself is encode time (CAPACITY.md) | PR (smoke), nightly (10 min) |

The `ladder` plan's real fc-packager run is not in CI (VMAF analysis takes minutes); the pipeline test covers the
switch to it with a stand-in, and fc-packager tests its own ladder.
