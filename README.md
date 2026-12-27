# chick-pkg

Standalone IPFS BMS song-downloader and publisher plugin for [beatoraja](https://github.com/exch-bms2/beatoraja).

- Pure Java 17 (zero external runtime Maven dependencies).
- Implements the beatoraja external tool protocol v1 (`song.download`, `library.notify`).
- Documentation lives under [`docs/`](docs/README.md):
  - [Overview & Setup](docs/README.md)
  - [Architecture & UML](docs/architecture-uml.md)
  - [Package Format (`chick-pkg.toml`)](docs/package-format.md)
  - [Publishing Guide](docs/publishing.md)
  - [Protocol & CLI Reference](docs/protocol.md)
  - [Legacy Table IPFS Hints](docs/legacy-table-ipfs.md)

## Build & Test (JDK 17)

```bash
./gradlew check distZip
```

The distribution archive is written to `build/distributions/chick-pkg-0.1.0.zip`.