# Publishing & Signing Guide

## 1. Publish from the Standalone Settings Window (`--gui`)

1. Open **External Tools → chick-pkg → Open settings** (or run `chickpkg.Main --gui`) and expand the **Publish package** section (collapsed by default).
2. **Step 1 — Source & Metadata:** Choose the package folder, review or edit `id`, `name`, `version`, `authors` (one author per line so names containing commas roundtrip losslessly), `event` (omitted when blank), `preserve_stagefile`, and `absorb_nested`, and click **Save chick-pkg.toml** (writes `chick-pkg.toml` by temporary-file replacement via TomlJ with `source_sha256` optimistic concurrency; existing `#` comments, blank lines, and unknown keys/tables are preserved). Unsaved metadata changes block **Publish** until saved.
3. **Step 2 — Signing & Distribution (2-Tier Keys):**
   - Select or create an offline **Publisher key (local signing)** via **+ New publisher key** (`<dataDir>/keys/`). Click **Manage keys...** to open the **Key Management** dialog (shows Display name, Role, Kubo sync, Created, and Last used; supports **Rename...**, **Delete...**, **Export recovery code...**, and **Import recovery code...**). Publisher keys are excluded from Kubo import. Store exported recovery codes securely.
   - Toggle **Keep seeding / Expose in MFS** (enabled = pins uploaded root on Kubo and links `/chick-pkg/pub/<id>` with CID guard; disabled = uploads without keeping pin/MFS).
   - Optionally check **Also publish to IPNS**: this reveals the **Pack IPNS key (online pointer)** row (**+ New pack IPNS key**, **Import to Kubo**), filtered to unbound `package` keys or the key already bound to the current package `id`. The offline publisher key signs a delegation (`delegated_ipns`) to that pack IPNS key, and only the pack IPNS key is imported to Kubo (prompting for explicit confirmation showing the probed endpoint and PeerID snapshot whenever the Kubo endpoint is non-loopback, unverified, or has a changed/pending PeerID). CID-only publishing needs only a publisher key.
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

# 3. Sign with an offline publisher key and upload to Kubo (pins + links /chick-pkg/pub/<id> by default)
java -cp "lib/*" chickpkg.Main --cli publish --dir "<dir>" --key my-publisher

# Optional: upload without seeding/MFS (--no-seeding or --no-mfs), or delegate & publish to IPNS using a separate Tier 2 package key
java -cp "lib/*" chickpkg.Main --cli publish --dir "<dir>" --key my-publisher --no-seeding
java -cp "lib/*" chickpkg.Main --cli publish --dir "<dir>" --key my-publisher --ipns --ipns-key my-pack-ipns --lifetime 8760h --confirm-peer "<peerId>"

# Optional: finish IPNS for a CID that is already uploaded and recorded (no re-upload)
java -cp "lib/*" chickpkg.Main --cli publish-ipns-only --id "<id>" --cid "<cid>" --ipns-key my-pack-ipns --lifetime 8760h --confirm-peer "<peerId>"

# Optional: republish an already published id with a different key or folder (refused without this flag)
java -cp "lib/*" chickpkg.Main --cli publish --dir "<dir>" --key other-publisher --allow-republish-change
```

- `publish` runs in two stages. **Prepare:** it checks the package-key binding read-only, scans and validates the folder, computes `files_digest` and `charts_digest`, reuses or creates the signature, and writes `chick-pkg-index.json` **once**, atomically, with the signature embedded (see [Derived Index](package-format.md#derived-index-chick-pkg-indexjson)). It then re-reads the file and verifies it. **Commit:** it binds the package key (`bindPackageId`), uploads, records the CID, pin and MFS link, and finally publishes to IPNS when requested. A failed signing or self-check changes neither `state.json` nor a key binding.
- The upload streams the classified files plus `chick-pkg-index.json` to Kubo `/api/v0/add` via a single 256 KiB buffered multipart stream with the explicit parameters of [section 4](#4-manual-ipfs-upload-profile-unixfs-v1-2025) and **`pin=false`**. Nothing is pinned until the upload has been verified, so a failed or cancelled upload leaves no orphan pin.
- While streaming, the sender hashes (SHA-256) and counts every file and compares the result with the scanned files and with the exact `chick-pkg-index.json` text that passed the self-check (hash and byte count). A file or index that changed between signing and upload stops the publish (`Package changed while uploading: <path>` / `Index changed while uploading`) before anything is recorded. An index larger than 16 MiB is refused (`Package index exceeds size limit`). Only then are the pin, the previous-pin release, the MFS link and the `state.json` record committed together in one short data-lock section, with rollback if a step fails. If replacing an existing MFS link fails midway, the rollback re-checks the actual MFS path and restores the previous link only when the path is empty or holds the CID of this attempt; a different CID is never overwritten. When seeding is kept, the Kubo PeerID is checked before the upload starts, so a long upload cannot fail at its end for that reason.
- Keep the package folder unchanged during upload; stdout returns a single JSON result containing `cid`, `ipnsId` (the delegated package `k51...`, or `""` for CID-only), `ipnsPublished`, `keyName`, optional `keyId`, `signerIpnsId`, `ipnsKeyId`, `ipnsKeyName`, `mfsPath`, and optional `warnings`, while progress logs go to stderr.
- **Partial results.** If IPNS fails after upload, CID/pin/MFS are already persisted in `state.json`. The CLI exits `1` with `{"ok":false,"partial":true,"reason":"…","partialResult":{…},"error":"…"}`. `partialResult` carries the committed `cid` and `reason` is `CANCELLED`, `REMOTE_OUTCOME_UNKNOWN` (the request went out but the answer was lost, so the name may already be updated) or `FAILED`. Complete it with `publish-ipns-only --ipns-key <packageKey>`, which refuses a CID, key or key binding that no longer matches the recorded publication.
- When `Keep seeding / Expose in MFS` is active (default on CLI unless `--no-seeding` / `--no-mfs`), `chick-pkg` links `/chick-pkg/pub/<id>` after checking `/api/v0/files/stat` against the previous recorded `mfsCid` for that PeerID (and re-verifying before replacement). If another CID occupies that path, overwrite is refused and `DRIFT_MFS` is reported.
- **Unchanged republish.** If the package, `id`, `version`, `package_kind`, `delegated_ipns`, base binding and subpackages are unchanged and the signature in the existing `chick-pkg-index.json` still verifies against the same offline `publisher` key, it is reused as is, so the signature and CID stay identical. Otherwise a new signature is made with `signed_at = max(now, previous + 1)`, so a clock that jumped backwards cannot produce a release that clients treat as a rollback.
- **Republish guard.** Adding IPNS to a CID-only release for the first time needs no override if the publisher and folder stay the same. Changing the folder, publisher (`signerIpnsId`) or an established delegation (`ipnsId`) requires `--allow-republish-change`. Check the actual k51 values even if the key names match. The guard remembers the last signer and the last IPNS pointer (`lastSignerIpnsId`, `lastPublishedIpnsId`), so a CID-only release in between does not reset it. A concurrent publication that committed a newer signature during your upload also stops yours.
- **Two-phase publish.** Phase 1 signs with the offline `publisher` key, uploads, and commits the CID, pin and MFS link (with `ipnsPublished = false`). Phase 2 publishes to IPNS using the delegated Tier 2 `package` key. Publications to the same package IPNS name are serialized across processes by a per-IPNS-ID lock (`L1`, taken before the short data lock `L0`), while different names run in parallel. The IPNS call itself (up to 5 minutes) runs **outside** the data lock, so syncs, downloads and `reconcile` are not blocked while it waits. Kubo's answer must report the expected package IPNS ID (`Name`) and, when present, the published `/ipfs/<cid>` (`Value`), or the publish fails.
- **Pending and stale IPNS.** A committed IPNS-delegated CID (`!ipnsId.isBlank()`) that has not reached IPNS keeps `ipnsPublished = false`, and `reconcile` reports it as `IPNS_PENDING` until `publish-ipns-only` (or **Retry IPNS only**) succeeds; CID-only publications (`ipnsId = ""`) never raise `IPNS_PENDING`. If you publish a newer CID while an older IPNS publish is still in flight, the older one never marks the newer release as published; it emits an `IPNS_STALE` warning and leaves the newer release pending.
- A package that still has an unresolved `[[subpackages]]` entry (no `cid` and no `ipns` + `publisher_key` pair) or an unresolved `[sabun]` base cannot be published.

---

## 3. Signing Keys & 2-Tier TUF-Lite Delegation

Ed25519 keys are stored in the portable plugin keystore (`<dataDir>/keys/`, outside package folders) so your publishing identity survives deleting or reinstalling Kubo. `chick-pkg` enforces **2-tier TUF-lite key separation** to separate package signing from Kubo name publication:

```mermaid
flowchart LR
    subgraph Local["Local Machine (<dataDir>/keys/ — owner-only permissions)"]
        PUB["Tier 1: Offline publisher key<br/>NEVER imported to Kubo"]
        PKG["Tier 2: Optional package IPNS key<br/>bound_package_id (1:1) · NEVER signs"]
    end

    subgraph Release["Signed Release (chick-pkg-index.json, embedded v4 signature)"]
        SIG["Signed by publisher key<br/>ipns_id = publisher k51<br/>delegated_ipns = package k51 (optional)"]
    end

    subgraph Kubo["Kubo Node (Local or Remote HTTPS)"]
        IPNS["/api/v0/key/import + /api/v0/name/publish<br/>ipns://<package-k51> -> /ipfs/<cid>"]
    end

    subgraph Consumer["Subscriber Verification (2 Layers)"]
        V1["Layer 1: delegated_ipns == package k51<br/>AND ipns_id != package k51"]
        V2["Layer 2: Valid Ed25519 v4 sig<br/>key_scope == publisher · TOFU pin on ipns_id"]
    end

    PUB -->|"signs chick-pkg-sig-v4"| SIG
    PKG -.->|"delegated_ipns k51"| SIG
    PKG -->|"key-import-kubo (loopback / HTTPS+Bearer)"| IPNS
    IPNS --> V1
    SIG --> V1
    V1 --> V2
```

- **Tier 1 — Offline `publisher` key:** Signs the `signature` object of `chick-pkg-index.json` (`chick-pkg-sig-v4`) for any number of packages and optionally delegates to a Tier 2 key via `delegated_ipns`. Strictly **offline-only**: exporting or importing a `publisher` key to Kubo is refused (`Publisher keys are offline-only and cannot be imported to Kubo`), and `reconcile` never expects publisher keys on Kubo.
- **Tier 2 — Online `package` key (optional):** Bound 1:1 to a single package ID via `bound_package_id` (either at creation with `--bind-package` or on first delegation; any other `id` is refused with `Key already bound to <id>`). Used exclusively for Kubo IPNS import/publishing and **cannot sign packages** (`Package signing requires an offline publisher key`).
- **Separated metadata & hardened storage:** Each key is stored as two files — `<keyId>.meta.json` (public metadata only: `key_id`, mutable Unicode `display_name`, Kubo-safe `kubo_key_name`, `key_scope`, `public_key`, `ipns_id`, `created_at_epoch_ms`, `last_used_at_epoch_ms`, `sync_state`, optional `bound_package_id`) and `<keyId>.json` (adds `private_key_pkcs8`). Listing paired keys reads the sidecars. Legacy detection parses unpaired JSON, which may contain a private key. Schema-2 secrets without a sidecar are skipped on listing and rejected on load. The files are written separately under `L0` with best-effort owner-only permissions (POSIX `0600` / `0700` on `keys/`, or Windows `AclFileAttributeView` owner-only ACLs on NTFS).
- **Crypto agility & key integrity:** Keystore records and the embedded signature record `key_algo = "ed25519"` and `key_format = "pem-pkcs8-cleartext"`, and both values are part of the signed payload. In the signature, `key_format` is an opaque wire token: it does not describe how your key is stored locally, and changing the local storage does not change it. Key loading and PEM export check the sidecar against the secret for key ID, scope, binding, algorithm, format, public key and IPNS ID. The private key must pass a probe signature check. After writing `chick-pkg-index.json`, the signer self-verifies the written file.
- **Reserved names:** The name `self` (any case) is reserved by Kubo and rejected for `key_id`, `kubo_key_name`, and `display_name`.
- **Encrypted recovery codes (`chickpkg-key-v1:`):** Export any key into a single-line encrypted string (`PBKDF2WithHmacSHA256` 210,000 iterations + `AES-256-GCM`, passphrase ≥ 8 characters) via **Manage keys... → Export recovery code...** or `--cli key-export-recovery` for safe offline backup or device migration. Importing (`key-import-recovery`) checks the 16 KiB limit before decoding, validates the v1 transport and schema-2 descriptors, verifies the key pair and never overwrites an existing key.
- **Private key transfer protection (package keys only):** `--cli key-import-kubo` (and IPNS publish auto-import) accepts only Tier 2 `package` keys, generates PKCS#8 PEM on the fly, and sends it to `/api/v0/key/import?format=pem-pkcs8-cleartext` under `kubo_key_name`. It is **idempotent** when Kubo already holds the same `k51...` key, fails on name collision with a different key, requires `--confirm-peer <peerId>` on remote/changed peers, and is **strictly refused over plain remote HTTP** (only loopback or `https://` + `auth_token_env` is allowed).

| Command | Purpose |
| --- | --- |
| `--cli key-gen --name <displayName> [--scope publisher\|package] [--bind-package <id>]` | Generates a new Ed25519 key pair (`<keyId>.meta.json` + `<keyId>.json`) in `<dataDir>/keys/`. |
| `--cli key-list` | Lists public key profiles from `.meta.json` (`key_id`, `display_name`, `kubo_key_name`, `key_scope`, `public_key`, `ipns_id`, `sync_state`, `bound_package_id`) or from legacy single-file records, returning public fields only. |
| `--cli key-rename --id <keyIdOrName> --name <newDisplayName>` | Renames a key's human-readable `display_name` while keeping `key_id` and `kubo_key_name` immutable. |
| `--cli key-delete --id <keyIdOrName>` | Deletes both `<keyId>.meta.json` and `<keyId>.json` from `<dataDir>/keys/`. |
| `--cli key-export-recovery --id <keyIdOrName> --passphrase-env <ENV>` | Encrypts a key into a 1-line `chickpkg-key-v1:` recovery code using the passphrase in `<ENV>` (≥ 8 chars). |
| `--cli key-import-recovery --code <code> --passphrase-env <ENV>` | Decrypts, verifies, and imports a `chickpkg-key-v1:` recovery code without overwriting existing keys. |
| `--cli key-import-kubo --name <packageKeyOrId> [--confirm-peer <peerId>]` | Imports a Tier 2 `package` key into Kubo under `kubo_key_name` (loopback or HTTPS+Bearer only; refuses offline `publisher` keys). |
| `--cli sign --dir <path> --key <publisherKey> [--ipns-key <packageKey>]` | Signs the package offline with a `publisher` key (`--ipns-key` embeds the `package` key's canonical lowercase k51 as `delegated_ipns` and binds that key to the package ID after the self-check) and writes `chick-pkg-index.json` with the embedded signature. Reports `authoring_state: "SIGNED"`. |
| `--cli verify-sig --dir <path> [--trusted <key\|k51...>]` | Verifies the embedded signature locally against the current files, charts, `id`, `version`, `package_kind`, `key_scope` (`publisher`), `delegated_ipns`, base binding and subpackages. Reports `authoring_state`: `SIGNED`, `DIRTY`, `INVALID`, or `INDEXED`. |

### Authoring vs. Publication State

Two states are tracked independently, so a package can be locally modified while its last upload stays live:

| Axis | Values |
| --- | --- |
| Local authoring (`authoring_state`) | `DRAFT` (no `chick-pkg.toml`) → `INDEXED` (no signature) → `SIGNED` → `DIRTY` after an indexed file or the metadata changes, or `INVALID` for a broken signature. Re-signing returns `DIRTY` and `INVALID` to `SIGNED`. Files excluded by ignore rules never cause `DIRTY`. |
| Publication | `UNPUBLISHED` → `UPLOADING` → `CID_COMMITTED` → `PUBLISHED_CID` (CID only), `PARTIAL_CID_ONLY` (IPNS failed or was cancelled) or `PUBLISHED_IPNS`. `PARTIAL_CID_ONLY` becomes `PUBLISHED_IPNS` through `publish-ipns-only`. |

The saved publication record keeps, besides `cid`, `keyId`, `keyName`, `signerIpnsId`, optional `ipnsKeyId`, `ipnsKeyName`, and `ipnsId`, the `publishedFilesDigest`, the `signedAtEpochMs` of the uploaded signature, `lastSignerIpnsId`, `lastPublishedIpnsId` and the `cidProfile` (`unixfs-v1-2025`).

Back up your keys securely (using encrypted `chickpkg-key-v1:` recovery codes or an offline backup of `<dataDir>/keys/`): secret files `<keyId>.json` store Base64-encoded cleartext PKCS#8 DER (`private_key_pkcs8`), and losing a publisher key breaks update continuity for subscribers.

### Rollback, Downgrade & Subpackage Chain Protection
- The embedded `chick-pkg-sig-v4` payload (length-prefixed frames, every frame always present) covers `signed_at_epoch_ms`, package `id`, `version`, `package_kind`, `key_algo`, `key_format`, `key_scope` (`publisher`), `public_key`, `ipns_id`, `delegated_ipns`, `files_digest`, `charts_digest`, the `[sabun]` base binding and all `[[subpackages]]` references. `files_digest` covers `chick-pkg.toml` and every payload file, but not `chick-pkg-index.json` itself. `charts_digest` covers every chart's path, SHA-256, MD5 and base-chart hashes.
- A reader refuses an unsupported `payload_version` and any unknown signature member. It never ignores them.
- **2-layer verification for `ipns://<package-k51>` subscriptions:** Layer 1 verifies `envelope.delegated_ipns == <package-k51>` and `envelope.ipns_id != <package-k51>`; Layer 2 verifies the offline `publisher` Ed25519 signature over `chick-pkg-sig-v4` and pins `rec.trustedIpnsId = envelope.ipns_id` via TOFU on first sync, rejecting any subsequent signer swap. The same 2-layer check runs during `--cli verify-offline`.

**Moving from signature format v3.** `v0.1.0` does not read, convert or fall back to packages that carry a separate `chick-pkg-sig.json` (`chick-pkg-sig-v3`).

- *Publishers:* delete the old `chick-pkg-sig.json` from the package folder and publish again with `v0.1.0` or later, **using the same publisher key**. Subscribers then receive it as a normal update.
- *Subscribers:* `inspect`, `sync` and the GUI stop with the same distinct `v3 unsupported; republish with v4` message, which asks for a republish by the publisher. Installed files, the subscription and the pinned publisher are kept, and the next sync after the republish continues normally.

**What to check before installing.** Two-tier delegation protects all existing subscribers who retain their pinned offline `publisher` key from forged releases after an online `package` key compromise. An attacker could still redirect the pointer or interrupt updates. On first contact with `ipns://<package-k51>`, publisher TOFU can accept an attacker's first valid signature. Preconfiguring a `trusted_publisher` pin is deferred to v0.1.x.

1. **Cross-check official sources.** Publish and compare the full `ipns://` address or CID and the publisher k51 on both the event page and the author's official repository or social account.
2. **Inspect before installing.** For IPNS, use `--cli inspect` where supported or sync an `index_only` subscription first. Compare `ipns_id` with the official publisher k51 and `delegated_ipns` with the address, then review the chart list. Index sync can already pin the first signer. Stop on a mismatch before downloading songs.

**Update checks**

- Clients reject unsigned downgrades of previously signed packages, package `id` swaps, releases whose `signed_at_epoch_ms` moves backwards, and a different release signed at exactly the same `signed_at_epoch_ms` as the installed one (enforced on subscribed sync and on signed on-demand packages). The same checks cover the signed `version`, `package_kind` and `key_scope`. New signatures advance the last known timestamp. Keep the signing machine’s clock accurate.
- **Snapshot vs. subscription trust:** Each subscription in `config.toml` has a `source_kind`. A **`snapshot`** (a literal CID) is self-certifying: the signature is optional, and a different CID is a different snapshot, so no rollback or signer history is carried between snapshots. A **`subscription`** (IPNS, `k51...` key or DNSLink) follows a mutable name, so a release **must** be signed, the first valid signature pins the signer (TOFU), and the rollback, same-timestamp and package-ID checks above apply to every update. A configured kind that disagrees with the address, or that differs from the kind recorded at install time, is refused (`Source kind does not match address` / `Source kind changed; use explicit source conversion`). The explicit service operation `convertSubscriptionSource` changes the source, kind or mode. When `snapshot` is involved (switching to or from `snapshot`, or changing a `snapshot` CID), it performs a trust reset (deleting the stored index and stat cache and clearing the pinned signer, while keeping installed files and pins) and requires explicit confirmation (`Snapshot source change requires confirmation`). When both old and new kinds are `subscription` and the pointer address changes, it requires explicit confirmation (`Package pointer change requires confirmation; the trusted publisher will be retained`), clears cached generation artifacts, and retains the pinned publisher trust so the next sync still enforces the same publisher identity. A DNSLink or CID never counts as the same signer as a `k51...` key.
- **Offline self-verification:** `--cli verify-offline --id <id> [--mode full|non_bga|installed_only]` re-checks an installed package against its stored index and the signature embedded in it, with no Kubo and no network, in two stages. First the stored generation (index, both digests, embedded signature, signer and recorded trust) must agree. Then every installed file is read and hashed (the stat cache is never used). `full` checks all indexed files, `non_bga` skips BGA files and `installed_only` checks only files recorded as installed (`MANAGED`) and reports installed files that the index does not list. Result `status`: `PASS` (everything matches, exit `0`), `DRIFT` (files you modified or deleted, recorded as `MODIFIED_BY_USER` / `USER_DELETED`), `INCOMPLETE` (files missing, no stored signature, a pending transaction or a changed `ipfs_root`) or `FAIL` (a tampered file, a bad signature, or a stored generation that disagrees with the pinned signer). Anything but `PASS` exits `1`. The lists `driftFiles`, `missingFiles` and `tamperedFiles` name the affected paths.
- **Subpackages:** Fixed `cid` children are pinned by the parent signature; dynamic children name both `publisher_key` (the child's publisher key, written in its `publisher_key_format`) and `ipns` (its package pointer), and the child's signature must match both. Chain verification is provided via `PackageSigner.verifySubpackageChain` (Stage 1 library/local verification; automatic recursive remote sync is planned for Stage 2).

---

## 4. Manual IPFS Upload Profile (`unixfs-v1-2025`)

A CID depends on the import parameters as well as on the bytes. `chick-pkg` `v0.1.0` sends exactly these nine parameters to `/api/v0/add` and records them as `cidProfile = "unixfs-v1-2025"`:

`wrap-with-directory=true`, `cid-version=1`, `hash=sha2-256`, `raw-leaves=true`, `chunker=size-1048576`, `trickle=false`, `max-file-links=1024`, `max-directory-links=0`, `max-hamt-fanout=256`

If you run `ipfs add` manually instead of `--cli publish`, use the equivalent command below (matching Kubo 0.43.1 `ipfs config profile apply unixfs-v1-2025` / IPIP-0499) so unchanged files keep identical CIDs across revisions. `-r "<dir>"` already produces the root directory, so do not add `--wrap-with-directory`, and the trickle layout is off unless you request it:

```bash
ipfs add -r --cid-version=1 --hash=sha2-256 --raw-leaves --chunker=size-1048576 \
  --max-file-links=1024 --max-directory-links=0 --max-hamt-fanout=256 "<dir>"
```

Node settings that `/api/v0/add` does not expose — under `unixfs-v1-2025`, `Import.UnixFSHAMTDirectorySizeEstimation = "block"`, `Import.UnixFSHAMTDirectorySizeThreshold = "256KiB"`, and `Import.UnixFSPBNodeFieldOrder = "links-first"` — can also change a CID. Any future change to the nine parameters must use a new `cidProfile` name; parameters never change silently under the same label. A different CID alone does not mean that the content changed.

A manual upload sends everything in the folder, including files that `chick-pkg` would ignore. Run `--cli sign` first and upload a folder that contains only the files listed by `--cli scan-local` plus `chick-pkg-index.json`.

Avoid variable chunkers (`rabin`, `buzhash`), which break deterministic CID reuse. Note that Singularity `balanced-packed` layouts for packs > 1 GiB can also produce different CIDs.

---

## 5. Addressing & Updates (CID-First)

1. **CID (primary, self-describing):** A root CID contains `chick-pkg.toml`, `chick-pkg-index.json` (with the embedded signature), and all pack files — always sufficient on its own.
2. **DNSLink (recommended for curated packs):** Publish `_dnslink.<domain>` TXT (`dnslink=/ipfs/<cid>`) with a 60-second TTL, ideally delegated via `CNAME` to a CI-managed zone.
3. **IPNS (`k51...`, optional):** Kubo's default IPNS record lifetime is 48 hours. Publish with a long lifetime (for example `--lifetime 8760h` or `6480h`), republish periodically, and/or use Delegated Routing V1. Clients retain the last known good CID on resolution failure.

### Updating an Existing Release
1. Edit song files and bump `version` (`<year>-<month>-<day>-<tag>`, e.g. `2026-1-5-r1` or `2026-12-28-r1`).
2. Re-run `--cli scan-local`, then publish via the launcher panel or `--cli publish` (or `--cli sign` + the `ipfs add` command of section 4).
3. Share the new CID or update DNSLink/IPNS. Clients reuse unchanged files via 3-way SHA-256 diff, preserve `UNTRACKED` files unless colliding with an incoming path, and back up conflicting user-edited files to non-colliding `.orig` copies when `preserve_orig = true`.

See also: [Overview & Setup](README.md), [Package Format](package-format.md), [Protocol & CLI](protocol.md), [Architecture & UML](architecture-uml.md).
