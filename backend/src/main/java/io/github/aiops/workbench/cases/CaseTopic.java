package io.github.aiops.workbench.cases;

import java.util.regex.Pattern;

/** Resolve the request separately from measurements. A second plausible intent needs review. */
enum CaseTopic {
    CONTINUATION, MENTION, INSTALLATION, REVIEW;

    private static final String INSTALL = "(?:取(?:り)?付(?:け)?|設置)";
    private static final Pattern MENTIONS_INSTALLATION = Pattern.compile(INSTALL);
    // Require a complete request. Quoting a past question or denying it must not reopen installation.
    private static final Pattern ASKS_ABOUT_INSTALLATION = Pattern.compile(INSTALL
            + "(?:(?:の件|の方法|方法|方)?(?:についての?|に関して|の|を|に|は|が)?(?:改めて|再度|もう一度)?"
            + "(?:(?:質問|相談)(?:です|します|したい(?:です)?|があります|に戻ります|を再開します)?"
            + "|教えて(?:ください|下さい|いただけますか|もらえますか)?|困っています|戻ります"
            + "|(?:戻りたい|確認したい|知りたい)(?:です)?)"
            + "|(?:が|は)?(?:でき|出来|られ|可能)(?:ます|る|です)?(?:か|でしょうか))"
            + "(?=$|[。!?、,])");
    private static final String SUBJECT = INSTALL
            + "(?:について|に関する)?(?:の?(?:件|問題|質問|相談|依頼|問い合わせ|お尋ね)|作業)?";
    private static final Pattern DENIED_INSTALLATION = Pattern.compile(SUBJECT
            + "(?:というわけ|ということ)?(?:では|じゃ)(?:ありません|ない(?:です)?|なく(?:て)?)"
            + "(?=$|[。!、,]|が|けど|ので)");
    // Accept completed predicates only. A question or a negated withdrawal keeps the request open.
    private static final String NOT_NEEDED = "(?:不要(?:です|だ|でした|にな(?:った|りました))?"
            + "|必要(?:は|が)?(?:ありません|ない(?:です)?)|(?:要|い)りません)";
    private static final Pattern RESOLVED = Pattern.compile(SUBJECT
            + "(?:は|が|も|を)?[、,]?(?:無事に?|もう|既に|すでに|やっぱり|やはり)?"
            + "(?:(?:解決し(?:た|ました)|解決済み?|完了し(?:た|ました)|" + NOT_NEEDED
            + "|取(?:り)?下げ(?:ます|ました|た)|(?:撤回|取消)し(?:ます|ました|た)"
            + "|もういい(?:です)?|しません"
            + "|大丈夫(?:です)?|問題(?:は|が)?ありません"
            + "|終わ(?:った|りました)|終え(?:た|ました)|(?:でき|出来|られ)(?:た|ました))(?=$|[。!、,]|ので|から)"
            + "|(?:やめ(?:ます|ました|た)|中止し(?:ます|ました|た)|(?:諦め|あきらめ)(?:ます|ました|た)"
            + "|結構(?:です|だ))(?=$|[。!、,]|ので|から|が|けど))"
            + "|(?:もう)?取(?:り)?付(?:け)?ません(?=$|[。!、,]|ので|から)");
    private static final Pattern ONLY_REQUEST = Pattern.compile(
            "(?:今は|今回は|次は|あとは|代わりに)[、,:]?\\s*([^。!?、,]+?)(?:だけ|のみ)(?:を|が)?"
            + "(?:お願い|希望|知りたい|教えて|してほしい|送って|ください|下さい)");
    private static final String OTHER = "(?:返品|返金|交換|キャンセル)";
    private static final Pattern OTHER_REQUEST = Pattern.compile(OTHER);
    // Suppress only an explicitly negated request, never other requests in the same message.
    private static final Pattern DECLINED = Pattern.compile(OTHER + "(?:を|は|が|の)?"
            + "(?:(?:したい|する|希望する|希望している)?"
            + "(?:(?:わけ|つもり)?(?:では|じゃ)|(?:つもり|予定|意思)(?:は|が))(?:ありません|ない|なく)"
            + "|(?:希望し|し)(?:ていません|ていない|ません|ない)|不要です|したく(?:ありません|ない))"
            + "(?=$|[。!、,]|ですが|が|けど|ので|て)");

    static CaseTopic of(String excerpt) {
        if (DENIED_INSTALLATION.matcher(excerpt).find() || RESOLVED.matcher(excerpt).find()
                || OTHER_REQUEST.matcher(DECLINED.matcher(excerpt).replaceAll("")).find()) return REVIEW;
        var request = ONLY_REQUEST.matcher(excerpt);
        while (request.find()) {
            if (!MENTIONS_INSTALLATION.matcher(request.group(1)).find()) return REVIEW;
        }
        if (ASKS_ABOUT_INSTALLATION.matcher(excerpt).find()) return INSTALLATION;
        return MENTIONS_INSTALLATION.matcher(excerpt).find() ? MENTION : CONTINUATION;
    }
}
