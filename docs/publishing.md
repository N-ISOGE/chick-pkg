# Publishing & Signing Guide

## 1. Publish from the Standalone Settings Window (`--gui`)

1. Open **External Tools → chick-pkg → Open settings** (or run `chickpkg.Main --gui`) and expand the **Publish package** section (collapsed by default).
2. **Step 1 — Source & Metadata:** Choose the package folder, review or edit `id`, `name`, `version`, `authors` (one author per line so names containing commas roundtrip losslessly), `event` (omitted when blank), `preserve_stagefile`, and `absorb_nested`, and click **Save chick-pkg.toml** (writes `chick-pkg.toml` atomically via TomlJ with `source_sha256` optimistic concurrency; existing `#` comments, blank lines, and unknown keys/tables are preserved). Unsaved metadata changes block **Publish** until saved.
3. **Step 2 — Signing & Distribution:**
   - Select or generate an Ed25519 signing key (`<dataDir>/keys/`, choosing `publisher` or `package` scope in the New Key dialog).
   - Toggle **Keep seeding / Expose in MFS** (enabled = pins uploaded root on Kubo and links `/chick-pkg/pub/<id>` with CID guard; disabled = uploads without keeping pin/MFS).
   - Optionally check **Also publish to IPNS** (prompts for explicit confirmation showing the probed endpoint and PeerID snapshot whenever the Kubo endpoint is non-loopback, unverified, or has a changed/pending PeerID). IPNS publication needs a `package`-scope key (see [Key scope](#3-signing-keys--security-boundaries)). With a `publisher` key the publish stops before signing with `IPNS publishing requires a package key`. A `publisher` key can still publish the CID alone.
4. **Step 3 — Live Progress & Published Output:** While publishing (`Signing → Uploading → MFS → IPNS`), a scrollable multi-job `PublishBanner` at the top of the **Publish package** section (right above Step 1) tracks each in-session publish attempt with its own progress bar and state-specific actions (**Cancel**, **Retry IPNS only**, **Copy CID**, **Add to subscriptions**, **Retry**, and `×` to dismiss). CID, pins, and MFS are saved to `state.json` **before** IPNS publishing — if IPNS fails or is cancelled, the uploaded CID is preserved and can be completed without re-uploading via **Retry IPNS only** (which refuses stale CID rollbacks).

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

# Optional: upload without seeding/MFS, or also publish to IPNS (needs a package-scope key; --confirm-peer required on remote/changed peers)
java -cp "lib/*" chickpkg.Main --cli publish --dir "<dir>" --key my-publisher --no-mfs
java -cp "lib/*" chickpkg.Main --cli publish --dir "<dir>" --key my-package-key --ipns --lifetime 8760h --confirm-peer <peerId>

# Optional: finish IPNS for a CID that is already uploaded and recorded (no re-upload)
java -cp "lib/*" chickpkg.Main --cli publish-ipns-only --id <id> --cid <cid> --key my-package-key --lifetime 8760h --confirm-peer <peerId>

# Optional: republish an already published id with a different key or folder (refused without this flag)
java -cp "lib/*" chickpkg.Main --cli publish --dir "<dir>" --key other-key --allow-republish-change
```

- `publish` first writes the derived package index `chick-pkg-index.json` into the package folder (see [Derived Index](package-format.md#derived-index-chick-pkg-indexjson)), then signs, then streams classified files plus `chick-pkg-index.json` and `chick-pkg-sig.json` to Kubo `/api/v0/add` via a single 256 KiB buffered multipart stream with `cid-version=1`, `raw-leaves=true`, `chunker=size-1048576`, `wrap-with-directory=true` and **`pin=false`**. Nothing is pinned until the upload has been verified, so a failed or cancelled upload leaves no orphan pin.
- While streaming, the sender hashes (SHA-256) and counts every file and compares the result with the signed index, with the `chick-pkg-sig.json` text and with the generated `chick-pkg-index.json` text (hash and byte count). A file, signature or index that changed between signing and upload stops the publish (`Package changed while uploading: <path>` / `Signature changed while uploading` / `Index changed while uploading`) before anything is recorded. An index larger than 16 MiB is refused (`Package index exceeds size limit`). Only then are the pin, the previous-pin release, the MFS link and the `state.json` record committed together in one short data-lock section, with rollback if a step fails. If replacing an existing MFS link fails midway, the rollback re-checks the actual MFS path and restores the previous link only when the path is empty or holds the CID of this attempt; a different CID is never overwritten. When seeding is kept, the Kubo PeerID is checked before the upload starts, so a long upload cannot fail at its end for that reason.
- Keep the package folder unchanged during upload; stdout returns a single JSON result containing `cid`, `ipnsId`, `ipnsPublished`, `mfsPath`, and optional `warnings`, while progress logs go to stderr.
- **Partial results.** If IPNS fails after upload, CID/pin/MFS are already persisted in `state.json`. The CLI exits `1` with `{"ok":false,"partial":true,"reason":"…","partialResult":{…},"error":"…"}`. `partialResult` carries the committed `cid` and `reason` is `CANCELLED`, `REMOTE_OUTCOME_UNKNOWN` (the request went out but the answer was lost, so the name may already be updated) or `FAILED`. Complete it with `publish-ipns-only`, which refuses a CID, key or key binding that no longer matches the recorded publication.
- When `Keep seeding / Expose in MFS` is active (default on CLI unless `--no-mfs`), `chick-pkg` links `/chick-pkg/pub/<id>` after checking `/api/v0/files/stat` against the previous recorded `mfsCid` for that PeerID (and re-verifying before replacement). If another CID occupies that path, overwrite is refused and `DRIFT_MFS` is reported.
- **Unchanged republish.** If the package, `id`, `version`, scope and subpackages are unchanged and the existing `chick-pkg-sig.json` still verifies against the same key, it is reused as is, so the signature and CID stay identical. Otherwise a new signature is made with `signed_at = max(now, previous + 1)`, so a clock that jumped backwards cannot produce a release that clients treat as a rollback.
- **Republish guard.** Publishing an already published `id` with a different key name or a different folder is refused with `Changing publication key or folder requires --allow-republish-change` unless you pass that flag. A concurrent publication that committed a newer signature during your upload also stops yours.
- **Two-phase publish.** Phase 1 uploads and commits the CID, pin and MFS link (with `ipnsPublished = false`). Phase 2 publishes to IPNS. Publications to the same IPNS name are serialized across processes by a per-IPNS-ID lock (`L1`, taken before the short data lock `L0`), while different names run in parallel. The IPNS call itself (up to 5 minutes) runs **outside** the data lock, so syncs, downloads and `reconcile` are not blocked while it waits. Kubo's answer must report the expected IPNS ID (`Name`) and, when present, the published `/ipfs/<cid>` (`Value`), or the publish fails.
- **Pending and stale IPNS.** A committed CID that has not reached IPNS keeps `ipnsPublished = false`, and `reconcile` reports it as `IPNS_PENDING` until `publish-ipns-only` (or **Retry IPNS only**) succeeds. If you publish a newer CID while an older IPNS publish is still in flight, the older one never marks the newer release as published; it emits an `IPNS_STALE` warning and leaves the newer release pending.
- A package that still has an unresolved `[[subpackages]]` entry (no `cid`, `ipns` or `public_key`) cannot be published.

---

## 3. Signing Keys & Security Boundaries

Ed25519 signing keys are generated and stored in the plugin keystore (`<dataDir>/keys/`, outside package folders) so your publishing identity survives deleting or reinstalling Kubo.

- **Crypto agility:** Both keystore records and `chick-pkg-sig.json` explicitly record `key_algo = "ed25519"` and `key_format = "pem-pkcs8-cleartext"` inside the signed payload. Unsupported algorithms are rejected rather than guessed.
- **Key scope (`key_scope`):** `"publisher"` (default — one key signs multiple packs) or `"package"` (one key per package). Omitting `key_scope` in `chick-pkg.toml` inherits the key's scope; an explicit mismatch is rejected at signing time.
  - A **`package`** key is bound 1:1 to a package: the first signature or publication records the package `id` in the key file as `bound_package_id`, and any other `id` is refused afterwards (`Key already bound to <id>`). Only a `package` key can publish that package directly to IPNS.
  - A **`publisher`** key proves the author's identity across many packages. It can sign and publish CIDs but cannot publish a single package to IPNS, so one name can never be overwritten by a different package.
- **Key integrity:** On every load, signing and export, the key's public half, its `k51...` IPNS ID and its private half must agree (a probe signature must verify); otherwise the key is refused with `Ed25519 key pair mismatch`. Right after writing a signature the signer verifies it again and checks that the file on disk is the signature it created.
- **Reserved names:** The key name `self` (any case) is Kubo's own identity and is rejected when generating, loading or importing keys.
- **Private key transfer protection:** `--cli key-import-kubo` (and IPNS publish auto-import) generates PKCS#8 PEM on the fly and sends it to `/api/v0/key/import?format=pem-pkcs8-cleartext`. It is **idempotent** when Kubo already holds the same `k51...` key, fails on name collision with a different key, requires `--confirm-peer <peerId>` on remote/changed peers, and is **strictly refused over plain remote HTTP** (only loopback or `https://` + `auth_token_env` is allowed).

| Command | Purpose |
| --- | --- |
| `--cli key-gen --name <name> [--scope publisher\|package]` | Generates a new Ed25519 key in `<dataDir>/keys/`. |
| `--cli key-list` | Lists keys (`key_algo`, `key_format`, `key_scope`, public key, `k51...` IPNS ID). |
| `--cli key-import-kubo --name <name> [--confirm-peer <peerId>]` | Imports the key into Kubo under the exact same `k51...` ID (loopback or HTTPS+Bearer only). |
| `--cli sign --dir <path> --key <name>` | Signs the package offline and writes `chick-pkg-sig.json`. Reports `authoring_state: "SIGNED"`. |
| `--cli verify-sig --dir <path> [--trusted <key\|k51...>]` | Verifies `chick-pkg-sig.json` locally against the current files, `id`, `version`, `key_scope` and subpackages. Reports `authoring_state`: `SIGNED`, `DIRTY` (genuine signature, but files or subpackages changed since signing), `INVALID` (corrupt, unsupported, untrusted or mismatching signature) or `INDEXED` (not signed yet). |

### Authoring vs. Publication State

Two states are tracked independently, so a package can be locally modified while its last upload stays live:

| Axis | Values |
| --- | --- |
| Local authoring (`authoring_state`) | `DRAFT` (no `chick-pkg.toml`) → `INDEXED` (no signature) → `SIGNED` → `DIRTY` after an indexed file or the metadata changes, or `INVALID` for a broken signature. Re-signing returns `DIRTY` and `INVALID` to `SIGNED`. Files excluded by ignore rules never cause `DIRTY`. |
| Publication | `UNPUBLISHED` → `UPLOADING` → `CID_COMMITTED` → `PUBLISHED_CID` (CID only), `PARTIAL_CID_ONLY` (IPNS failed or was cancelled) or `PUBLISHED_IPNS`. `PARTIAL_CID_ONLY` becomes `PUBLISHED_IPNS` through `publish-ipns-only`. |

The saved publication record keeps, besides `cid` and the key, the `publishedFilesDigest`, the `signedAtEpochMs` of the uploaded signature and a `cidProfile` marker.

Back up `<dataDir>/keys/` securely: keys are stored on disk as JSON containing Base64-encoded cleartext PKCS#8 DER (`private_key_pkcs8`, exported as `pem-pkcs8-cleartext` on Kubo import), and losing a key breaks update continuity for subscribers.

### Rollback, Downgrade & Subpackage Chain Protection
- `chick-pkg-sig.json` (`SIG_SCHEMA = 1`, v2 length-prefixed payload) covers `signed_at_epoch_ms`, package `id`, file digest, and all `[[subpackages]]` declarations. The file digest covers `chick-pkg.toml` and every payload file, but never `chick-pkg-index.json` or `chick-pkg-sig.json` themselves.
- Clients reject unsigned downgrades of previously signed packages, package `id` swaps, releases whose `signed_at_epoch_ms` moves backwards, and a different release signed at exactly the same `signed_at_epoch_ms` as the installed one (enforced on subscribed sync and on-demand packages containing `chick-pkg-sig.json`). The same checks cover the signed `version` and an explicit `key_scope`, which must equal the metadata in the package. The signer never reuses or lowers a timestamp for the same package, but sign on a machine with an accurate clock anyway.
- **Snapshot vs. subscription trust:** Each subscription in `config.toml` has a `source_kind`. A **`snapshot`** (a literal CID) is self-certifying: the signature is optional, and a different CID is a different snapshot, so no rollback or signer history is carried between snapshots. A **`subscription`** (IPNS, `k51...` key or DNSLink) follows a mutable name, so an indexed release **must** be signed, the first valid signature pins the signer (TOFU), and the rollback, same-timestamp and package-ID checks above apply to every update. A configured kind that disagrees with the address, or that differs from the kind recorded at install time, is refused (`Source kind does not match address` / `Source kind changed; use explicit source conversion`). The explicit service operation `convertSubscriptionSource` changes the source, kind or mode. Changing the kind or the signer resets the stored trust (it deletes the stored index, signature and stat cache and clears the pinned signer, but keeps installed files and pins) and requires explicit confirmation (`Source kind or signer change requires confirmation`). A DNSLink or CID never counts as the same signer as a `k51...` key.
- **Offline self-verification:** `--cli verify-offline --id <id> [--mode full|non_bga|installed_only]` re-checks an installed package against its stored index and signature with no Kubo and no network, in two stages. First the stored generation (index, signature, signer and recorded trust) must agree. Then every installed file is read and hashed (the stat cache is never used). `full` checks all indexed files, `non_bga` skips BGA files and `installed_only` checks only files recorded as installed (`MANAGED`) and reports installed files that the index does not list. Result `status`: `PASS` (everything matches, exit `0`), `DRIFT` (files you modified or deleted, recorded as `MODIFIED_BY_USER` / `USER_DELETED`), `INCOMPLETE` (files missing, an index/signature pair from different generations, a pending transaction or a changed `ipfs_root`) or `FAIL` (a tampered file, a bad signature, or a stored generation that disagrees with the pinned signer). Anything but `PASS` exits `1`. The lists `driftFiles`, `missingFiles` and `tamperedFiles` name the affected paths.
- **Subpackages:** Fixed `cid` children are pinned by the parent signature; dynamic `ipns` / `public_key` child chain verification is provided via `PackageSigner.verifySubpackageChain` (Stage 1 library/local verification; automatic recursive remote sync is planned for Stage 2).

---

## 4. Manual IPFS Upload Profile (`unixfs-v1-2025`)

If you run `ipfs add` manually instead of `--cli publish`, use the IPIP-0499 `unixfs-v1-2025` profile (CIDv1, 1 MiB fixed chunks, raw leaves, balanced width 1024, HAMT > 256 KiB) so unchanged files keep identical CIDs across revisions:

```bash
ipfs add -r --profile=unixfs-v1-2025 "<dir>"
```

Avoid variable chunkers (`rabin`, `buzhash`), which break deterministic CID reuse. Note that Singularity `balanced-packed` layouts for packs > 1 GiB can produce different CIDs from standard `unixfs-v1-2025`.

---

## 5. Addressing & Updates (CID-First)

1. **CID (primary, self-describing):** A root CID contains `chick-pkg.toml`, `chick-pkg-index.json`, `chick-pkg-sig.json`, and all pack files — always sufficient on its own.
2. **DNSLink (recommended for curated packs):** Publish `_dnslink.<domain>` TXT (`dnslink=/ipfs/<cid>`) with a 60-second TTL, ideally delegated via `CNAME` to a CI-managed zone.
3. **IPNS (`k51...`, optional):** Kubo's default IPNS record lifetime is 48 hours. Publish with a long lifetime (for example `--lifetime 8760h` or `6480h`), republish periodically, and/or use Delegated Routing V1. Clients retain the last known good CID on resolution failure.

### Updating an Existing Release
1. Edit song files and bump `version` (`<year>-<month>-<day>-<tag>`, e.g. `2026-1-5-r1` or `2026-12-28-r1`).
2. Re-run `--cli scan-local`, then publish via the launcher panel or `--cli publish` (or `--cli sign` + `ipfs add -r --profile=unixfs-v1-2025`).
3. Share the new CID or update DNSLink/IPNS. Clients reuse unchanged files via 3-way SHA-256 diff, preserve `UNTRACKED` files unless colliding with an incoming path, and back up conflicting user-edited files to non-colliding `.orig` copies when `preserve_orig = true`.

See also: [Overview & Setup](README.md), [Package Format](package-format.md), [Protocol & CLI](protocol.md), [Architecture & UML](architecture-uml.md).
