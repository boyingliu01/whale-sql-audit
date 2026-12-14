package io.github.boyingliu01.whaleaudit.bench.nfr;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

/** Phase C 各命令共用的结论结构与落盘方式。 */
final class NfrOut {

    private NfrOut() {
    }

    static void write(NfrOptions options, String json) throws IOException {
        String out = options.get("out", "");
        if (out.isEmpty()) {
            return;
        }
        Path path = Paths.get(out);
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        Files.write(path, json.getBytes(Charset.forName("UTF-8")));
    }

    static NfrJson cases(List<Case> cases) {
        NfrJson array = new NfrJson().arrayStart();
        for (Case item : cases) {
            array.objectStart()
                    .field("id", item.id)
                    .field("expected", item.expected)
                    .field("passed", item.passed)
                    .field("detail", item.detail)
                    .raw("observations", item.observations == null ? "{}" : item.observations.toString())
                    .endObject();
        }
        return array.endArray();
    }

    static int passed(List<Case> cases) {
        int count = 0;
        for (Case item : cases) {
            if (item.passed) {
                count++;
            }
        }
        return count;
    }

    /** 一条用例的结论；任何异常都转成 FAIL 记录，不让整批中断。 */
    static final class Case {
        final String id;
        final String expected;
        final boolean passed;
        final String detail;
        final NfrJson observations;

        Case(String id, String expected, boolean passed, String detail, NfrJson observations) {
            this.id = id;
            this.expected = expected;
            this.passed = passed;
            this.detail = detail;
            this.observations = observations;
        }

        static Case failed(String id, String expected, Exception e) {
            return new Case(id, expected, false,
                    e.getClass().getSimpleName() + ": " + e.getMessage(), null);
        }
    }
}
