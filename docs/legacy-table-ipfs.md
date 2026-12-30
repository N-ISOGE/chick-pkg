# Legacy Difficulty-Table IPFS Rules

Prior to beatoraja 0.9.0, the built-in `MusicDownloadProcessor` read `ipfs`, `ipfs_diff`, and `org_md5` fields from difficulty tables without a formal specification:
- Only a hardcoded allowlist of table domains was permitted.
- Downloads requested `/api/v0/get` as `tar.gz` from a public gateway (`https://gateway.ipfs.io/`) that no longer exposes RPC endpoints.
- Tar entries were extracted into `ipfs/[Artist]Title` without path-traversal checks and overwrote colliding folders.
- Single-file `ipfs_diff` payloads were written as `<CID>.bms`, breaking `.bmson` diffs.

## How `chick-pkg` Handles Legacy Download Hints

When beatoraja sends a protocol v1 `download` request carrying `hints.ipfs`, `hints.appendIpfs`, and `hints.parentMd5`:

1. **Local Index First:** `chick-pkg` checks all locally indexed packages (`state.packages`) by requested `sha256` or `md5`. If no local match is available, an eligible stored subscription index can supply the song before legacy hints are used. This partial install adds cumulative file pins under `installed_only`, skips `full_pack` seeding with a warning and leaves MFS alone.
2. **Package or Plain-Tree Resolution:**
   - If `hints.ipfs` resolves to a directory containing `chick-pkg.toml` (or `chick-pkg-index.json`), it is processed as a regular package (leaf chart tracing, video BGA detection with author overrides, including non-video files, and Ed25519 signature verification when `chick-pkg-sig.json` is present; see [Package Format](package-format.md)).
   - Otherwise `chick-pkg.json` is used if present (with signature verification when `chick-pkg-sig.json` is present).
   - For IPNS hints (`hints.ipfs` and `hints.appendIpfs`), only canonical lowercase `k51...` Ed25519 keys are accepted (non-`k51` IPNS encodings are rejected before resolution). For `ipns://<package-k51>` base hints, require a signature from a distinct offline `publisher` delegating to that exact `package` pointer. A package key cannot sign a release.
   - Where no signature is required, plain legacy trees (no manifest, unsigned) are listed via `POST /api/v0/ls?arg=<cid>&size=false&resolve-type=true` and fetched via `POST /api/v0/cat` with strict path validation, optional `files/stat` size check, and SHA-256 recording for future 3-way updates (plain legacy trees classify files as `CHART`/`OTHER` without automatic video BGA classification).
3. **Safe Diff Placement (`hints.appendIpfs`):** When requested standalone (without `hints.ipfs`), requires an existing local base folder matching `hints.parentMd5` (refused with `-32002` otherwise). Single-file diff payloads are inspected (skipping optional UTF-8 BOM) to preserve `.bmson` vs `.bms` extensions, and committed charts are indexed in `chartHashIndex`.
4. **Node, Seeding & MFS Policy:** Requests use only the configured Kubo RPC node (`gateway_fallback = false` by default). Full base-package fetches are not pinned when `seeding = "none"`; with `seeding = "installed_only"`, installed files and the root are pinned (no MFS); with `seeding = "full_pack"`, the root is pinned and linked under `/chick-pkg/ondemand/<id>` with CID-guarded MFS (see [Protocol & CLI](protocol.md)).
5. **File State & Host Re-Verification:** Fetched files are tracked as `MANAGED` (when **Include BGA** is off, the manifest can exclude non-video BGA as well). `chick-pkg` verifies the requested chart hash in staging before committing standalone `hints.ipfs` / `hints.appendIpfs` downloads and returns absolute paths under `ipfs/`; beatoraja independently re-verifies the chart hash before updating `songdata.db`.

See also: [Overview & Setup](README.md), [Protocol & CLI](protocol.md), [Package Format](package-format.md).
