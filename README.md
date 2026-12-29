# chick-pkg

Standalone IPFS BMS song-downloader and publisher plugin for [beatoraja](https://github.com/exch-bms2/beatoraja) 0.9.0+.

`chick-pkg` follows beatoraja's process-isolated external tool architecture — **pure Java 17**, **zero external runtime dependencies**, and **zero host Java class contracts** (`verifyJarExcludesHostApi`). It runs out of the box on stock beatoraja 0.9.0 with no host modifications.

## Highlights

| Area | Design |
| --- | --- |
| **Host Integration** | Standard `tool.json` `"rpc"` (`--stdio` NDJSON v1) + `"gui"` (`--gui` standalone JavaFX 17 window) |
| **Sync & Safety** | 3-way OSTree diff, 4-stage WAL (`tx.journal` v3) with idempotent `ROLLED_BACK` cleanup, pre-commit zero-trace hash verification, junction-safe `deleteTree`, NTFS backoff |
| **Kubo & Seeding** | Per-PeerID `state.json` v2, `OwnerKey` + resolved leaf-CID pin isolation, 64-arg batched `pin/ls`, CID-guarded `/chick-pkg/{sub,pub,ondemand}/<id>` MFS |
| **Publishing** | Offline Ed25519 signing, single-stream 256 KiB buffered multipart upload (1 MiB UnixFS chunks) with live progress & cancel, CID preservation + `Retry IPNS only` |
| **Portability & Ops** | Portable `tools/chick-pkg/data/` storage, auto-save settings, persistent key-export peer gate, opt-in redacted `debug.log` (zero I/O when off) |

## Quick Start

1. **Install:** Extract `chick-pkg-0.1.0.zip` into your beatoraja root directory so `tools/chick-pkg/tool.json` and `tools/chick-pkg/lib/chick-pkg.jar` are present.
2. **Start Kubo:** Run IPFS Desktop or Kubo v0.42+ / v0.43+ (local loopback RPC is auto-discovered via `$IPFS_PATH/api` → `~/.ipfs/api` → `http://127.0.0.1:5001`).
3. **Connect in beatoraja:** Open **External Tools** → select `chick-pkg` as the **Song Downloader**, ensure `ipfs/` (or a parent directory covering it) is in your BMS roots, and click **Open settings** to launch the standalone `--gui` window.

## Entrypoints

- `chickpkg.Main --gui` — Standalone JavaFX 17 settings, reconciliation, and publishing window (zero Kubo RPC on open).
- `chickpkg.Main --stdio` — Persistent beatoraja External Song Downloader Protocol v1 JSON-RPC 2.0 daemon (`capabilities: song.download`, `library.notify`; RPC methods `download`, `initialize`, `shutdown`, and async control extensions).
- `chickpkg.Main --cli <cmd>` — One-shot JSON commands (`version-check`, `status`, `sync`, `reconcile`, `peer-ack`, `unpin`, `config-get`, `config-set`, `scan-local`, `meta-get`, `meta-save`, `key-gen`, `key-list`, `key-import-kubo`, `sign`, `verify-sig`, `publish`).

## Data Layout

Plugin data resolves in order: `--data-dir` → `CHICK_PKG_HOME` → `-Dchickpkg.home` → `tools/chick-pkg/data/` (portable bundle mode) → `~/.chick-pkg/` (CLI fallback).

```text
<beatoraja>/
  ipfs/<package-name>/        # Installed BMS packages
  tools/chick-pkg/
    tool.json                 # "gui" + "rpc" declarations
    lib/chick-pkg.jar         # Pure Java 17 + host JavaFX 17 (0 host classes)
    docs/                     # Bundled documentation
    data/                     # Portable config.toml, state.json, tx.journal, keys/, debug.log (opt-in)
```

> Back up `tools/chick-pkg/data/keys/` before deleting `tools/chick-pkg/`.

## Documentation

Full user and developer documentation lives under [`docs/`](docs/README.md):

- [Overview & Setup (EN / JA / KO)](docs/README.md)
- [Architecture & UML Reference](docs/architecture-uml.md)
- [Host Protocol v1, Settings, State & CLI](docs/protocol.md)
- [Package Format (`chick-pkg.toml`)](docs/package-format.md)
- [Publishing & Signing Guide](docs/publishing.md)
- [Legacy Difficulty-Table IPFS Rules](docs/legacy-table-ipfs.md)

## Build & Test

Requires a JDK 17 distribution bundling JavaFX 17 (e.g., Liberica JDK 17 Full `jdk+fx`):

```bash
./gradlew --no-daemon check distZip
```

- Runs all **29 test groups** (`chickPkgTest`), bundle documentation link checks (`verifyBundleDocs`), package layer checks (`verifyArchitectureBoundaries`), and host-API exclusion checks (`verifyJarExcludesHostApi`).
- Produces the installable distribution ZIP at `build/distributions/chick-pkg-0.1.0.zip`.
