package io.github.aiops.workbench.cases;

import java.util.regex.Pattern;

/** Resolve the request separately from measurements. A second plausible intent needs review. */
enum CaseTopic {
    CONTINUATION, INSTALLATION, REVIEW;

    private static final String INSTALL = "取(?:り)?付(?:け)?";
    private static final Pattern MENTIONS_INSTALLATION = Pattern.compile(INSTALL);
    private static final Pattern RESOLVED = Pattern.compile(INSTALL
            + "(?:の件|の問題|作業)?(?:は|が|も|を)?(?:無事に?)?"
            + "(?:解決し(?:た|ました)|解決済み?|完了し(?:た|ました)|不要になった|不要になりました"
            + "|(?:でき|出来|られ)(?:た|ました))(?=$|[。!、,]|ので|から)");
    private static final String OTHER = "(?:返品|返金|交換|キャンセル)";
    private static final Pattern OTHER_REQUEST = Pattern.compile(OTHER);
    // Suppress only an explicitly negated request, never other requests in the same message.
    private static final Pattern DECLINED = Pattern.compile(OTHER + "(?:を|は|が|の)?"
            + "(?:(?:したい|する|希望する|希望している)?"
            + "(?:(?:わけ|つもり)?(?:では|じゃ)|(?:つもり|予定|意思)(?:は|が))(?:ありません|ない|なく)"
            + "|(?:希望し|し)(?:ていません|ていない|ません|ない)|不要です|したく(?:ありません|ない))"
            + "(?=$|[。!、,]|ですが|が|けど|ので|て)");

    static CaseTopic of(String excerpt) {
        if (RESOLVED.matcher(excerpt).find()
                || OTHER_REQUEST.matcher(DECLINED.matcher(excerpt).replaceAll("")).find()) return REVIEW;
        return MENTIONS_INSTALLATION.matcher(excerpt).find() ? INSTALLATION : CONTINUATION;
    }
}
