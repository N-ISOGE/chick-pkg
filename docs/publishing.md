# Publishing & Signing Guide

## 1. Publish from the Standalone Settings Window (`--gui`)

1. Open **External Tools → chick-pkg → Open settings** (or run `chickpkg.Main --gui`) and expand the **Publish package** section (collapsed by default).
2. **Step 1 — Source & Metadata:** Choose the package folder, review or edit `id`, `name`, `version`, `authors`, `event`, and `preserve_stagefile`, and click **Save chick-pkg.toml** (writes `chick-pkg.toml` atomically via TomlJ; existing `#` comments, blank lines, and unknown keys/tables are preserved, while the managed metadata keys are updated in place).
3. **Step 2 — Signing & Distribution:**
   - Select or generate an Ed25519 signing key (`<dataDir>/keys/`, i.e. `tools/chick-pkg/data/keys/` in portable bundle mode or `~/.chick-pkg/keys/` in standalone CLI mode).
   - Toggle **Keep seeding / Expose in MFS** (enabled = pins uploaded root on Kubo and links `/chick-pkg/pub/<id>` with CID guard; disabled = uploads without keeping pin/MFS).
   - Optionally check **Also publish to IPNS** (prompts for explicit confirmation and pre-send re-verification whenever the Kubo endpoint is non-loopback, unverified, or has a changed/pending PeerID).
4. **Step 3 — Live Progress & Published Output:** While publishing (`Signing → Uploading → MFS → IPNS`), a collapsible `PublishBanner` above the subscriptions list shows real-time streaming progress and a **Cancel** button. CID, pins, and MFS are saved to `state.json` **before** IPNS publishing — if IPNS fails or is cancelled, the uploaded CID is preserved and can be completed without re-uploading via **Retry IPNS only** (which refuses stale CID rollbacks). Copy the resulting root CID from Step 3 or the banner, or click **Add to subscriptions** to register the published package in the `TreeView` (IPNS IDs appear under the `Published` group).

---

## 2. Publish from the Command Line (`--cli`)

Run from `tools/chick-pkg/` (replace `<dir>` with the package folder):

```sh
# 1. Inspect or synthesize metadata as JSON (keep JSON outside the package folder)
java -cp "lib/*" chickpkg.Main --cli meta-get --dir "<dir>"
java -cp "lib/*" chickpkg.Main --cli meta-save --dir "<dir>" < metadata.json

# 2. Dry-run classification (required sanity check before publishing)
java -cp "lib/*" chickpkg.Main --cli scan-local --dir "<dir>"

# 3. Sign and upload to Kubo (pins + links /chick-pkg/pub/<id> by default)
java -cp "lib/*" chickpkg.Main --cli publish --dir "<dir>" --key my-publisher

# Optional: upload without seeding/MFS, or also publish to IPNS (--confirm-peer required on remote/changed peers)
java -cp "lib/*" chickpkg.Main --cli publish --dir "<dir>" --key my-publisher --no-mfs
java -cp "lib/*" chickpkg.Main --cli publish --dir "<dir>" --key my-publisher --ipns --lifetime 8760h --confirm-peer <peerId>
```

- `publish` streams classified files plus `chick-pkg.sig.json` to Kubo `/api/v0/add` via a single 256 KiB buffered multipart stream with `wrap-with-directory=true`, `cid-version=1`, `hash=sha2-256`, `raw-leaves=true`, `chunker=size-1048576`, `trickle=false`, `max-file-links=1024`, `max-directory-links=0`, `max-hamt-fanout=256`, and `pin=<true|false>` (falling back once without the DAG-shaping flags if a pre-0.35 Kubo daemon responds with HTTP 400).
- Keep the package folder unchanged during upload; stdout returns a single JSON result containing `cid`, `ipnsId`, `ipnsPublished`, `mfsPath`, and optional `warnings`, while progress logs go to stderr. If IPNS fails after upload, CID/pin/MFS are already persisted in `state.json` and the CLI exits non-zero with an error message containing the uploaded CID.
- When `Keep seeding / Expose in MFS` is active (default on CLI unless `--no-mfs`), `chick-pkg` links `/chick-pkg/pub/<id>` after checking `/api/v0/files/stat` against the previous recorded `mfsCid` for that PeerID (and re-verifying before replacement). If another CID occupies that path, overwrite is refused and `DRIFT_MFS` is reported.

---

## 3. Signing Keys & Security Boundaries

Ed25519 signing keys are generated and stored in the plugin keystore (`<dataDir>/keys/`, outside package folders) so your publishing identity survives deleting or reinstalling Kubo.

- **Crypto agility:** Both keystore records and `chick-pkg.sig.json` explicitly record `key_algo = "ed25519"` and `key_format = "pem-pkcs8-cleartext"` inside the signed payload. Unsupported algorithms are rejected rather than guessed.
- **Key scope (`key_scope`):** `"publisher"` (default — one key signs multiple packs) or `"package"` (one key per package). Omitting `key_scope` in `chick-pkg.toml` inherits the key's scope; an explicit mismatch is rejected at signing time.
- **Private key transfer protection:** `--cli key-import-kubo` (and IPNS publish auto-import) generates PKCS#8 PEM on the fly and sends it to `/api/v0/key/import?format=pem-pkcs8-cleartext`. It is **idempotent** when Kubo already holds the same `k51...` key, fails on name collision with a different key, requires `--confirm-peer <peerId>` on remote/changed peers, and is **strictly refused over plain remote HTTP** (only loopback or `https://` + `auth_token_env` is allowed).

| Command | Purpose |
| --- | --- |
| `--cli key-gen --name <name> [--scope publisher\|package]` | Generates a new Ed25519 key in `<dataDir>/keys/`. |
| `--cli key-list` | Lists keys (`key_algo`, `key_format`, `key_scope`, public key, `k51...` IPNS ID). |
| `--cli key-import-kubo --name <name> [--confirm-peer <peerId>]` | Imports the key into Kubo under the exact same `k51...` ID (loopback or HTTPS+Bearer only). |
| `--cli sign --dir <path> --key <name>` | Signs the package offline and writes `chick-pkg.sig.json`. |
| `--cli verify-sig --dir <path> [--trusted <key\|k51...>]` | Verifies `chick-pkg.sig.json` locally. |

Back up `<dataDir>/keys/` securely: keys are stored on disk as JSON containing Base64-encoded cleartext PKCS#8 DER (`private_key_pkcs8`, exported as `pem-pkcs8-cleartext` on Kubo import), and losing a key breaks update continuity for subscribers.

### Rollback, Downgrade & Subpackage Chain Protection
- `chick-pkg.sig.json` (`SIG_SCHEMA = 1`, v2 length-prefixed payload) covers `signed_at_epoch_ms`, package `id`, file digest, and all `[[subpackages]]` declarations.
- Clients reject unsigned downgrades of previously signed packages, package `id` swaps, and releases whose `signed_at_epoch_ms` moves backwards (enforced on subscribed sync and on-demand packages containing `chick-pkg.sig.json`). Always sign on a machine with an accurate clock.
- **Subpackages:** Fixed `cid` children are pinned by the parent signature; dynamic `ipns` / `public_key` child chain verification is provided via `PackageSigner.verifySubpackageChain` (Stage 1 library/local verification; automatic recursive remote sync is planned for Stage 2).

---

## 4. Deterministic IPFS Upload Profile (`unixfs-v1-2025`)

`chick-pkg` uploads to Kubo `/api/v0/add` with the explicit IPIP-0499 `unixfs-v1-2025` DAG-shaping query parameters (`wrap-with-directory=true`, `cid-version=1`, `hash=sha2-256`, `raw-leaves=true`, `chunker=size-1048576`, `trickle=false`, `max-file-links=1024`, `max-directory-links=0`, `max-hamt-fanout=256`, `pin=<true|false>`), with an automatic single retry without the DAG-shaping flags on pre-0.35 Kubo daemons that reject them with HTTP 400.

Kubo applies the `unixfs-v1-2025` profile at the node level via `ipfs config profile apply unixfs-v1-2025` (which also aligns HAMT directory threshold estimation on Kubo v0.40+ for large directories) or via explicit `ipfs add` flags rather than a `profile` query parameter on `/api/v0/add`. If you run `ipfs add` manually instead of `--cli publish`, apply the node profile or pass the explicit flags so unchanged files keep identical CIDs across revisions:

```bash
# Option A: configure the Kubo node with the unixfs-v1-2025 profile (recommended for large directories)
ipfs config profile apply unixfs-v1-2025
ipfs add -r "<dir>"

# Option B: pass explicit unixfs-v1-2025 flags to ipfs add
ipfs add -r --cid-version=1 --hash=sha2-256 --raw-leaves=true --chunker=size-1048576 \
  --trickle=false --max-file-links=1024 --max-directory-links=0 --max-hamt-fanout=256 "<dir>"
```

Avoid variable chunkers (`rabin`, `buzhash`), which break deterministic CID reuse. Note that Singularity `balanced-packed` layouts for packs > 1 GiB can produce different CIDs from standard `unixfs-v1-2025`.

---

## 5. Addressing & Updates (CID-First)

1. **CID (primary, self-describing):** A root CID contains `chick-pkg.toml`, `chick-pkg.sig.json`, and all pack files — always sufficient on its own.
2. **DNSLink (recommended for curated packs):** Publish `_dnslink.<domain>` TXT (`dnslink=/ipfs/<cid>`) with a 60-second TTL, ideally delegated via `CNAME` to a CI-managed zone.
3. **IPNS (`k51...`, optional):** Kubo's default IPNS record lifetime is 48 hours. Publish with a long lifetime (for example `--lifetime 8760h` or `6480h`), republish periodically, and/or use Delegated Routing V1. Clients retain the last known good CID on resolution failure.

### Updating an Existing Release
1. Edit song files and bump `version` (`<year>-<month>-<day>-<tag>`, e.g. `2026-1-5-r1` or `2026-12-28-r1`).
2. Re-run `--cli scan-local`, then publish via the launcher panel or `--cli publish` (or `--cli sign` + `ipfs add -r` with the `unixfs-v1-2025` profile or explicit flags from Section 4).
3. Share the new CID or update DNSLink/IPNS. Clients reuse unchanged files via 3-way SHA-256 diff, preserve `UNTRACKED` files unless colliding with an incoming path, and back up conflicting user-edited files to non-colliding `.orig` copies when `preserve_orig = true`.

See also: [Overview & Setup](README.md), [Package Format](package-format.md), [Protocol & CLI](protocol.md), [Architecture & UML](architecture-uml.md).
