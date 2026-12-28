# Legacy Difficulty-Table IPFS Rules

Prior to beatoraja 0.9.0, the built-in `MusicDownloadProcessor` read `ipfs`, `ipfs_diff`, and `org_md5` fields from difficulty tables without a formal specification:
- Only a hardcoded allowlist of table domains was permitted.
- Downloads requested `/api/v0/get` as `tar.gz` from a public gateway (`https://gateway.ipfs.io/`) that no longer exposes RPC endpoints.
- Tar entries were extracted into `ipfs/[Artist]Title` without path-traversal checks and overwrote colliding folders.
- Single-file `ipfs_diff` payloads were written as `<CID>.bms`, breaking `.bmson` diffs.

## How `chick-pkg` Handles Legacy Download Hints

When beatoraja sends a protocol v1 `download` request carrying `hints.ipfs`, `hints.appendIpfs`, and `hints.parentMd5`:

1. **Subscribed Index First:** `chick-pkg` checks already-installed subscribed packages by requested `sha256` or `md5`.
2. **Package or Plain-Tree Resolution:**
   - If `hints.ipfs` resolves to a directory containing `chick-pkg.toml`, it is processed as a regular package (leaf chart tracing, video-only BGA, signature verification when present; see [Package Format](package-format.md)).
   - Otherwise `chick-pkg.json` is used if present.
   - Plain legacy trees are listed via `POST /api/v0/ls?arg=<cid>&size=false&resolve-type=true` and fetched via `POST /api/v0/cat` with strict path validation, size verification, and SHA-256 recording for future 3-way updates.
3. **Safe Diff Placement (`hints.appendIpfs`):** Requires an existing local base folder matching `hints.parentMd5` (refused with `-32002` otherwise). Single-file diff payloads are inspected to preserve `.bmson` vs `.bms` extensions.
4. **Node, Seeding & MFS Policy:** Requests use only the configured Kubo RPC node (`gateway_fallback = false` by default). On-demand fetches are not pinned when `seeding = "none"`; with `seeding = "installed_only"`, only installed files are pinned (no MFS); with `seeding = "full_pack"`, the root is pinned and linked under `/chick-pkg/ondemand/<id>` with CID-guarded MFS (see [Protocol & CLI](protocol.md)).
5. **File State & Host Re-Verification:** Fetched files are tracked as `MANAGED` (with video-only BGA exclusion when **Include BGA** is off). `chick-pkg` verifies the requested chart hash locally and returns absolute paths under `ipfs/`; beatoraja independently re-verifies the chart hash before updating `songdata.db`.

See also: [Overview & Setup](README.md), [Protocol & CLI](protocol.md), [Package Format](package-format.md).
