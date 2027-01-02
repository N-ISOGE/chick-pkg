# chick-pkg

Standalone IPFS BMS song-downloader and publisher plugin for [beatoraja](https://github.com/exch-bms2/beatoraja) 0.9.0+.

`chick-pkg` follows beatoraja's process-isolated external tool architecture — **Java 17** with only **two bundled runtime libraries** — `Gson 2.15.0` (Apache-2.0) and `TomlJ 2.2.0` (Apache-2.0, bundles the BSD-3-Clause ANTLR 4 runtime) — **zero transitive runtime JARs**, and **zero host Java class contracts** (`verifyJarExcludesHostApi`). It runs out of the box on stock beatoraja 0.9.0 with no host modifications.

## Highlights

| Area | Design |
| --- | --- |
| **Host Integration** | Standard `tool.json` `"rpc"` (`--stdio` NDJSON v1) + `"gui"` (`--gui` standalone JavaFX 17 window) |
| **Sync & Safety** | 3-way OSTree diff, 4-stage WAL (`tx.journal` v3) with idempotent `ROLLED_BACK` cleanup, pre-commit zero-trace hash verification, junction-safe `deleteTree`, NTFS backoff |
| **Kubo & Seeding** | Per-PeerID `state.json` v2 (unknown nested fields preserved), `OwnerKey` + resolved leaf-CID pin isolation with `legacyUnattributed` protection, 64-arg batched `pin/ls`, CID-guarded `/chick-pkg/{sub,pub,ondemand}/<id>` MFS, `index_only` subscriptions with 0 pins and 0 MFS, accumulating `PARTIAL` song pins under `installed_only`, keep-or-release pins on removal |
| **Operator & Concurrency** | 2-tier `L1` (per-IPNS-ID) → `L0` (data) lock hierarchy with 2 s backoff, 2-phase publish (CID commit, then IPNS outside `L0` with stale-CID guard), snapshot-based lock-free `reconcile` (`IPNS_PENDING`, `RECHECK`), separate `download` and maintenance workers in the `--stdio` daemon, asynchronous honest `ipfs.pinControl` `unpin`, `--cli remove --keep-pins` / `mfs-detach` / `journal-quarantine` recovery, multi-process-safe redacted `debug.log` with job correlation IDs |
| **Publishing** | 2-tier TUF-lite Ed25519 signing (`chick-pkg-sig-v4` embedded in `chick-pkg-index.json`, offline `publisher` keys never exported to Kubo + optional 1:1 `package` IPNS pointer keys via `delegated_ipns`, separated `.meta.json`/`.json` with owner-only permissions, `chickpkg-key-v1:` PBKDF2+AES-256-GCM recovery codes, signature reuse and monotonic `signed_at`), portable OS-independent globs for ignore/BGA/preserve rules, single-stream 256 KiB buffered multipart upload (`pin=false`, 1 MiB UnixFS chunks) verified against per-file SHA-256 before an atomic pin/MFS/state commit, live progress & cancel, CID preservation + `Retry IPNS only` (`publish-ipns-only`) |
| **Consumer & Indexed Sync** | Pure 2-file package wire format (`chick-pkg.toml` + `chick-pkg-index.json` with `schemaVersion: 1` and optional embedded `signature`); subscriptions resolve from index + TOML only and install changed files once (`full_install`) or store only the verified index (`index_only`); Kubo-delegated payload sizing (16 MiB cap on metadata/chart hashes only); `snapshot` (CID) vs `subscription` (IPNS / DNSLink) trust models; 4-step on-demand `download` (local index → stored indexes with lazy song-unit `PARTIAL_APPLY` → legacy hints → `-32001`); lock-free read-only `chart.resolve` / `--cli lookup`; offline-first `stale` tracking and two-stage `--cli verify-offline` |
| **Portability & Ops** | Portable `tools/chick-pkg/data/` storage, auto-save settings, persistent key-export peer gate, opt-in redacted `debug.log` (zero I/O when off) |

## Quick Start

1. **Install** `chick-pkg-0.1.0.zip` by extracting it into `<beatoraja>/tools/`. The ZIP starts with `chick-pkg/`. Check that `tools/chick-pkg/tool.json` and `tools/chick-pkg/lib/chick-pkg.jar` exist. beatoraja requires a real directory at `tools/chick-pkg` and rejects symbolic links there.
2. **Start Kubo:** Run IPFS Desktop or Kubo v0.42+ / v0.43+ (local loopback RPC is auto-discovered via `$IPFS_PATH/api` → `~/.ipfs/api` → `http://127.0.0.1:5001`).
3. **Connect in beatoraja:** Open **External Tools** → select `chick-pkg` as the **Song Downloader**, ensure `ipfs/` (or a parent directory covering it) is in your BMS roots, and click **Open settings** to launch the standalone `--gui` window.

## Entrypoints

- `chickpkg.Main --gui` — Standalone JavaFX 17 settings, reconciliation, and publishing window (zero Kubo RPC on open).
- `chickpkg.Main --stdio` — Persistent beatoraja External Song Downloader Protocol v1 JSON-RPC 2.0 daemon (`tool.json` capabilities `song.download`, `library.notify`, `chart.resolve`; RPC methods `download`, `chart.resolve`, `initialize`, `shutdown`, and async control extensions).
- `chickpkg.Main --cli <cmd>` — One-shot JSON commands (`version-check`, `status`, `sync`, `reconcile`, `peer-ack`, `unpin`, `remove`, `mfs-detach`, `journal-quarantine`, `config-get`, `config-set`, `scan-local`, `meta-get`, `meta-save`, `key-gen`, `key-list`, `key-rename`, `key-delete`, `key-export-recovery`, `key-import-recovery`, `key-import-kubo`, `sign`, `verify-sig`, `publish`, `publish-ipns-only`, `lookup`, `verify-offline`).

## Data Layout

Plugin data resolves in order: `--data-dir` → `CHICK_PKG_HOME` → `-Dchickpkg.home` → `tools/chick-pkg/data/` (portable bundle mode) → `~/.chick-pkg/` (CLI fallback).

```text
<beatoraja>/
  ipfs/<package-name>/        # Installed BMS packages
  tools/chick-pkg/
    tool.json                 # "gui" + "rpc" declarations
    lib/
      chick-pkg.jar           # Java 17 + host JavaFX 17 (0 host classes)
      gson-2.15.0.jar         # Strict JSON codec (Apache-2.0)
      tomlj-2.2.0.jar         # TOML v1.0 codec (Apache-2.0; shades BSD-3-Clause ANTLR 4 runtime)
    licenses/
      THIRD_PARTY_NOTICES.md  # Gson / TomlJ / ANTLR license notices
    docs/                     # Bundled documentation
    data/                     # Portable config.toml, state.json, tx.journal, locks/, debug.log (opt-in)
      keys/<keyId>.meta.json  # Public-only key profile metadata (read without touching secrets)
      keys/<keyId>.json       # Secret Ed25519 key record (owner-only permissions; publisher keys stay offline)
      indexes/<id>.json       # Verified per-subscription package index (chick-pkg-index.json + embedded signature + metadata)
      cache/<id>.json         # Volatile stat cache (acceleration hint only; safe to delete)
```

> Back up `tools/chick-pkg/data/keys/` (or export encrypted `chickpkg-key-v1:` recovery codes) before deleting `tools/chick-pkg/`.

## Documentation

Documentation is organized into three layers:

1. **Quick Guides (Human-Friendly, 1-Page)** — [`docs/guides/`](docs/guides/README.md):
   - [Player Quick Guide](docs/guides/quickstart-player.md)
   - [Author Quick Guide](docs/guides/quickstart-author.md)
   - [Operator & Seeder Cheat Sheet](docs/guides/quickstart-operator.md)
2. **Technical Reference** — [`docs/`](docs/README.md) (bundled in `distZip`):
   - [Overview & Setup (EN / JA / KO)](docs/README.md)
   - [Architecture & UML Reference](docs/architecture-uml.md)
   - [Host Protocol v1, Settings, State & CLI](docs/protocol.md)
   - [Package Format (`chick-pkg.toml`)](docs/package-format.md)
   - [Publishing & Signing Guide](docs/publishing.md)
   - [Legacy Difficulty-Table IPFS Rules](docs/legacy-table-ipfs.md)
3. **Normative Open Specifications (RFC-2119)** — [`specs/`](specs/README.md) (repository-only; not bundled in `distZip`):
   - Package format, 2-tier signing & trust, host protocol, and sync WAL & state.

## Build & Test

Requires a JDK 17 distribution bundling JavaFX 17 (e.g., Liberica JDK 17 Full `jdk+fx`):

```bash
./gradlew --no-daemon check distZip --warning-mode all
```

- Runs all **41 test groups** (`chickPkgTest`).
- Checks UTF-8 and line endings (`verifyTextHygiene`), documentation links and anchors (`verifyBundleDocs`), package boundaries (`verifyArchitectureBoundaries`) and host class exclusion (`verifyJarExcludesHostApi`).
- Validates the ZIP layout, JAR set, codec checksums, manifest, host class exclusion, `tool.json`, documentation and license notices (`verifyDistZip`).
- Produces the installable distribution ZIP at `build/distributions/chick-pkg-0.1.0.zip`.
- Follows the 3-tier release train documented in [`specs/README.md`](specs/README.md): **`v0.1.0`** (Base Release Gate — pure 2-file wire format, `chick-pkg-sig-v4`, Kubo delegation, and Stage 2 schema pre-freeze), **`v0.1.x`** (incremental operational improvements), and **`v0.2+`** (Stage 2 recursive subpackage and sabun overlay runtime).
