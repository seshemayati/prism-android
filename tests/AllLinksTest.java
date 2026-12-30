import com.sepehr.prism.core.*;
import java.util.*;

/**
 * v1.0.1 "all links / parts" tests: extraction from realistic pasted
 * text (Persian download-site part lists, HTML anchors, markdown,
 * duplicates, junk), part-series recognition/sorting/grouping and
 * missing-part detection.
 */
public class AllLinksTest {
    static int failures = 0;

    static int check(String name, boolean ok, String detail) {
        System.out.println((ok ? "PASS " : "FAIL ") + name + " " + detail);
        return ok ? 0 : 1;
    }

    public static void main(String[] args) {
        failures += testPersianPartList();
        failures += testHtmlAndMarkdown();
        failures += testPatterns();
        failures += testMissingAndDuplicates();
        failures += testJunkAndSingles();
        System.out.println(failures == 0 ? "ALL ALLLINKS TESTS PASSED"
                : failures + " ALLLINKS TEST(S) FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static List<String> names(AllLinks.Result r) {
        List<String> out = new ArrayList<>();
        for (AllLinks.Entry e : r.entries) out.add(e.fileName);
        return out;
    }

    static int testPersianPartList() {
        int f = 0;
        // Typical Iranian site block: "تمام لینک‌ها برای IDM" + part links
        // out of order, with Persian text and a duplicate.
        String text = "لینک‌های دانلود فیلم\n"
                + "تمام لینک‌ها برای IDM:\n"
                + "پارت ۳: https://dl.example.ir/movie/Movie.2024.part3.rar\n"
                + "پارت ۱: https://dl.example.ir/movie/Movie.2024.part1.rar\n"
                + "پارت ۲: https://dl.example.ir/movie/Movie.2024.part2.rar\n"
                + "https://dl.example.ir/movie/Movie.2024.part2.rar\n"
                + "رمز فایل: www.example.ir\n";
        AllLinks.Result r = AllLinks.analyze(text);
        f += check("fa parts count", r.entries.size() == 3, names(r).toString());
        f += check("fa parts sorted", names(r).equals(Arrays.asList(
                "Movie.2024.part1.rar", "Movie.2024.part2.rar",
                "Movie.2024.part3.rar")), names(r).toString());
        f += check("fa parts grouped", r.groups.size() == 1
                && r.groups.get(0).isSeries(), String.valueOf(r.groups.size()));
        f += check("fa parts none missing", !r.hasMissingParts(), "");
        f += check("fa duplicate removed", r.duplicatesRemoved == 1,
                String.valueOf(r.duplicatesRemoved));
        f += check("fa part numbers", r.entries.get(0).part == 1
                && r.entries.get(2).part == 3, "");
        return f;
    }

    static int testHtmlAndMarkdown() {
        int f = 0;
        String html = "<div class=\"links\">"
                + "<a href=\"https://cdn.site.com/g/Game.part02.rar\">پارت دوم</a>"
                + "<a href='https://cdn.site.com/g/Game.part01.rar'>پارت اول</a>"
                + "<a href=\"/relative/page.html\">صفحه</a>"
                + "<a href=\"javascript:void(0)\">x</a>"
                + "<a href=\"https://cdn.site.com/g/readme.txt?x=1&amp;y=2\">readme</a>"
                + "</div>\n"
                + "[پارت سوم](https://cdn.site.com/g/Game.part03.rar)\n"
                + "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&dn=Game+ISO\n"
                + "ftp://files.site.com/pub/Game.part04.rar";
        AllLinks.Result r = AllLinks.analyze(html);
        f += check("html count", r.entries.size() == 6, names(r).toString());
        f += check("html parts first sorted", names(r).subList(0, 4).equals(
                Arrays.asList("Game.part01.rar", "Game.part02.rar",
                        "Game.part03.rar", "Game.part04.rar")), names(r).toString());
        f += check("html entity decoded",
                r.entries.stream().anyMatch(e -> e.url.contains("x=1&y=2")), "");
        f += check("magnet kept with dn name",
                r.entries.stream().anyMatch(e -> e.fileName.equals("Game ISO")), "");
        f += check("relative/js skipped",
                r.entries.stream().noneMatch(e -> e.url.contains("relative")
                        || e.url.contains("javascript")), "");
        return f;
    }

    static int testPatterns() {
        int f = 0;
        // .001/.002 split archive
        AllLinks.Result split = AllLinks.analyze(
                "https://x.ir/a/Setup.zip.002 https://x.ir/a/Setup.zip.001 "
                        + "https://x.ir/a/Setup.zip.003");
        f += check("split .001 sorted", names(split).equals(Arrays.asList(
                "Setup.zip.001", "Setup.zip.002", "Setup.zip.003")),
                names(split).toString());
        // CD1/CD2
        AllLinks.Result cd = AllLinks.analyze(
                "https://x.ir/Film.CD2.avi\nhttps://x.ir/Film.CD1.avi");
        f += check("cd sorted", names(cd).equals(Arrays.asList(
                "Film.CD1.avi", "Film.CD2.avi")), names(cd).toString());
        // file-1/file-2 generic, natural order (2 before 10)
        StringBuilder sb = new StringBuilder();
        for (int i : new int[]{10, 2, 1, 3})
            sb.append("https://x.ir/pack/file-").append(i).append(".zip\n");
        AllLinks.Result generic = AllLinks.analyze(sb.toString());
        f += check("generic natural sort", names(generic).equals(Arrays.asList(
                "file-1.zip", "file-2.zip", "file-3.zip", "file-10.zip")),
                names(generic).toString());
        f += check("generic missing reported",
                generic.groups.get(0).missing.equals(
                        Arrays.asList(4, 5, 6, 7, 8, 9)),
                generic.groups.get(0).missing.toString());
        // A lone numbered file is not forced into a series.
        AllLinks.Result lone = AllLinks.analyze("https://x.ir/photo-7.jpg");
        f += check("lone generic not series", lone.entries.get(0).part == -1,
                String.valueOf(lone.entries.get(0).part));
        // Years / resolutions are not parts.
        AllLinks.Result movie = AllLinks.analyze(
                "https://x.ir/Movie.2024.1080p.mkv https://x.ir/Other.2023.720p.mkv");
        f += check("year/resolution not parts",
                movie.entries.stream().allMatch(e -> e.part == -1),
                names(movie).toString());
        // Two different series stay separate.
        AllLinks.Result two = AllLinks.analyze(
                "https://x.ir/A.part1.rar https://x.ir/B.part1.rar "
                        + "https://x.ir/A.part2.rar https://x.ir/B.part2.rar");
        f += check("two series grouped", two.groups.size() == 2
                && names(two).equals(Arrays.asList("A.part1.rar", "A.part2.rar",
                        "B.part1.rar", "B.part2.rar")), names(two).toString());
        return f;
    }

    static int testMissingAndDuplicates() {
        int f = 0;
        AllLinks.Result r = AllLinks.analyze(
                "https://x.ir/S.part2.rar https://x.ir/S.part4.rar "
                        + "https://x.ir/S.part4.rar");
        f += check("missing 1 and 3",
                r.groups.get(0).missing.equals(Arrays.asList(1, 3)),
                r.groups.get(0).missing.toString());
        f += check("hasMissingParts", r.hasMissingParts(), "");
        f += check("duplicate counted", r.duplicatesRemoved == 1
                && r.entries.size() == 2, "");
        // Trailing punctuation from sentences is trimmed, parens in URL kept.
        List<String> urls = AllLinks.extract(
                "دانلود: (https://x.ir/a(1).zip). و https://x.ir/b.zip، تمام");
        f += check("punctuation trimmed", urls.contains("https://x.ir/a(1).zip")
                && urls.contains("https://x.ir/b.zip"), urls.toString());
        return f;
    }

    static int testJunkAndSingles() {
        int f = 0;
        f += check("empty text", AllLinks.analyze("").entries.isEmpty(), "");
        f += check("no links", AllLinks.analyze("سلام دنیا، لینکی نیست")
                .entries.isEmpty(), "");
        AllLinks.Result singles = AllLinks.analyze(
                "https://x.ir/manual.pdf and https://y.ir/setup.exe");
        f += check("singles kept in order", names(singles).equals(
                Arrays.asList("manual.pdf", "setup.exe")), names(singles).toString());
        f += check("natural compare", AllLinks.naturalCompare(
                "part2.rar", "part10.rar") < 0, "");
        return f;
    }
}
