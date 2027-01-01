import com.sepehr.prism.core.HyperIslandPayload;
import com.sepehr.prism.core.Json;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** HyperIsland focus-payload shape/size checks (pure JVM). */
public class NotificationTest {
    static int pass = 0, fail = 0;
    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("PASS " + name); }
        else { fail++; System.out.println("FAIL " + name); }
    }

    @SuppressWarnings("unchecked")
    public static void main(String[] args) {
        List<HyperIslandPayload.Action> acts = Arrays.asList(
                new HyperIslandPayload.Action(HyperIslandPayload.ACTION_PAUSE, "Pause", 3),
                new HyperIslandPayload.Action(HyperIslandPayload.ACTION_CANCEL, "Cancel", 3));
        String json = HyperIslandPayload.download(
                "Arma.3.Ultimate.part01.rar", "1.2 GB / 4.0 GB · 5 MB/s",
                "5 MB/s · 9 min", 30, acts);
        check("payload under 3072 bytes",
                json.getBytes(StandardCharsets.UTF_8).length <= 3072);
        check("payload compact (no newlines)", !json.contains("\n"));
        Map<String, Object> root = Json.parseObject(json);
        Map<String, Object> v2 = (Map<String, Object>) root.get("param_v2");
        check("param_v2 present", v2 != null);
        check("protocol 3", ((Number) v2.get("protocol")).intValue() == 3);
        check("business set", "prism_download".equals(v2.get("business")));
        check("enableFloat false (updates do not expand island)",
                Boolean.FALSE.equals(v2.get("enableFloat")));
        check("updatable true (in-place update)",
                Boolean.TRUE.equals(v2.get("updatable")));
        check("islandFirstFloat true (first appearance only)",
                Boolean.TRUE.equals(v2.get("islandFirstFloat")));
        Map<String, Object> base = (Map<String, Object>) v2.get("baseInfo");
        check("baseInfo title", String.valueOf(base.get("title")).contains("part01"));
        check("baseInfo picFunction is miui.focus.pic_*",
                HyperIslandPayload.PIC_KEY.equals(base.get("picFunction")));
        Map<String, Object> prog = (Map<String, Object>) v2.get("progressInfo");
        check("progress 30", ((Number) prog.get("progress")).intValue() == 30);
        check("progress lime", HyperIslandPayload.LIME.equals(prog.get("colorProgress")));
        List<Object> defs = (List<Object>) v2.get("actions");
        check("two action defs", defs != null && defs.size() == 2);
        Map<String, Object> def0 = (Map<String, Object>) defs.get(0);
        check("action def key prefixed",
                HyperIslandPayload.ACTION_PAUSE.equals(def0.get("action")));
        check("actionIntentType service", ((Number) def0.get("actionIntentType")).intValue() == 3);
        Map<String, Object> island = (Map<String, Object>) v2.get("param_island");
        check("param_island present", island != null);
        check("small island area", island.get("smallIslandArea") != null);
        check("big island area", island.get("bigIslandArea") != null);

        // Indeterminate + very long Persian filename stays in budget.
        StringBuilder longName = new StringBuilder();
        for (int i = 0; i < 40; i++) longName.append("فایل-بسیار-طولانی-");
        String json2 = HyperIslandPayload.download(longName + ".zip",
                "در حال دانلود", "", -1, acts);
        check("long-name payload under 3072 bytes",
                json2.getBytes(StandardCharsets.UTF_8).length <= 3072);
        Map<String, Object> v22 = (Map<String, Object>)
                Json.parseObject(json2).get("param_v2");
        Map<String, Object> prog2 = (Map<String, Object>) v22.get("progressInfo");
        check("indeterminate progress 0",
                ((Number) prog2.get("progress")).intValue() == 0);

        // Resume variant.
        String json3 = HyperIslandPayload.download("a.iso", "Paused · 10 MB",
                "", 5, Collections.singletonList(new HyperIslandPayload.Action(
                        HyperIslandPayload.ACTION_RESUME, "Resume", 3)));
        check("resume action present", json3.contains("miui.focus.action_resume"));

        System.out.println("NotificationTest: " + pass + " PASS, " + fail + " FAIL");
        if (fail > 0) System.exit(1);
    }
}
