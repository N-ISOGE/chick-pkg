# chick-pkg

Standalone IPFS BMS song-downloader and publisher plugin for [beatoraja](https://github.com/exch-bms2/beatoraja) 0.9.0+.

- **Pure Java 17** with zero external runtime Maven dependencies and zero host Java class contracts.
- Implements beatoraja External Song Downloader Protocol v1 (`song.download`, `library.notify`) via `--stdio` NDJSON.
- Launches a standalone JavaFX 17 settings & publishing window via standard `tool.json` `"gui"` (`chickpkg.Main --gui`) — works out of the box on stock beatoraja 0.9.0 with zero host modifications.
- Supports per-Kubo-PeerID state tracking (`state.json` v2), seeding-scoped MFS ownership with CID guards, 3-plane orthogonal reconciliation, Ed25519 offline signing, and 4-stage atomic WAL updates.

## Documentation

All user and developer documentation lives under [`docs/`](docs/README.md):

- [Overview & Setup (EN / JA / KO)](docs/README.md)
- [Architecture & UML Reference](docs/architecture-uml.md)
- [Host Protocol v1, Settings, State & CLI](docs/protocol.md)
- [Package Format (`chick-pkg.toml`)](docs/package-format.md)
- [Publishing & Signing Guide](docs/publishing.md)
- [Legacy Difficulty-Table IPFS Rules](docs/legacy-table-ipfs.md)

## Build & Test (JDK 17 with JavaFX)

Requires a JDK 17 distribution that bundles JavaFX 17 (such as Liberica JDK 17 Full `jdk+fx`):

```bash
./gradlew --no-daemon check distZip
```

- Runs all 24 test groups (`chickPkgTest`), bundle documentation link checks (`verifyBundleDocs`), and JAR packaging checks (`verifyJarExcludesHostApi`).
- Produces the installable distribution archive at `build/distributions/chick-pkg-0.1.0.zip`.
