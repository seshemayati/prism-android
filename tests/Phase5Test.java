import com.sepehr.prism.core.HuggingFace;
import com.sepehr.prism.core.ListPrep;
import com.sepehr.prism.data.Models;
import com.sepehr.prism.engine.DownloadEngine;
import com.sepehr.prism.send.LocalSend;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * Phase 5 tests, in-process only (the VM blocks Java sockets): Hugging
 * Face input parsing, API JSON fixtures, file-selection logic, mirror
 * URLs, token scoping; LocalSend protocol JSON, PIN gate, fingerprint
 * format, path sanitization, state machine, part ranges; large-list
 * preparation timing. Multicast/discovery, the HF network and LocalSend
 * interop need a phone + LAN and are not claimed here.
 */
public class Phase5Test {
    static int failures = 0, checks = 0;

    static void check(String name, boolean ok, String detail) {
        checks++;
        System.out.println((ok ? "PASS " : "FAIL ") + name
                + (detail == null || detail.isEmpty() ? "" : " — " + detail));
        if (!ok) failures++;
    }
    static void check(String name, boolean ok) { check(name, ok, ""); }

    static HuggingFace.RepoFile f(String path, long size) {
        return new HuggingFace.RepoFile(path, size, null);
    }
    static List<HuggingFace.RepoFile> files(Object... pathSize) {
        List<HuggingFace.RepoFile> out = new ArrayList<>();
        for (int i = 0; i < pathSize.length; i += 2)
            out.add(f((String) pathSize[i],
                    ((Number) pathSize[i + 1]).longValue()));
        return out;
    }
    static Set<String> set(String... items) {
        return new HashSet<>(Arrays.asList(items));
    }
    static boolean sameFiles(List<String> got, String... want) {
        return new HashSet<>(got).equals(set(want)) && got.size() == want.length;
    }

    public static void main(String[] args) throws Exception {
        hfParse();
        hfUrlsAndToken();
        hfJson();
        hfSuggest();
        hfProblems();
        sendJson();
        sendPin();
        sendPaths();
        sendStateAndParts();
        sendNamesAndAddresses();
        listPrep();
        System.out.println("Phase5Test: " + (checks - failures) + "/"
                + checks + " passed");
        if (failures > 0) System.exit(1);
    }

    // ------------------------------------------------------------ HF parse
    static void hfParse() {
        HuggingFace.Link l = HuggingFace.parse("Qwen/Qwen3-8B", "");
        check("hf parse owner/name", l != null && l.isRepo()
                && l.repo.id.equals("Qwen/Qwen3-8B")
                && l.repo.kind == HuggingFace.Kind.MODEL);
        l = HuggingFace.parse("datasets/owner/data", "");
        check("hf parse datasets/name", l != null && l.isRepo()
                && l.repo.kind == HuggingFace.Kind.DATASET
                && l.repo.id.equals("owner/data"));
        l = HuggingFace.parse("https://huggingface.co/Qwen/Qwen3-8B", "");
        check("hf parse repo url", l != null && l.isRepo()
                && l.repo.id.equals("Qwen/Qwen3-8B"));
        l = HuggingFace.parse(
                "https://huggingface.co/datasets/owner/data", "");
        check("hf parse dataset url", l != null && l.isRepo()
                && l.repo.kind == HuggingFace.Kind.DATASET);
        l = HuggingFace.parse("https://hf.co/owner/model", "");
        check("hf parse hf.co", l != null && l.isRepo());
        l = HuggingFace.parse("https://hf-mirror.com/owner/model", "");
        check("hf parse mirror host", l != null && l.isRepo());
        l = HuggingFace.parse(
                "https://huggingface.co/owner/model/tree/v1/sub/dir", "");
        check("hf parse tree revision+path", l != null && l.isRepo()
                && "v1".equals(l.repo.revision)
                && "sub/dir".equals(l.repo.path));
        l = HuggingFace.parse(
                "https://huggingface.co/owner/model/blob/main/config.json",
                "");
        check("hf parse blob -> resolve", l != null && !l.isRepo()
                && l.filePageUrl != null
                && l.filePageUrl.equals("https://huggingface.co/owner/model"
                        + "/resolve/main/config.json"));
        check("hf resolve link is a plain download",
                HuggingFace.parse("https://huggingface.co/owner/model"
                        + "/resolve/main/model.gguf", "") == null);
        check("hf reserved owner rejected",
                HuggingFace.parse("docs/transformers", "") == null
                && HuggingFace.parse("https://huggingface.co/spaces/a/b",
                        "") == null);
        check("hf plain words rejected",
                HuggingFace.parse("hello world", "") == null
                && HuggingFace.parse("https://example.com/a/b", "") == null);
        check("hf looksLikeRepo",
                HuggingFace.looksLikeRepo("Qwen/Qwen3-8B")
                && HuggingFace.looksLikeRepo("datasets/a/b")
                && !HuggingFace.looksLikeRepo("qwen3 gguf"));
    }

    static void hfUrlsAndToken() {
        check("hf endpoint default",
                HuggingFace.endpoint("").equals("https://huggingface.co")
                && HuggingFace.endpoint("junk")
                        .equals("https://huggingface.co"));
        check("hf endpoint mirror/custom",
                HuggingFace.endpoint("https://hf-mirror.com/")
                        .equals("https://hf-mirror.com"));
        check("hf search url trending",
                HuggingFace.searchUrl("", "", "").equals(
                        "https://huggingface.co/api/models"
                        + "?sort=trendingScore&direction=-1&limit=12"));
        check("hf search url query+sort",
                HuggingFace.searchUrl("https://hf-mirror.com", "qwen 3",
                        "likes").contains(
                        "https://hf-mirror.com/api/models?sort=likes")
                && HuggingFace.searchUrl("", "qwen", "").contains(
                        "sort=downloads"));
        HuggingFace.RepoRef ref = new HuggingFace.RepoRef();
        ref.kind = HuggingFace.Kind.DATASET;
        ref.id = "owner/data";
        check("hf repo api url", HuggingFace.repoApiUrl("", ref).equals(
                "https://huggingface.co/api/datasets/owner/data"
                + "/revision/main?blobs=true"));
        check("hf file url pinned+encoded",
                HuggingFace.fileUrl("https://hf-mirror.com",
                        HuggingFace.Kind.MODEL, "owner/model", "abc123",
                        "sub dir/model file.gguf").equals(
                        "https://hf-mirror.com/owner/model/resolve/abc123"
                        + "/sub%20dir/model%20file.gguf"));
        check("hf dataset file url", HuggingFace.fileUrl("",
                HuggingFace.Kind.DATASET, "owner/data", "main", "a.parquet")
                .contains("/datasets/owner/data/resolve/main/a.parquet"));
        check("hf model subdirs",
                HuggingFace.modelSubdir(HuggingFace.Kind.MODEL, "o/m")
                        .equals("Models/o/m")
                && HuggingFace.modelSubdir(HuggingFace.Kind.DATASET, "o/d")
                        .equals("Models/datasets/o/d")
                && HuggingFace.modelSubdirInFolder(
                        HuggingFace.Kind.MODEL, "o/m").equals("o/m"));
        check("hf token authorize scope",
                HuggingFace.shouldAuthorize(
                        "https://huggingface.co/o/m/resolve/main/x.gguf", "")
                && HuggingFace.shouldAuthorize(
                        "https://hf.co/o/m/resolve/main/x.gguf", "")
                && !HuggingFace.shouldAuthorize(
                        "https://cdn-lfs.huggingface.co/repos/x", "")
                && !HuggingFace.shouldAuthorize(
                        "https://huggingface.co/o/m/blob/main/x", "")
                && !HuggingFace.shouldAuthorize(
                        "http://huggingface.co/o/m/resolve/main/x", ""));
        check("hf token authorize mirror only",
                HuggingFace.shouldAuthorize(
                        "https://hf-mirror.com/o/m/resolve/main/x",
                        "https://hf-mirror.com")
                && !HuggingFace.shouldAuthorize(
                        "https://huggingface.co/o/m/resolve/main/x",
                        "https://hf-mirror.com"));
        check("hf clean token",
                "hf_abc".equals(HuggingFace.cleanToken(" hf_abc "))
                && HuggingFace.cleanToken("hf a") == null
                && HuggingFace.cleanToken("") == null);
        check("redirect cross-host detection",
                DownloadEngine.crossHost("https://huggingface.co/a",
                        "https://cdn-lfs.huggingface.co/b")
                && !DownloadEngine.crossHost("https://huggingface.co/a",
                        "https://huggingface.co/b"));
    }

    // ------------------------------------------------------------- HF JSON
    static final String SHA = "0123456789abcdef0123456789abcdef"
            + "0123456789abcdef0123456789abcdef";

    static void hfJson() {
        List<HuggingFace.Hit> hits = HuggingFace.parseSearch(
                "[{\"id\":\"Qwen/Qwen3-8B-GGUF\",\"downloads\":123456,"
                + "\"likes\":789,\"pipeline_tag\":\"text-generation\","
                + "\"gated\":false,\"tags\":[\"gguf\",\"text-generation\"]},"
                + "{\"id\":\"meta-llama/Llama-3\",\"downloads\":10,"
                + "\"gated\":\"manual\",\"tags\":[]}]");
        check("hf search parse", hits.size() == 2
                && hits.get(0).id.equals("Qwen/Qwen3-8B-GGUF")
                && hits.get(0).gguf && !hits.get(0).gated
                && hits.get(0).downloads == 123456
                && hits.get(1).gated && !hits.get(1).gguf);

        HuggingFace.RepoRef ref = new HuggingFace.RepoRef();
        ref.id = "owner/model";
        HuggingFace.Repo repo = HuggingFace.parseRepo(
                "{\"id\":\"owner/model\",\"sha\":\"deadbeef\","
                + "\"gated\":\"auto\",\"private\":false,"
                + "\"downloads\":42,\"likes\":7,"
                + "\"pipeline_tag\":\"text-generation\","
                + "\"library_name\":\"transformers\","
                + "\"siblings\":["
                + "{\"rfilename\":\"config.json\",\"size\":123},"
                + "{\"rfilename\":\"model.safetensors\",\"size\":999,"
                + "\"lfs\":{\"sha256\":\"" + SHA + "\",\"size\":999}},"
                + "{\"rfilename\":\"model-Q4_K_M.gguf\",\"size\":555,"
                + "\"lfs\":{\"sha256\":\"" + SHA + "\"}}]}",
                ref, "");
        check("hf repo parse", repo.id.equals("owner/model")
                && "deadbeef".equals(repo.sha) && repo.gated && repo.gguf
                && repo.files.size() == 3
                && repo.files.get(1).sha256.equals(SHA)
                && repo.files.get(1).size == 999
                && "transformers".equals(repo.library));

        List<HuggingFace.RepoFile> tree = HuggingFace.parseTree(
                "[{\"type\":\"file\",\"path\":\"a.txt\",\"size\":10},"
                + "{\"type\":\"directory\",\"path\":\"sub\"},"
                + "{\"type\":\"file\",\"path\":\"sub/big.bin\",\"size\":20,"
                + "\"lfs\":{\"oid\":\"" + SHA + "\",\"size\":20}}]");
        check("hf tree parse", tree.size() == 2
                && tree.get(1).path.equals("sub/big.bin")
                && SHA.equals(tree.get(1).sha256));

        HuggingFace.Repo sparse = HuggingFace.parseRepo(
                "{\"id\":\"o/m\",\"sha\":\"x\",\"siblings\":["
                + "{\"rfilename\":\"a.txt\"}]}", ref, "");
        check("hf needs tree when sizes missing",
                HuggingFace.needsTree(sparse));
        HuggingFace.mergeTree(sparse, tree);
        boolean filled = false, appended = false;
        for (HuggingFace.RepoFile file : sparse.files) {
            if (file.path.equals("a.txt") && file.size == 10) filled = true;
            if (file.path.equals("sub/big.bin")) appended = true;
        }
        check("hf merge tree fills+appends", filled && appended);
    }

    static void hfProblems() {
        check("hf problem mapping",
                HuggingFace.Problem.fromStatus(401, null, false)
                        == HuggingFace.Problem.NEEDS_TOKEN
                && HuggingFace.Problem.fromStatus(401, null, true)
                        == HuggingFace.Problem.BAD_TOKEN
                && HuggingFace.Problem.fromStatus(403, "GatedRepo", true)
                        == HuggingFace.Problem.GATED
                && HuggingFace.Problem.fromStatus(404, null, false)
                        == HuggingFace.Problem.NOT_FOUND
                && HuggingFace.Problem.fromStatus(429, null, false)
                        == HuggingFace.Problem.RATE_LIMITED
                && HuggingFace.Problem.fromStatus(500, null, false)
                        == HuggingFace.Problem.SERVER);
    }

    // -------------------------------------------------------- HF selection
    static void hfSuggest() {
        long gb = 1L << 30;
        // GGUF quants: Q4_K_M preferred, essentials ride along.
        HuggingFace.Suggestion s = HuggingFace.suggest(files(
                "config.json", 1000,
                "model-Q8_0.gguf", 8 * gb,
                "model-Q4_K_M.gguf", 4 * gb,
                "model-Q2_K.gguf", 2 * gb,
                "README.md", 2000),
                HuggingFace.Kind.MODEL, null);
        check("hf gguf variants", s.variants.size() == 3
                && "Q4_K_M".equals(s.variant));
        // Upstream: a GGUF is self-contained — quant (+mmproj) only.
        check("hf gguf suggested files", sameFiles(s.files,
                "model-Q4_K_M.gguf"));

        // Split parts stay together.
        s = HuggingFace.suggest(files(
                "model-Q4_K_M-00001-of-00002.gguf", 3 * gb,
                "model-Q4_K_M-00002-of-00002.gguf", 1 * gb,
                "model-Q8_0.gguf", 8 * gb),
                HuggingFace.Kind.MODEL, null);
        boolean splitOk = false;
        for (HuggingFace.Variant v : s.variants)
            if (v.label.equals("Q4_K_M") && v.files.size() == 2
                    && v.size == 4 * gb) splitOk = true;
        check("hf gguf split parts", splitOk && "Q4_K_M".equals(s.variant));

        // Quant named by folder.
        s = HuggingFace.suggest(files(
                "Q4_K_M/model.gguf", 4 * gb,
                "Q8_0/model.gguf", 8 * gb),
                HuggingFace.Kind.MODEL, null);
        check("hf gguf folder quant", s.variants.size() == 2
                && "Q4_K_M".equals(s.variant));

        // mmproj extra prefers F16.
        s = HuggingFace.suggest(files(
                "model-Q4_K_M.gguf", 4 * gb,
                "mmproj-model-f32.gguf", 900_000_000,
                "mmproj-model-f16.gguf", 500_000_000),
                HuggingFace.Kind.MODEL, null);
        check("hf mmproj extra", s.extras.size() == 1
                && s.extras.get(0).contains("f16"));

        // Safetensors beat bin/pt; essentials kept; alternatives dropped.
        s = HuggingFace.suggest(files(
                "config.json", 1000,
                "tokenizer.json", 2000,
                "tokenizer_config.json", 500,
                "model.safetensors", 4 * gb,
                "pytorch_model.bin", 4 * gb,
                "model.pt", 4 * gb,
                "onnx/model.onnx", 4 * gb,
                "model.gguf", 2 * gb),
                HuggingFace.Kind.MODEL, null);
        check("hf safetensors one format", sameFiles(s.files,
                "config.json", "tokenizer.json", "tokenizer_config.json",
                "model.safetensors"));

        // Duplicate precision safetensors dropped when base exists.
        s = HuggingFace.suggest(files(
                "config.json", 1000,
                "model.safetensors", 4 * gb,
                "model.fp16.safetensors", 2 * gb),
                HuggingFace.Kind.MODEL, null);
        check("hf duplicate fp16 dropped", sameFiles(s.files,
                "config.json", "model.safetensors"));

        // Large weights beside GGUF: no GGUF suggestion.
        s = HuggingFace.suggest(files(
                "config.json", 1000,
                "model.safetensors", 4 * gb,
                "model-Q4_K_M.gguf", 2 * gb),
                HuggingFace.Kind.MODEL, null);
        check("hf weights beside gguf", s.variants.isEmpty()
                && s.files.contains("model.safetensors")
                && !s.files.contains("model-Q4_K_M.gguf"));

        // Dataset: everything except .gitattributes.
        s = HuggingFace.suggest(files(
                ".gitattributes", 100,
                "data/train.parquet", 1000,
                "README.md", 200),
                HuggingFace.Kind.DATASET, null);
        check("hf dataset all files", sameFiles(s.files,
                "data/train.parquet", "README.md"));

        // Subpath link: only inside it.
        s = HuggingFace.suggest(files(
                "a/one.gguf", 100, "b/two.gguf", 100, "top.txt", 10),
                HuggingFace.Kind.MODEL, "a");
        check("hf subpath selection", sameFiles(s.files, "a/one.gguf"));

        // Small files first.
        List<HuggingFace.RepoFile> order = files(
                "big.gguf", 4 * gb, "config.json", 1000,
                "mid.bin", 100L << 20, "a.json", 10);
        HuggingFace.downloadOrder(order);
        check("hf small files first",
                order.get(0).path.equals("a.json")
                && order.get(1).path.equals("config.json")
                && order.get(2).size > HuggingFace.SMALL_FILE);

        check("hf local relative guard",
                HuggingFace.localRelative("sub/model.gguf")
                        .equals("sub/model.gguf")
                && HuggingFace.localRelative("../evil") == null
                && HuggingFace.localRelative("/abs") == null);
    }

    // ------------------------------------------------------------ Send JSON
    static void sendJson() {
        LocalSend.DeviceInfo ours = LocalSend.ourInfo("Pink Beam",
                "AB12", 53317, true, true);
        String json = LocalSend.encodeDeviceInfo(ours, true);
        LocalSend.DeviceInfo back = LocalSend.parseDeviceInfo(json);
        check("send deviceinfo roundtrip", back.alias.equals("Pink Beam")
                && back.version.equals("2.1")
                && "Prism".equals(back.deviceModel)
                && "mobile".equals(back.deviceType)
                && back.port == 53317 && back.https()
                && back.isPrism() && back.prismParts && back.wantsAnswer());
        String register = LocalSend.encodeDeviceInfo(ours, false);
        check("send register omits port/protocol",
                !register.contains("\"port\"")
                && !register.contains("\"protocol\""));
        LocalSend.DeviceInfo old = LocalSend.parseDeviceInfo(
                "{\"alias\":\"Old Phone\",\"deviceModel\":null,"
                + "\"deviceType\":\"fridge\",\"fingerprint\":\"XYZ\","
                + "\"announcement\":true}");
        check("send deviceinfo tolerant", old.version.equals("1.0")
                && old.deviceModel == null
                && "other".equals(old.deviceType) && old.wantsAnswer()
                && old.https());

        LocalSend.PrepareRequest req = new LocalSend.PrepareRequest();
        req.info = ours;
        LocalSend.FileDto file = new LocalSend.FileDto();
        file.id = "f1";
        file.fileName = "Folder/sub/photo.jpg";
        file.size = 12345;
        file.fileType = "image/jpeg";
        req.files.put("f1", file);
        String prepareJson = LocalSend.encodePrepare(req);
        check("send prepare null fields", prepareJson.contains("\"sha256\": null")
                && prepareJson.contains("\"preview\": null")
                && prepareJson.contains("\"metadata\": null"));
        LocalSend.PrepareRequest parsed = LocalSend.parsePrepare(prepareJson);
        check("send prepare roundtrip", parsed.files.size() == 1
                && parsed.files.get("f1").fileName
                        .equals("Folder/sub/photo.jpg")
                && parsed.totalSize() == 12345
                && parsed.message() == null);

        LocalSend.PrepareRequest text = new LocalSend.PrepareRequest();
        text.info = ours;
        LocalSend.FileDto msg = new LocalSend.FileDto();
        msg.id = "t1";
        msg.fileName = "Text.txt";
        msg.fileType = "text/plain";
        msg.preview = "hello https://example.com/x";
        msg.size = msg.preview.getBytes(StandardCharsets.UTF_8).length;
        text.files.put("t1", msg);
        check("send text message detection",
                msg.preview.equals(text.message()));
        msg.size = msg.preview.length() + 100;
        check("send truncated preview is a file", text.message() == null);

        LocalSend.PrepareResponse resp = new LocalSend.PrepareResponse();
        resp.sessionId = "sess";
        resp.files.put("f1", "token1");
        LocalSend.PrepareResponse respBack = LocalSend.parsePrepareResponse(
                LocalSend.encodePrepareResponse(resp));
        check("send prepare response roundtrip",
                respBack.sessionId.equals("sess")
                && "token1".equals(respBack.files.get("f1")));
        check("send status json",
                LocalSend.statusJson("PIN required")
                        .contains("\"message\": \"PIN required\""));
    }

    static void sendPin() {
        LocalSend.PinGate gate = new LocalSend.PinGate();
        check("pin none configured",
                gate.check("", null, "1.2.3.4", 0)
                        == LocalSend.PinGate.Result.OK);
        check("pin missing asks without counting",
                gate.check("1234", null, "1.2.3.4", 0)
                        == LocalSend.PinGate.Result.REQUIRED
                && gate.check("1234", "1234", "1.2.3.4", 1)
                        == LocalSend.PinGate.Result.OK);
        for (int i = 0; i < 5; i++)
            gate.check("1234", "9999", "5.6.7.8", 1000 + i);
        check("pin lockout after 5 wrong",
                gate.check("1234", "1234", "5.6.7.8", 2000)
                        == LocalSend.PinGate.Result.TOO_MANY);
        check("pin lockout expires",
                gate.check("1234", "1234", "5.6.7.8", 1000 + 61_000)
                        == LocalSend.PinGate.Result.OK);
        check("pin clean", "1234".equals(LocalSend.cleanPin(" 1234 "))
                && LocalSend.cleanPin("123456789012345678901234567890123")
                        == null);
    }

    static void sendPaths() throws Exception {
        check("send safe relative traversal",
                LocalSend.safeRelative("../evil.txt") == null
                && LocalSend.safeRelative("/etc/passwd") == null
                && LocalSend.safeRelative("C:\\windows\\x") == null
                && "Folder/sub/file.txt".equals(
                        LocalSend.safeRelative("Folder\\sub\\file.txt")));
        check("send safe component",
                "a_b_c.txt".equals(LocalSend.safeComponent("a<b>c.txt"))
                && "_CON.txt".equals(LocalSend.safeComponent("CON.txt"))
                && LocalSend.safeComponent("..") == null
                && "name".equals(LocalSend.safeComponent("name... ")));
        StringBuilder longName = new StringBuilder();
        for (int i = 0; i < 300; i++) longName.append('a');
        longName.append(".txt");
        String safe = LocalSend.safeComponent(longName.toString());
        check("send safe component length", safe != null
                && safe.getBytes(StandardCharsets.UTF_8).length <= 200
                && safe.endsWith(".txt"));
        final Set<String> taken = set("a.txt", "a (1).txt");
        check("send unique name", "a (2).txt".equals(
                LocalSend.uniqueName("a.txt",
                        new java.util.function.Predicate<String>() {
                            @Override public boolean test(String n) {
                                return taken.contains(n);
                            }
                        })));
        check("send fallback name",
                LocalSend.fallbackName("", "abcdef123456")
                        .equals("file-abcdef12"));

        byte[] der = "fake-cert-der".getBytes(StandardCharsets.UTF_8);
        String fp = LocalSend.fingerprint(der);
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        StringBuilder want = new StringBuilder();
        for (byte b : md.digest(der))
            want.append(String.format("%02X", b & 0xff));
        check("send fingerprint format", fp.equals(want.toString())
                && fp.length() == 64 && LocalSend.isFingerprint(fp)
                && !LocalSend.isFingerprint(fp.toLowerCase())
                && !LocalSend.isFingerprint("XYZ"));
    }

    static void sendStateAndParts() {
        check("send state transitions",
                LocalSend.State.PREPARING.canGoTo(LocalSend.State.WAITING)
                && LocalSend.State.WAITING.canGoTo(LocalSend.State.NEED_PIN)
                && LocalSend.State.NEED_PIN.canGoTo(LocalSend.State.SENDING)
                && LocalSend.State.SENDING.canGoTo(LocalSend.State.PARTIAL)
                && !LocalSend.State.SENDING.canGoTo(LocalSend.State.DECLINED)
                && !LocalSend.State.DONE.canGoTo(LocalSend.State.SENDING)
                && LocalSend.State.WAITING.canGoTo(LocalSend.State.BUSY)
                && LocalSend.State.DONE.isOver()
                && LocalSend.State.SENDING.isActive());
        List<long[]> ranges = LocalSend.partRanges(100L << 20);
        long total = 0;
        for (long[] r : ranges) total += r[1];
        check("send part ranges", ranges.size() == 4
                && total == (100L << 20)
                && LocalSend.rangesComplete(ranges, 100L << 20)
                && ranges.get(0)[0] == 0);
        check("send ranges incomplete/overlap",
                !LocalSend.rangesComplete(
                        Arrays.asList(new long[]{0, 10}), 20)
                && LocalSend.rangesOverlap(
                        Arrays.asList(new long[]{0, 10}), 5, 15)
                && !LocalSend.rangesOverlap(
                        Arrays.asList(new long[]{0, 10}), 10, 20));
        check("send first url",
                "https://example.com/a".equals(
                        LocalSend.firstUrl("see https://example.com/a)."))
                && LocalSend.firstUrl("no link") == null);
    }

    static void sendNamesAndAddresses() {
        check("send presets", LocalSend.PRESETS.length == 20
                && LocalSend.PRESETS[0][0].equals("Pink Beam"));
        String random = LocalSend.randomName(new Random(42));
        boolean known = false;
        for (String[] p : LocalSend.PRESETS)
            if (p[0].equals(random)) known = true;
        check("send random name is a preset", known);
        check("send clean alias",
                "Pink Beam".equals(LocalSend.cleanAlias("  Pink\n Beam  "))
                && LocalSend.cleanAlias("x".repeat(60)).length() == 48);
        check("send beam color",
                LocalSend.beamColor("Pink Beam") != null
                && LocalSend.beamColor("Pink Beam").startsWith("#"));
        String[] addr = LocalSend.parseAddress("192.168.1.20");
        check("send address parse", addr != null
                && addr[0].equals("192.168.1.20")
                && addr[1].equals("53317"));
        addr = LocalSend.parseAddress("192.168.1.20:53318");
        check("send address with port", addr != null
                && addr[1].equals("53318")
                && LocalSend.parseAddress("not-an-ip") == null
                && LocalSend.parseAddress("999.1.1.1") == null);
        List<String> neighbours = LocalSend.neighbours("192.168.1.20", 24);
        check("send neighbours", neighbours.size() == 253
                && !neighbours.contains("192.168.1.20")
                && neighbours.contains("192.168.1.1"));
        check("send usable address",
                LocalSend.usableAddress("192.168.1.20")
                && !LocalSend.usableAddress("127.0.0.1")
                && !LocalSend.usableAddress("169.254.1.1"));
    }

    // ------------------------------------------------------------ list prep
    static void listPrep() {
        List<Models.DownloadItem> all = new ArrayList<>();
        for (int i = 0; i < 10_000; i++) {
            Models.DownloadItem d = new Models.DownloadItem();
            d.id = i;
            d.url = "https://example.com/file-" + i + ".bin";
            d.fileName = "file-" + i + ".bin";
            d.status = i % 10 == 0 ? "trashed"
                    : i % 3 == 0 ? "completed" : "paused";
            d.categoryId = i % 2 == 0 ? "video" : "music";
            d.queueId = i % 5;
            d.totalSize = i * 1000L;
            d.downloaded = i * 500L;
            d.addedAt = i;
            all.add(d);
        }
        long start = System.nanoTime();
        List<Models.DownloadItem> visible =
                ListPrep.visible(all, "all", "", "added");
        List<Models.DownloadItem> searched =
                ListPrep.visible(all, "all", "file-999", "name");
        List<Models.DownloadItem> bySize =
                ListPrep.visible(all, "finished", "", "size");
        List<Models.DownloadItem> byProgress =
                ListPrep.visible(all, "cat:video", "", "progress");
        Map<String, Integer> cats = new HashMap<>();
        Map<Long, Integer> queues = new HashMap<>();
        int[] counts = ListPrep.counts(all, cats, queues);
        long ms = (System.nanoTime() - start) / 1_000_000;
        check("listprep 10k filter/sort", visible.size() == 9000
                && visible.get(0).addedAt > visible.get(1).addedAt
                && searched.size() >= 1
                && bySize.get(0).totalSize >= bySize.get(1).totalSize
                && !byProgress.isEmpty());
        check("listprep counts", counts[2] == 1000
                && counts[0] + counts[1] == 9000
                && cats.get("video") + cats.get("music") == 9000);
        check("listprep 10k timing", ms < 5000, ms + " ms for 4 passes");
    }
}
