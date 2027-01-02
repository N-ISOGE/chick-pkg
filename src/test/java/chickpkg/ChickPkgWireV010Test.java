package chickpkg;

import chickpkg.crypto.ChickPkgKeyStore;
import chickpkg.crypto.KeyScope;
import chickpkg.crypto.PackageSigner;
import chickpkg.crypto.PublisherKeyCodec;
import chickpkg.ipfs.PathSafety;
import chickpkg.json.JsonCodec;
import chickpkg.pkg.*;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;

final class ChickPkgWireV010Test {
    private ChickPkgWireV010Test() {}

    // Signing and Trust, section 7. Keep this independent of the producer.
    private static final String GOLDEN = """
            {
              "schemaVersion": 1,
              "id": "demo",
              "version": "2026-1-5-r1",
              "package_kind": "pack",
              "toml": {"path":"chick-pkg.toml","fileSize":333,"sha256":"ce8e2692668a8d625467e7d4d61f02bedff58cc25b7a7553f2f20588f66ccfd0","category":"other","preserve":false},
              "charts": [
                {"path":"s/a.bms","md5":"900150983cd24fb0d6963f7d28e17f72","sha256":"ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad","org_md5":["d41d8cd98f00b204e9800998ecf8427e"]}
              ],
              "files": [
                {"path":"s/a.bms","fileSize":3,"sha256":"ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad","category":"chart","preserve":false}
              ],
              "subpackages": [
                {"id":"art","path":"絵","ipns":"k51qzi5uqu5dmgzhp7n1yf37vqiaa9120i9f52c67s2jjxkghlckplsbn0jrxh","publisher_key":"k51qzi5uqu5dljtg5upm7x7ugan9lql3ewyknv4r4mhhkwzn8n7cnbd1unfwgq","publisher_key_format":"libp2p-key-cidv1","required":true}
              ],
              "signature": {
                "payload_version": "chick-pkg-sig-v4",
                "key_algo": "ed25519",
                "key_format": "pem-pkcs8-cleartext",
                "key_scope": "publisher",
                "public_key": "11qYAYKxCrfVS/7TyWQHOg7hcvPapiMlrwIaaPcHURo=",
                "ipns_id": "k51qzi5uqu5dljtg5upm7x7ugan9lql3ewyknv4r4mhhkwzn8n7cnbd1unfwgq",
                "files_digest": "48084f9345123155a630e8d2989ecea691ad79b6e7d356d14811ceef034e23f3",
                "charts_digest": "a9fb6908e682bf568f55b5b528a2a5c27302e52c868f821611bab18c08c53f1d",
                "signed_at_epoch_ms": 1700000000000,
                "signature": "ZzIm+PBu+IvwMbDk5LPcE0q4U1RMTay62pp/RHYTzD4ht2AiZ2JE/e/X6gs7wJlbANJ5igr5hyml25E2yXWpBQ=="
              }
            }
            """;

    static PackageSigner.SignedEnvelope parseSignature(PackageSigner.SignedEnvelope e, Map<String, Object> m)
            throws IOException {
        return PackageSigner.parseEnvelopeMap(m, e.id(), e.version(), e.packageKind(), e.sabun(), e.subpackages());
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    static void runAll() throws Exception {
        var index = ChickPkgIndex.parse(GOLDEN);
        var env = index.signature();
        byte[] payload = PackageSigner.canonicalSigningPayload(env);
        check(payload.length == 902&& HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload))
                .equals("25af0678a51ab98da267efb9033383604e11747445f9128f78525fdead212352"), "canonical CID bytes");
        check(index.verify(env.ipnsId(), "").valid(), "CID signature");

        String pointer = "k51qzi5uqu5dhpjot0f7ncinr7yh3njwtxy129qjgpbdu9rydw02vtek4g2ubw";
        var delegated = env.toMap();
        delegated.put("delegated_ipns", pointer);
        delegated.put("signature", "QZ8DzbGf638qdrD5xvOTiJVOUrC2LA1+kZuWqnrjn2dHHFXZwqptbl7Vgbnujjz2iU0X2AYP9Enm8RsdlHcACQ==");
        var signed = index.withSignature(parseSignature(env, delegated));
        byte[] bytes = PackageSigner.canonicalSigningPayload(signed.signature());
        check(bytes.length == 965&& HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
                .equals("e7f2e94197aa6c89a73c9c5bf58db9a047c61f9bda73b201d8d5cd6d84ec5c76"), "delegated bytes");
        check(signed.verify(env.ipnsId(), pointer).valid() && !signed.verify(env.ipnsId(), env.ipnsId()).valid(),
                "pointer must be distinct");
        rejectVectors(index);
        Path root = Files.createTempDirectory("wire-test");
        try {
            exercisePackage(root, env);
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    /** RFC 8032 test vector 1 public key, the same key as the golden signer. */
    private static final String MULTIKEY = "z6MktwupdmLXVVqTzCw4i46r4uGyosGXRnR3XjN4Zq7oMMsw";
    private static final List<String> SECTIONS = List.of("", "base_");

    /** Test-only encoder, independent of the production decoder. */
    private static String multibase58(String prefixHex, byte[] key) {
        String alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz";
        byte[] bytes = HexFormat.of().parseHex(prefixHex + HexFormat.of().formatHex(key));
        var out = new StringBuilder();
        for (var n = new BigInteger(1, bytes); n.signum() > 0; n = n.divide(BigInteger.valueOf(58)))
            out.append(alphabet.charAt(n.mod(BigInteger.valueOf(58)).intValue()));
        for (int i = 0; i < bytes.length && bytes[i] == 0; i++) out.append('1');
        return "z" + out.reverse();
    }

    /** One dynamic reference in either section. A null value omits the key. */
    private static String reference(String prefix, String ipns, String key, String format) {
        return "schema=1\nid='demo'\nversion='2026-1-5'\n"
                + (prefix.isEmpty() ? "[[subpackages]]\nid='c'\n" : "[sabun]\nbase_id='c'\n")
                + (ipns == null ? "" : prefix + "ipns='" + ipns + "'\n")
                + (key == null ? "" : prefix + "publisher_key=\"" + key + "\"\n")
                + (format == null ? "" : prefix + "publisher_key_format='" + format + "'\n");
    }

    static void publisherKeyFormats() throws Exception {
        var env = ChickPkgIndex.parse(GOLDEN).signature();
        String pointer = env.subpackages().get(0).ipns();
        String k51 = env.ipnsId();
        String b64 = env.publicKeyB64();
        byte[] raw = Base64.getDecoder().decode(b64);
        check(multibase58("ed01", raw).equals(MULTIKEY) && MULTIKEY.startsWith("z6Mk"), "multikey vector");
        var keys = Map.of("libp2p-key-cidv1", k51, "ed25519-raw-b64", b64, "multikey", MULTIKEY);

        var bad = new LinkedHashMap<String, List<String>>();
        bad.put("libp2p-key-cidv1", List.of("ipns://" + k51, "/ipns/" + k51, k51.toUpperCase(Locale.ROOT),
                k51 + " ", "k51" + "0".repeat(59), b64, MULTIKEY));
        bad.put("ed25519-raw-b64", List.of(b64.replace("=", ""), b64.replace('/', '_'), b64 + "\\n",
                b64.replace("o=", "p="), "AQID", k51, MULTIKEY));
        bad.put("multikey", List.of(k51, b64, "z", MULTIKEY.substring(1), "u" + MULTIKEY.substring(1),
                "z1" + MULTIKEY.substring(1), "z11" + MULTIKEY.substring(1), MULTIKEY + " ", MULTIKEY + "=",
                MULTIKEY.replace('w', '0'), MULTIKEY.replace('w', 'O'), MULTIKEY.replace('w', 'I'),
                MULTIKEY.replace('w', 'l'), "z" + "w".repeat(100),
                multibase58("ec01", raw), multibase58("8026", raw),               // x25519-pub, ed25519-priv
                multibase58("80ed01", raw), multibase58("ed8100", raw),           // overlong varints
                multibase58("00ed01", raw), multibase58("ed", raw), multibase58("", raw),
                multibase58("ed01", Arrays.copyOf(raw, 31)), multibase58("ed01", Arrays.copyOf(raw, 33))));

        for (String p : SECTIONS) {
            for (var entry : keys.entrySet()) {
                String format = entry.getKey();
                String key = entry.getValue();
                check(Arrays.equals(raw, PublisherKeyCodec.decodePublisherKey(key, format)), "decode " + format);
                var meta = ChickPkgToml.parse(reference(p, pointer, key, format));
                check(p.isEmpty() ? meta.subpackages.get(0).publisherKey().equals(key)
                        && meta.subpackages.get(0).publisherKeyFormat().equals(format)
                        : meta.sabunBinding.basePublisherKey().equals(key)
                        && meta.sabunBinding.basePublisherKeyFormat().equals(format), "accepted " + p + format);
                // The same raw key under any spelling must not serve as both signer and pointer.
                ChickPkgTestSuite.expectIOException("Publisher and delegated IPNS keys must differ",
                        () -> ChickPkgToml.parse(reference(p, k51, key, format)));
                for (String wrong : bad.get(format)) {
                    ChickPkgTestSuite.expectThrows(IOException.class, format + " toml: " + wrong,
                            () -> ChickPkgToml.parse(reference(p, pointer, wrong, format)));
                    if (!wrong.contains("\\")) ChickPkgTestSuite.expectThrows(IOException.class, format + ": " + wrong,
                            () -> PublisherKeyCodec.decodePublisherKey(wrong, format));
                }
            }
            for (String unknown : List.of("Multikey", "multikey ", "pem-pkcs8-cleartext", "did:key", "", " "))
                ChickPkgTestSuite.expectThrows(IOException.class, "format " + unknown,
                        () -> ChickPkgToml.parse(reference(p, pointer, MULTIKEY, unknown)));
            for (String location : Arrays.asList(null, pointer))
                ChickPkgTestSuite.expectIOException(p + "publisher_key_format requires " + p + "publisher_key",
                        () -> ChickPkgToml.parse(reference(p, location, null, "multikey")));
            ChickPkgTestSuite.expectIOException("Invalid or conflicting cid", () -> ChickPkgToml.parse(
                    reference(p, null, k51, null) + p + "cid='b" + "a".repeat(58) + "'\n"));
            String legacy = (p.isEmpty() ? "subpackages[0]." : "sabun.") + p + "public_key";
            ChickPkgTestSuite.expectIOException("Unknown key: " + legacy,
                    () -> ChickPkgToml.parse(reference(p, pointer, null, null) + p + "public_key='" + b64 + "'\n"));
            var omitted = ChickPkgToml.parse(reference(p, pointer, k51, null));
            var explicit = ChickPkgToml.parse(reference(p, pointer, k51, "libp2p-key-cidv1"));
            check(PackageSigner.sameSubpackages(omitted.subpackages, explicit.subpackages)
                    && omitted.sabunBinding.equals(explicit.sabunBinding), "omitted equals explicit " + p);
            check(ChickPkgToml.parse(reference(p, null, null, null)) != null, "unresolved draft " + p);
        }

        String head = "schema=1\nid='demo'\nversion='2026-1-5'\n[sabun]\n";
        for (String empty : List.of("", "org_md5=[]", "org_sha256=[]", "org_md5=[]\norg_sha256=[]"))
            ChickPkgTestSuite.expectIOException("Empty [sabun]", () -> ChickPkgToml.parse(head + empty));
        check(ChickPkgToml.parse(head + "org_md5=['" + "a".repeat(32) + "']\norg_sha256=[]").sabunBinding.isEmpty(),
                "hash-only sabun");
        indexKeyFormats(env);
        chainKeyFormats();
    }

    private static void indexKeyFormats(PackageSigner.SignedEnvelope env) throws Exception {
        String format = ",\"publisher_key_format\":\"libp2p-key-cidv1\"";
        check(ChickPkgIndex.parse(GOLDEN.replace(format, "")).verify(env.ipnsId(), "").valid(),
                "an omitted index format signs as the explicit default");
        for (String changed : List.of(GOLDEN.replace("libp2p-key-cidv1", "multikey"),
                GOLDEN.replace("\"publisher_key\"", "\"public_key\""),
                GOLDEN.replace("\"subpackages\"", "\"sabun\": {}, \"subpackages\"")))
            ChickPkgTestSuite.expectThrows(IOException.class, "index", () -> ChickPkgIndex.parse(changed));
        var respelled = ChickPkgIndex.parse(GOLDEN.replace("\"publisher_key\":\"" + env.ipnsId() + "\"" + format,
                "\"publisher_key\":\"" + MULTIKEY + "\",\"publisher_key_format\":\"multikey\""));
        check(respelled.subpackages().get(0).publisherKey().equals(MULTIKEY)
                && !respelled.verify(env.ipnsId(), "").valid(), "the signature binds the format and the spelling");

        var base = ChickPkgToml.parse(reference("base_", env.subpackages().get(0).ipns(), MULTIKEY, "multikey"));
        String payload = new String(PackageSigner.canonicalSigningPayload("demo", "2026-1-5", "sabun", "ed25519",
                "pem-pkcs8-cleartext", KeyScope.publisher, env.publicKeyB64(), env.ipnsId(), "", env.filesDigest(),
                env.chartsDigest(), base.sabunBinding, List.of(), 1), StandardCharsets.UTF_8);
        check(payload.contains("sabun.base_ipns=62:" + env.subpackages().get(0).ipns()
                + "\nsabun.base_publisher_key_format=8:multikey\nsabun.base_publisher_key=48:" + MULTIKEY
                + "\nsabun.overlay_mode=8:add_only\nsub_count=1:0\n"), "sabun signer frames");
    }

    private static void chainKeyFormats() throws Exception {
        Path data = Files.createTempDirectory("key-formats");
        try {
            var parentKey = ChickPkgKeyStore.generateKey(data, "parent", KeyScope.publisher);
            var childKey = ChickPkgKeyStore.generateKey(data, "child", KeyScope.publisher);
            var pointer = ChickPkgKeyStore.generateKey(data, "pointer", KeyScope.package_scope);
            byte[] raw = Base64.getDecoder().decode(childKey.publicKeyB64());
            String digest = "a".repeat(64);
            var none = PackageSigner.SabunBinding.EMPTY;
            var child = PackageSigner.sign(childKey, "c", "2026-1-5", "pack", digest, digest, none, List.of(),
                    pointer.ipnsId(), 1);
            var impostor = PackageSigner.sign(parentKey, "c", "2026-1-5", "pack", digest, digest, none, List.of(),
                    pointer.ipnsId(), 1);
            for (var entry : Map.of("libp2p-key-cidv1", childKey.ipnsId(), "ed25519-raw-b64", childKey.publicKeyB64(),
                    "multikey", multibase58("ed01", raw)).entrySet()) {
                var subs = ChickPkgToml.parse(
                        reference("", pointer.ipnsId(), entry.getValue(), entry.getKey())).subpackages;
                var parent = PackageSigner.sign(parentKey, "demo", "2026-1-5", "pack", digest, digest, none, subs, "", 1);
                check(PackageSigner.verifySubpackageChain(parent, "c", null, child, digest, digest).valid(),
                        "chain " + entry.getKey());
                check(!PackageSigner.verifySubpackageChain(parent, "c", null, impostor, digest, digest).valid(),
                        "chain with the wrong signer " + entry.getKey());
            }
        } finally {
            WalUpdater.deleteTree(data);
        }
    }

    private static void rejectVectors(ChickPkgIndex index) throws Exception {
        var env = index.signature();
        for (String key : env.toMap().keySet()) {
            var m = env.toMap();
            m.remove(key);
            ChickPkgTestSuite.expectThrows(IOException.class, key, () -> parseSignature(env, m));
        }
        var invalid = new LinkedHashMap<String, Object>();
        invalid.put("key_format", "unknown");
        invalid.put("payload_version", "chick-pkg-sig-v5");
        invalid.put("key_scope", "package");
        invalid.put("public_key", env.publicKeyB64().replace("=", ""));
        invalid.put("delegated_ipns", env.ipnsId().toUpperCase(Locale.ROOT));
        invalid.put("signed_at_epoch_ms", 1.0);
        invalid.put("schema", 1L);
        invalid.put("signature", env.signatureB64().replace("Q==", "R=="));
        for (var entry : invalid.entrySet()) {
            var m = env.toMap();
            m.put(entry.getKey(), entry.getValue());
            ChickPkgTestSuite.expectThrows(IOException.class, entry.getKey(), () -> parseSignature(env, m));
        }
        var scalar = Base64.getDecoder().decode(env.signatureB64());
        byte[] order = HexFormat.of().parseHex("edd3f55c1a631258d69cf7a2def9de1400000000000000000000000000000010");
        System.arraycopy(order, 0, scalar, 32, 32);
        var bad = env.toMap();
        bad.put("signature", Base64.getEncoder().encodeToString(scalar));
        ChickPkgTestSuite.expectIOException("Non-canonical Ed25519", () -> parseSignature(env, bad));
        ChickPkgTestSuite.expectIOException("v3 unsupported; republish with v4",
                () -> ChickPkgIndex.parse(GOLDEN.replace("sig-v4", "sig-v3")));
        ChickPkgTestSuite.expectThrows(IllegalArgumentException.class, "surrogate", () ->
                PackageSigner.computeFilesDigest(List.of(new PackageSigner.DigestEntry("\ud800", 1, "a", "other", false))));
        for (String key : List.of("toml", "charts", "files", "package_kind")) {
            var m = index.toMap();
            m.remove(key);
            ChickPkgTestSuite.expectThrows(IOException.class, key, () -> ChickPkgIndex.parse(JsonCodec.stringify(m)));
        }
        for (String key : List.of("charts", "files")) {
            var m = index.toMap();
            m.put(key, List.of());
            ChickPkgTestSuite.expectIOException("Chart disagrees", () -> ChickPkgIndex.parse(JsonCodec.stringify(m)));
        }
        ChickPkgTestSuite.expectIOException("files[0].extra",
                () -> ChickPkgIndex.parse(GOLDEN.replace("\"fileSize\":3,", "\"extra\":1,\"fileSize\":3,")));
        ChickPkgTestSuite.expectIOException("overflow",
                () -> ChickPkgIndex.parse(GOLDEN.replace("\"fileSize\":3,", "\"fileSize\":" + Long.MAX_VALUE + ",")));
        var dirty = ChickPkgIndex.parse(GOLDEN.replace("d41d8cd9", "d41d8cda")).verify("", "");
        check(!dirty.valid() && dirty.authoringState() == PackageSigner.AuthoringState.DIRTY,
                "only parent metadata changed after signing");
    }

    private static void exercisePackage(Path root, PackageSigner.SignedEnvelope env) throws Exception {
        String base = "schema=1\nid='demo'\nversion='2024-2-29'\n";
        for (String extra : List.of("[x.vendor]", "[etc]\nflag=1", "key_scope='package'", "key_scope=''",
                "[sabun]\norg_sha256='abc'", "[sabun]\norg_sha256=[['bad']]", "[sabun]\norg_sha256=[1]",
                "[sabun]\norg_sha256=['" + "A".repeat(64) + "']", "package_kind='future'"))
            ChickPkgTestSuite.expectThrows(IOException.class, extra, () -> ChickPkgToml.parse(base + extra));
        ChickPkgTestSuite.expectIOException("bga.inclde", () -> ChickPkgToml.parse(base + "[bga]\ninclde=[]"));
        ChickPkgTestSuite.expectIOException("subpackages[1].mode", () -> ChickPkgToml.parse(base
                + "[[subpackages]]\nid='a'\n[[subpackages]]\nid='b'\nmode='fixed'"));
        ChickPkgTestSuite.expectIOException("version", () -> ChickPkgToml.parse(base.replace("2024", "2025")));
        ChickPkgTestSuite.expectIOException("collision", () -> PathSafety.checkCaseCollisions(List.of("が.BMS", "か\u3099.bms")));
        ChickPkgTestSuite.expectIOException("collision", () -> PathSafety.checkCaseCollisions(List.of("が", "か\u3099/a")));
        String raw = "﨑神/か\u3099.bms";
        check(PathSafety.normalizeRelativePath(raw).equals(raw) && PathSafety.hasDecomposedSequence(raw)
                && PathSafety.hasDecomposedSequence("가") && !PathSafety.hasDecomposedSequence("神"), "raw path");
        check(!PathSafety.hasDecomposedSequence("x\u0301.bms"), "non-composable combining mark");
        Path pack = Files.createDirectory(root.resolve("pack"));
        Path data = root.resolve("data");
        String parent = "a".repeat(64);
        String cid = "b" + "a".repeat(58);
        // The base and child 'a' omit the format. The index, signature reuse and sync must still agree with the TOML.
        String childPointer = env.subpackages().get(0).ipns();
        String toml = base + "[etc.vendor]\ncustom='opaque'\n[bga]\ninclude=['**']\n[preserve]\npaths=['**']\n"
                + "[sabun]\norg_sha256=['" + parent + "','" + parent + "']\nbase_id='base'\nbase_ipns='" + childPointer
                + "'\nbase_publisher_key='" + env.ipnsId() + "'\n"
                + "[[subpackages]]\nid='z'\ncid='" + cid + "'\n[[subpackages]]\nid='m'\nipns='" + childPointer
                + "'\npublisher_key='" + MULTIKEY + "'\npublisher_key_format='multikey'\n"
                + "[[subpackages]]\nid='a'\nipns='" + childPointer + "'\npublisher_key='" + env.ipnsId() + "'\n";
        Files.writeString(pack.resolve(ChickPkgToml.FILE_NAME), toml);
        Files.writeString(pack.resolve("か\u3099.bms"), "abc");
        for (String name : List.of("chick-pkg-sig.json", "chick-pkg.sig.json", "chick-pkg.json", "chick-pkg.manifest.json")) {
            Path retired = Files.writeString(pack.resolve(name.toUpperCase(Locale.ROOT)), "{}");
            ChickPkgTestSuite.expectIOException("Retired package metadata", () -> BgaClassifier.scanLocalPackage(pack));
            Files.delete(retired);
            ChickPkgTestSuite.expectIOException("Reserved", () -> ChickPkgIndex.parse(GOLDEN.replace("s/a.bms", name + "/a.bms")));
        }
        var scan = BgaClassifier.scanLocalPackage(pack);
        var descriptor = scan.files().get(ChickPkgToml.FILE_NAME);
        check(!descriptor.preserve() && descriptor.category() == ChickPkgManifest.Category.OTHER, "TOML invariant");
        String result = ChickPkgTestSuite.cli(data, 0, "scan-local", "--dir", pack.toString());
        check(JsonCodec.asList(JsonCodec.parseObject(result), "warnings").stream()
                .anyMatch(w -> w.toString().contains("NFD")), "scan-local decomposed warning");
        var publisher = ChickPkgKeyStore.generateKey(data, "test", KeyScope.publisher);
        var pointer = ChickPkgKeyStore.generateKey(data, "pointer", KeyScope.package_scope);
        ChickPkgKeyStore.checkBinding(data, pointer, "demo");
        check(ChickPkgKeyStore.loadKey(data, "pointer").boundPackageId().isEmpty(), "preflight is read-only");
        LocalPackageSigner.signLocalPackage(pack, data, publisher, 0, pointer.ipnsId());
        Path file = pack.resolve(ChickPkgIndex.FILE_NAME);
        String json = Files.readString(file);
        var index = ChickPkgIndex.parse(json);
        String overflow = json.replace(Long.toString(index.signature().signedAtEpochMs()), Long.toString(Long.MAX_VALUE));
        Files.writeString(file, overflow);
        String failure = ChickPkgTestSuite.cli(data, 1, "sign", "--dir", pack.toString(), "--key", publisher.keyId(),
                "--ipns-key", pointer.keyId());
        check(failure.contains("timestamp overflow") && ChickPkgKeyStore.loadKey(data, "pointer").boundPackageId().isEmpty()
                && Files.readString(file).equals(overflow), "failed sign must not commit a binding or replace the index");
        Files.writeString(file, json);
        check(!json.contains("opaque") && index.charts().get(0).orgSha256().equals(List.of(parent)), "projection");
        check(index.subpackages().get(0).id().equals("a") && PackageSigner.sameSubpackages(
                index.subpackages(), scan.metadata().subpackages), "order-independent references");
        check(index.subpackages().get(0).publisherKeyFormat().equals("libp2p-key-cidv1")
                && index.sabun().equals(scan.metadata().sabunBinding)
                && json.contains("\"base_publisher_key_format\": \"libp2p-key-cidv1\"")
                && LocalPackageSigner.evaluateAuthoringState(pack) == PackageSigner.AuthoringState.SIGNED,
                "an omitted format is written explicitly and never reads as DIRTY");
        check(LocalPackageSigner.canReuseExistingSignature(pack, scan, publisher, pointer.ipnsId()) != null,
                "reuse sorted references");
        Files.writeString(pack.resolve(ChickPkgToml.FILE_NAME), toml.replace("opaque", "changed"));
        check(LocalPackageSigner.evaluateAuthoringState(pack) == PackageSigner.AuthoringState.DIRTY, "etc digest");
        Files.writeString(pack.resolve(ChickPkgToml.FILE_NAME), toml);
        verifyConsumer(root.resolve("subscriber"), pack, cid, parent, publisher, pointer.ipnsId());
    }

    private static void verifySameTimestamp(ChickPkgTest.Node node, PackageService service, String address,
            ChickPkgKeyStore.KeyRecord publisher, Path stored, String original) throws Exception {
        String cid = node.current;
        String next = "b".repeat(59);
        var files = new LinkedHashMap<>(node.files.get(cid));
        var index = ChickPkgIndex.parse(files.get(ChickPkgIndex.FILE_NAME));
        var env = index.signature();
        var chart = index.charts().get(0);
        var changed = new ChickPkgIndex.ChartEntry(chart.path(), chart.md5(), chart.sha256(),
                List.of("c".repeat(32)), List.of("b".repeat(64)));
        var alternate = new ChickPkgIndex(index.schemaVersion(), index.id(), index.version(), index.packageKind(),
                List.of(changed), index.files(), index.sabun(), index.subpackages(), null);
        var signature = PackageSigner.sign(publisher, index.id(), index.version(), index.packageKind(),
                alternate.filesDigest(), alternate.chartsDigest(), index.sabun(), index.subpackages(),
                env.delegatedIpns(), env.signedAtEpochMs());
        alternate = alternate.withSignature(signature);
        check(alternate.verify(env.ipnsId(), env.delegatedIpns()).valid()
                && signature.filesDigest().equals(env.filesDigest()) && !signature.chartsDigest().equals(env.chartsDigest()),
                "two valid signatures differ only in chart metadata at the same timestamp");
        files.put(ChickPkgIndex.FILE_NAME, alternate.toJson());
        node.files.put(next, files);
        node.current = next;
        String reason = "Signed package equivocation rejected: different digest at the same signed_at";
        ChickPkgTestSuite.expectIOException(reason, () -> service.syncSubscriptions("demo", null, null));
        check(reason.equals(service.inspectRemote(address).get("signatureError")), "inspection enforces chart digest");

        files.put(ChickPkgIndex.FILE_NAME, index.toJson() + "\n");
        check(Boolean.TRUE.equals(service.inspectRemote(address).get("ok")), "both digests match across CIDs");
        var legacy = JsonCodec.parseObject(original);
        legacy.put("signed", false);
        var raw = JsonCodec.asObject(legacy, "index");
        raw.remove("signature");
        raw.remove("toml");
        Files.writeString(stored, JsonCodec.stringify(legacy));
        check(service.verifyOffline("demo", PackageService.OfflineVerifyMode.FULL).status()
                == PackageService.OfflineVerifyStatus.INCOMPLETE, "legacy unsigned generation without TOML");
        ChickPkgTestSuite.expectIOException(reason, () -> service.syncSubscriptions("demo", null, null));
        node.current = cid;
        check(Boolean.TRUE.equals(service.inspectRemote(address).get("ok")), "same CID needs no stored digest");
        Files.writeString(stored, original);
    }

    private static void verifyLegacyInspect(Path data, String address, String cid) throws Exception {
        var report = JsonCodec.parseObject(ChickPkgTestSuite.cli(data, 1, "inspect", "--address", address));
        check(Boolean.FALSE.equals(report.get("ok")) && cid.equals(report.get("resolvedCid"))
                && report.get("error") instanceof String error && error.contains("v3 unsupported; republish with v4"),
                "legacy inspect response: " + report);
    }

    private static void verifyConsumer(Path data, Path pack, String cid, String parent,
            ChickPkgKeyStore.KeyRecord publisher, String pointer) throws Exception {
        try (var node = new ChickPkgTest.Node()) {
            node.sign(cid, pack, publisher, pointer);
            String address = "ipns://" + pointer;
            var config = node.config();
            config.subscriptions.add(new ChickPkgConfig.Subscription("demo", "Demo", address, true));
            config.save(data);
            var service = new PackageService(data, data);
            service.syncSubscriptions("demo", null, null);
            var lookup = ChartDownloadService.readOnly(data, data);
            check(lookup.resolveReadOnly(parent, null, false).candidates().isEmpty(), "parent opt-in");
            var hits = lookup.resolveReadOnly(parent, null, true).candidates();
            check(hits.size() == 1 && hits.get(0).kind().equals("parent"), "SHA-256 parent");
            var mode = PackageService.OfflineVerifyMode.FULL;
            check(service.verifyOffline("demo", mode).status() == PackageService.OfflineVerifyStatus.PASS,
                    "offline verified");
            Path stored = data.resolve("indexes/demo.json");
            String original = Files.readString(stored);
            Files.writeString(stored, original.replace(parent, "b".repeat(64)));
            var failure = service.verifyOffline("demo", mode);
            check(failure.status() == PackageService.OfflineVerifyStatus.FAIL
                    && failure.detail().contains("charts digest"), "offline charts digest: " + failure);
            check(lookup.resolveReadOnly("b".repeat(64), null, true).candidates().isEmpty(), "untrusted parent");
            Files.writeString(stored, original);
            String before = Files.readString(data.resolve("state.json"));
            verifySameTimestamp(node, service, address, publisher, stored, original);
            var files = node.files.get(cid);
            String index = files.get(ChickPkgIndex.FILE_NAME);
            files.put(ChickPkgIndex.FILE_NAME, index.replace(parent, "b".repeat(64)));
            ChickPkgTestSuite.expectIOException("charts digest", () -> service.syncSubscriptions("demo", null, null));
            files.put(ChickPkgIndex.FILE_NAME, index.replace("chick-pkg-sig-v4", "chick-pkg-sig-v3"));
            verifyLegacyInspect(data, address, cid);
            files.put(ChickPkgIndex.FILE_NAME, index);
            files.put("chick-pkg-sig.json", "{}");
            String reason = "v3 unsupported; republish with v4";
            verifyLegacyInspect(data, address, cid);
            ChickPkgTestSuite.expectIOException(reason, () -> service.syncSubscriptions("demo", null, null));
            ChickPkgTestSuite.expectIOException(reason, () -> service.downloadByRequest(
                    "0".repeat(64), null, address, null, List.of(), null, null));
            check(before.equals(Files.readString(data.resolve("state.json"))) && original.equals(Files.readString(stored))
                    && service.verifyOffline("demo", mode).status() == PackageService.OfflineVerifyStatus.PASS,
                    "rejected generation preserves installed bytes and publisher trust");
        }
    }
}
