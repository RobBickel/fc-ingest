# fc-ingest

Turns video files into published titles in fc-catalog (architecture §6.1d in the hub). The first source is a **watch
folder**; uploads and URL pulls will reuse the same jobs.

**Pipeline:** detect (unchanged across two scans) → identify (folders, names, sidecar) → probe → plan → package into the
origin → artwork → catalog (admin API) → publish. Every step is recorded on the job and in the title's history.

## Folders and names
```
Watch folder/
  Sintel (2010).mp4                                  movie "Sintel", 2010
  Sintel (2010).json                                 optional sidecar: overrides anything
  Fargo (2014)/Season 01/Fargo - S01E03 - A Muddy Road.mp4   series "Fargo" (2014), S1 E3 "A Muddy Road"
  Fargo (2014)/Specials/Fargo - S00E01.mp4           season 0
```
Sidecar fields (fc-contracts `schemas/ingest-sidecar.schema.json`): `type`, `name`, `year`, `synopsis`, `genres`,
`season`, `episode`, `availableFrom`, and `series: { name, year, synopsis, genres }`. Unknown keys fail the job, so a
typo doesn't silently do nothing. With no year in the name or a sidecar, the file's date is used and the title's
history says so.

## Packaging (decision 003)
| Source | Plan | What happens |
|---|---|---|
| H.264 8-bit 4:2:0, AAC or no audio | `remux` | Cut into DASH segments, nothing re-encoded |
| H.264, other audio | `remux+audio` | Video copied, audio to AAC |
| Anything else | `ladder` | fc-packager's per-title VMAF ladder (needs `INGEST_PACKAGER_DIR`) |

Each version goes to `origin/<titleId>/<jobId>/`; the catalog switches to it when it's ready and older versions are
removed, so a live title never goes offline. Re-dropping a live title keeps its edited metadata.

## Run
```sh
./gradlew buildFatJar
INGEST_ENV=dev INGEST_WATCH_DIR=~/Movies/fire_channel java -jar build/libs/fc-ingest-all.jar
```
| Variable | Default | |
|---|---|---|
| `INGEST_WATCH_DIR` | required | The folder to watch |
| `INGEST_ORIGIN_DIR` | `origin` | Where packaged media goes (served at `/origin/`) |
| `INGEST_ORIGIN_URL` | `http://localhost:8098/origin/` | How clients reach the origin (use a LAN address for TVs) |
| `INGEST_CATALOG_URL` | `http://localhost:8097` | fc-catalog |
| `INGEST_ADMIN_TOKEN` | dev token in `INGEST_ENV=dev` only | The catalog's admin token; also guards this API |
| `INGEST_DB_URL`, `_USER`, `_PASSWORD` | in-memory in dev | Postgres for jobs |
| `INGEST_PACKAGER_DIR` | unset | fc-packager checkout, for the `ladder` plan |
| `INGEST_SCAN_EVERY_SEC` | 10 | Watch-folder poll interval |
