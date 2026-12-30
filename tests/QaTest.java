import com.sepehr.prism.util.Format;
import com.sepehr.prism.core.*;
import com.sepehr.prism.data.Models.*;
import com.sepehr.prism.engine.DownloadEngine;
import java.util.*;

/** QA 1.1.1 regression tests (filename display, speed formatting). */
public class QaTest {
    static int pass = 0, fail = 0;
    static void check(String name, Object got, Object want) {
        if (String.valueOf(got).equals(String.valueOf(want))) { pass++; System.out.println("PASS " + name); }
        else { fail++; System.out.println("FAIL " + name + " got=" + got + " want=" + want); }
    }
    public static void main(String[] args) {
        check("speed zero explicit", Format.speedOrZero(0), "0 B/s");
        check("speed negative explicit", Format.speedOrZero(-5), "0 B/s");
        check("short name untouched", Format.displayName("a.part1.rar", 34), "a.part1.rar");
        String d = Format.displayName(
            "Arma.3.Ultimate.Edition.v2.18.Crack.Only-Simha.ir.part23.rar", 34);
        check("part tail preserved", d.endsWith("part23.rar"), true);
        check("no mid-word cut", d.contains("Ulti...") || d.contains("...ir"), false);
        check("display length bounded", d.length() <= 34, true);
        String e = Format.displayName("Some.Very.Long.Movie.Name.2026.1080p.WEB-DL.mkv", 34);
        check("extension preserved", e.endsWith(".mkv"), true);
        check("null name", Format.displayName(null, 34), "");
        // sanitize caps long names, keeps extension
        StringBuilder longName = new StringBuilder();
        for (int i = 0; i < 60; i++) longName.append("verylongtitle.");
        longName.append("part01.rar");
        String sn = DownloadEngine.sanitize(longName.toString());
        check("sanitize byte cap", sn.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 200, true);
        check("sanitize keeps ext", sn.endsWith(".rar"), true);
        check("sanitize null", DownloadEngine.sanitize(null), "download");
        // schedule window
        Schedule sch = new Schedule();
        sch.enabled = true; sch.startTime = "02:00"; sch.stopTime = "06:00";
        Calendar c = Calendar.getInstance();
        c.set(Calendar.HOUR_OF_DAY, 3); c.set(Calendar.MINUTE, 0);
        check("schedule inside window", sch.shouldBeRunning(c.getTimeInMillis()), true);
        c.set(Calendar.HOUR_OF_DAY, 12);
        check("schedule outside window", sch.shouldBeRunning(c.getTimeInMillis()), false);
        sch.startTime = "23:00"; sch.stopTime = "05:00";
        c.set(Calendar.HOUR_OF_DAY, 1);
        check("schedule overnight", sch.shouldBeRunning(c.getTimeInMillis()), true);
        // part series ascending within same batch
        List<DownloadItem> items = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (int i = 23; i >= 1; i--) {
            DownloadItem di = new DownloadItem();
            di.id = 100 - i; di.fileName = "Arma.3.part" + i + ".rar";
            di.status = "paused"; di.addedAt = now; di.categoryId = "compressed";
            items.add(di);
        }
        List<DownloadItem> vis = ListPrep.visible(items, "all", "", "added");
        check("parts ascending first", vis.get(0).fileName, "Arma.3.part1.rar");
        check("parts ascending last", vis.get(22).fileName, "Arma.3.part23.rar");
        // percent clamp
        DownloadItem over = new DownloadItem();
        over.totalSize = 100; over.downloaded = 250; over.status = "downloading";
        check("percent clamped", over.percent(), 100.0);
        System.out.println("QaTest: " + pass + "/" + (pass + fail) + " passed");
        if (fail > 0) System.exit(1);
    }
}
