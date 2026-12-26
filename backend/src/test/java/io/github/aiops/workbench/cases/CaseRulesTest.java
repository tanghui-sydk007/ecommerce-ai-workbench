package io.github.aiops.workbench.cases;

import java.time.OffsetDateTime;
import java.util.List;

import io.github.aiops.workbench.cases.CaseRules.Scope;
import io.github.aiops.workbench.cases.Policy.Event;
import io.github.aiops.workbench.cases.Policy.Rule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class CaseRulesTest {
    private final OffsetDateTime order = OffsetDateTime.parse("2026-12-01T09:00:00+09:00");
    private final OffsetDateTime application = order.plusDays(11);
    private final OffsetDateTime boundary = OffsetDateTime.parse("2026-12-10T00:00:00+09:00");

    @Test
    void anIncompleteEventOrIntervalCannotSelectAPolicy() {
        var valid = new Rule("JP", "v1", Event.ORDER, order, boundary, "手册");
        var missing = new Rule("JP", "v2", Event.ORDER, null, null, "手册");
        assertNull(Policy.select("JP", List.of(missing), order, application));
        assertNull(Policy.select("JP", List.of(valid, missing), order, application));
        assertNull(Policy.select("JP", List.of(new Rule("JP", "v1", null, order, null, "手册")), order, application));
        assertNull(Policy.select("JP", List.of(valid), null, application));
        assertEquals(valid, Policy.select("JP", List.of(valid), order, null));
        assertNull(Policy.select("JP", List.of(valid), boundary, application));
    }

    @Test
    void unobservedEventsDoNotProveFuturePolicyCoverage() {
        for (var event : List.of(Event.ORDER, Event.APPLICATION)) {
            var rule = new Rule("JP", "next", event, order.plusYears(1), null, "手册");
            assertNull(Policy.select("JP", List.of(rule), order.plusYears(5), application.plusYears(104)));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"先ほどの数字は、横幅です。", "先ほどの数字は、推測です。",
            "先ほどの数値は厚さではなく、天板の横幅です。", "先ほどの数字は、カタログから引用しました。",
            "前回の寸法は ， 目測でした。", "先ほどの数字は, 仕様書の数値です。",
            "40mmと書いたのは説明書の値です。", "実物はまだ測っていません。"})
    void punctuationDoesNotChangeWhatTheNumberDescribes(String text) {
        for (var mm : List.of("30", "40")) {
            var initial = new CaseFeed.Mail("1", "a", 1, "トレー取り付け。天板は" + mm + "mmです。", "a", order);
            var revoked = new CaseFeed.Mail("2", "b", 1, text.replace("40mm", mm + "mm"), "a", order.plusHours(1));
            var corrected = new CaseFeed.Mail("3", "c", 1, "天板の厚さは32mmです。", "a", order.plusHours(2));
            var result = CaseIntake.extract(List.of(initial, revoked), true, true);
            assertNull(result.measurement());
            assertTrue(result.needsReview());
            assertEquals("32 mm", CaseIntake.extract(List.of(initial, revoked, corrected), true, true).measurement());
        }
    }

    private CaseIntake.Result followUp(String question) {
        var first = new CaseFeed.Mail("1", "a", 1, "トレー取り付け。天板は40mmです。", "a", order);
        var next = new CaseFeed.Mail("2", "b", 1, question, "a", order.plusHours(1));
        return CaseIntake.extract(List.of(next, first), true, true);
    }

    @ParameterizedTest
    @ValueSource(strings = {"先ほどお伝えしたのは横幅です。厚みを測ったことはありません。",
            "別の机にも取り付けられますか？", "他のデスクでも設置できますか。", "もう一台の机に取付可能ですか？",
            "先ほどの数字は横幅のことです。", "先程の寸法は奥行きの値でした。", "前回の数値は幅を指しています。",
            "先ほどの数字は推測で、実測値ではありません。", "前回の数値は奥行きでした。",
            "先ほどお伝えしたのは幅です。", "厚さを測ったことがないです。", "天板は計測したことがありません。",
            "先ほどの40mmは横幅です。", "先ほどの寸法は目測で、まだ確認中です。", "実測値ではありません。"})
    void aDifferentDimensionOrExplicitNonMeasurementRetractsThickness(String text) {
        var result = followUp(text);
        assertNull(result.measurement());
        assertTrue(result.needsReview());
        assertTrue(result.missing().contains("厚度及单位"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"取り付けはもう大丈夫です。欠品しているネジを送ってください。",
            "取り付けはもう不要です。領収書を再発行してください。", "取り付けは不要になりました。領収書を再発行してください。",
            "設置の相談はもう必要ありません。", "取付はもう要りません。", "取り付けは不要だ。",
            "取り付けの質問ではありません。領収書を再発行してください。", "設置に関する相談じゃないです。",
            "取付についての問い合わせではなく、納品書の件です。",
            "取り付けの質問は取り下げます。領収書を再発行してください。", "設置の相談を撤回します。",
            "今は、領収書の再発行だけお願いします。", "今は領収書の再発行だけお願いします。",
            "設置の件は大丈夫です。", "今回は、納品書の送付のみを希望します。", "あとは、説明書だけ送ってください。"})
    void aResolvedInstallationOrAnExclusiveNewRequestSuspendsInstallation(String text) {
        var result = followUp(text);
        assertNull(result.measurement());
        assertTrue(result.needsReview());
        assertTrue(result.missing().contains("当前诉求"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"引き続き同じトレーの件です。", "横幅はまだ測っていません。",
            "取り付けはまだ必要です。", "取り付けは不要ではありません。", "取り付けはもう不要ですか？",
            "設置は不要になっていません。", "設置は必要ないわけではありません。",
            "同じ机にも取り付けられますか？", "別の机ではなく、同じ机に設置できますか？",
            "先ほどの数字は横幅のことではありません。", "設置の相談を撤回しません。",
            "先ほどの数字は、推測ではなく、実測値です。", "取り付けの質問は取り下げません。",
            "先ほどの数字は推測ではなく、実測値です。", "取り付けはもう大丈夫ですか？",
            "取り付けはまだ大丈夫ではありません。", "今は、取り付け方法だけ教えてください。"})
    void anUnrelatedDimensionOrAnInstallationQuestionKeepsTheReading(String text) {
        var result = followUp(text);
        assertEquals("40 mm", result.measurement());
        assertEquals("安装适配", result.intent());
        assertFalse(result.needsReview());
    }

    @Test
    void aCorrectionCanDistinguishWidthFromThickness() {
        assertEquals("32 mm", followUp("先ほどの数字は横幅です。天板の厚さは32mmです。").measurement());
        assertEquals("32 mm", followUp("先ほどの数値は推測で、実測値ではありません。実測は32mmです。").measurement());
    }

    @ParameterizedTest
    @ValueSource(strings = {"先ほどの数字はカタログから引用しました。手元の板はまだ測っていません。",
            "天板はまだ測っておりません。先ほどの数値は推測です。", "手元の板はまだ測っていません。",
            "天板はまだ測っておりません。", "天板はまだ測っていません。", "天板の厚さはまだ分かりません。",
            "先ほどの数値は推測です。", "前回の寸法は説明書に載っている値です。", "先程の4cmは目測でした。",
            "先ほどの数字はカタログから引用しました。", "厚みは実測値ではありません。",
            "前回の厚みはカタログ値でした。", "先ほどの数字はあくまで推測です。",
            "先ほどの数字は仕様書から引用しました。40mmです。"})
    void anEstimateOrQuotedSpecificationWithdrawsTheReport(String text) {
        var result = followUp(text);
        assertEquals("安装适配", result.intent());
        assertNull(result.measurement());
        assertTrue(result.needsReview());
        assertTrue(result.missing().contains("厚度及单位"));
    }

    @Test
    void aComparisonDoesNotWithdrawTheBuyersMeasurement() {
        for (var text : List.of("もう一度ご確認ください。", "カタログには35mmとあります。", "説明書は35mmまでです。",
                "先ほどの数値は推測ではありません。", "手元の板はまだ取り付けておりません。")) {
            assertEquals("40 mm", followUp(text).measurement(), text);
        }
        assertEquals("32 mm", followUp("先ほどの数字は推測です。実測は32mmです。").measurement());
        assertEquals("32 mm", followUp("先ほどの40mmはカタログの数値です。天板は3.2cmです。").measurement());
    }

    @ParameterizedTest
    @ValueSource(strings = {"設置は終わりました。今は領収書の再発行だけお願いします。", "設置の件は解決しました。",
            "取り付けが終わりました。", "今は請求書の送付のみお願いします。"})
    void completedOrReplacedQuestionDoesNotCarryMeasurementsForward(String text) {
        var result = followUp(text);
        assertTrue(result.needsReview());
        assertNull(result.measurement());
        assertTrue(result.missing().contains("当前诉求"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"先日取り付けたときの写真を添付します。", "返品用に先日取り付けたときの写真を添付します。",
            "取付時の画像を送ります。", "以前の取り付けの件です。", "取り付けたときの天板は40mmです。",
            "先日取り付けたときの写真は届きましたか？", "もう一度ご確認ください。",
            "取り付けの質問ではありません。", "取り付けの相談時の写真を添付します。",
            "取り付けについて質問したいわけではありません。", "設置方法を教えてもらった時の写真を送ります。",
            "取り付けられますかと聞いたときの画像です。"})
    void backgroundInformationCannotReopenAClosedTopic(String extra) {
        var first = new CaseFeed.Mail("a", "a", 1, "トレー取付。天板は40 mmです。", "a", order);
        var stop = new CaseFeed.Mail("b", "b", 1, "返品を希望します。", "a", order.plusMinutes(1));
        var photo = new CaseFeed.Mail("c", "c", 1, extra, "a", order.plusMinutes(2));
        var result = CaseIntake.extract(List.of(photo, first, stop), true, true);
        assertEquals(CaseIntake.extract(List.of(first, stop), true, true), result);
        assertFalse(result.missing().contains("厚度"));
        var question = new CaseFeed.Mail("d", "d", 1, "返品したいわけではありません。取り付けの質問です。",
                "a", order.plusMinutes(3));
        var resumed = CaseIntake.extract(List.of(photo, first, question, stop), true, true);
        assertEquals("安装适配", resumed.intent());
        assertNull(resumed.measurement());
        assertTrue(resumed.missing().contains("厚度"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"取り付けについての質問です。", "設置方法を教えてください。", "取り付けの件に戻ります。",
            "この机にも取り付けられますか？", "取り付けについて相談したいです。", "設置方法を教えていただけますか？"})
    void aNewInstallationQuestionDoesNotInheritAnEarlierMeasurement(String text) {
        var first = new CaseFeed.Mail("a", "a", 1, "トレー取付。天板は40 mmです。", "a", order);
        var stop = new CaseFeed.Mail("b", "b", 1, "返品を希望します。", "a", order.plusMinutes(1));
        var extra = new CaseFeed.Mail("c", "c", 1, "先日取り付けたときの写真です。天板は32mmです。", "a", order.plusMinutes(2));
        var resume = new CaseFeed.Mail("d", "d", 1, text, "a", order.plusMinutes(3));
        var result = CaseIntake.extract(List.of(first, stop, extra, resume), true, true);
        assertEquals("安装适配", result.intent());
        assertNull(result.measurement());
        assertTrue(result.missing().contains("厚度及单位"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"先ほどの40mmは画像の数値です。自分の天板はこれから測ります。",
            "45mmは画像の数値で、天板はまだ測っていません。", "45mmは画像の数値です。天板はまだ測っていません。",
            "3.5cmは説明書の記載で,机の厚さは不明です。", "50mmは写真の値で天板はこれから測ります。",
            "45mmは画像の数値ですが天板の厚みは未測定です。", "4.5cmはカタログの数字であり、手元の板は後で測ります。",
            "その数字は写真の寸法です。", "先程の4cmは商品画像に書いてある値です。",
            "自宅の机の厚みは後で測ります。", "実際の天板はこれから測定します。"})
    void anImageValueOrPendingMeasurementIsNotAMeasuredBoard(String question) {
        var result = followUp(question);
        assertEquals("安装适配", result.intent());
        assertNull(result.measurement());
        assertTrue(result.needsReview());
    }

    @Test
    void imageComparisonsAndAnActualCorrectionRemainUsable() {
        assertEquals("40 mm", followUp("45mmは画像の数値で、もう一度ご確認ください。").measurement());
        assertEquals("32 mm", followUp("45mmは画像の数値で、天板はまだ測っていません。実測は32mmです。").measurement());
        assertEquals("32 mm", followUp("45mmは画像の数値で、訂正します。実測は32mmです。").measurement());
        for (var text : List.of("画像は35mmまでです。", "画像には40mmと書いてあります。",
                "写真には35mmと書いてあります。", "もう一度ご確認ください。")) {
            assertEquals("40 mm", followUp(text).measurement(), text);
        }
        assertEquals("32 mm", followUp("先ほどの40mmは画像の数値です。実測は32mmです。").measurement());
        assertEquals("32 mm", followUp("訂正します。実測値は3.2cmです。").measurement());
    }

    @ParameterizedTest
    @ValueSource(strings = {"取り付けできました。返品を希望します。", "取り付けできました。返品したいです。",
            "返品をお願いします。", "返金を希望しています。", "返品か取り付けか迷っています。",
            "返品はしません。交換を希望します。", "取り付けができました。"})
    void aSupersedingOrAmbiguousRequestNeedsConfirmation(String text) {
        var result = followUp(text);
        assertNotEquals("安装适配", result.intent());
        assertTrue(result.needsReview());
        assertNull(result.measurement());
        assertFalse(result.missing().contains("标签"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"返品したいわけではありません。取り付けの質問です。",
            "返品を希望していません。取付について教えてください。", "返品ではなく、取り付けの件です。",
            "返品したいわけではありませんが、取り付けの質問です。", "返品するつもりはありません。取り付けに困っています。",
            "取り付けはまだできません。", "普通に取り付けできますか？"})
    void negatedRequestsOrInstallationFollowUpsRetainTheQuestion(String text) {
        var result = followUp(text);
        assertEquals("安装适配", result.intent());
        assertEquals("40 mm", result.measurement());
        assertFalse(result.needsReview());
    }

    @Test
    void aRuleMustCarryASubstantiveBasisEvenWhenVersionAndApplicationMatch() {
        var valid = new Rule("JP", "v3", Event.APPLICATION, boundary, null, "申请手册第三版");
        assertEquals(valid, Policy.select("JP", List.of(valid), order, application));
        for (var basis : new String[]{" ", "　", "\u00a0", "", null}) {
            var missing = new Rule("JP", "v3", Event.APPLICATION, boundary, null, basis);
            assertNull(Policy.select("JP", List.of(missing), order, application));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"先ほどの数字は誤記です。天板の厚さは未計測です。", "天板の厚さはまだ測定していません。",
            "その数値は隣の机のものです。対象の机はまだ測っていません。", "その数値は別のデスクのものです。",
            "先ほどの数値は誤記でした。", "机の厚みは計測していないです。"})
    void noReliableMeasurementAfterMistakeOrWrongObject(String text) {
        var first = new CaseFeed.Mail("1", "m", 1, "トレー取付。天板は3.4cmです。", "a", order);
        var next = new CaseFeed.Mail("2", "n", 1, text, "a", order.plusMinutes(1));
        var corrected = new CaseFeed.Mail("3", "p", 1, "訂正します。天板は32mmです。", "a", order.plusMinutes(2));
        var intake = CaseIntake.extract(List.of(next, first), true, true);
        assertNull(intake.measurement());
        assertTrue(intake.needsReview());
        assertEquals("32 mm", CaseIntake.extract(List.of(corrected, next, first), true, true).measurement());
    }

    @Test
    void anExplicitReplacementAfterAMistakeCanStandOnItsOwn() {
        var first = new CaseFeed.Mail("1", "m", 1, "トレー取付。天板は40mmです。", "a", order);
        for (var answer : List.of("先ほどの数字は誤記です。天板は32mmです。", "天板の正しい厚さは32mmです。",
                "訂正します。正しくは3.2cmです。")) {
            var next = new CaseFeed.Mail("2", "n", 1, answer, "a", order.plusMinutes(1));
            assertEquals("32 mm", CaseIntake.extract(List.of(first, next), true, true).measurement(), answer);
        }
    }

    @Test
    void installationFollowUpAndChangeOfTopicAreDifferent() {
        var first = new CaseFeed.Mail("a", "m", 1, "トレーの取り付けに困っています。天板は40mmです。", "a", order);
        var follow = new CaseFeed.Mail("b", "n", 1, "取り付けの件はまだ解決していません。", "a", order.plusMinutes(2));
        var changed = new CaseFeed.Mail("c", "p", 1, "取り付けの件は解決しました。今は返品の申請方法だけを知りたいです。",
                "a", order.plusMinutes(3));
        assertEquals("安装适配", CaseIntake.extract(List.of(first, follow), true, false).intent());
        var manual = CaseIntake.extract(List.of(changed, first, follow), true, false);
        assertNotEquals("安装适配", manual.intent());
        assertFalse(manual.missing().contains("标签"));
        assertTrue(manual.needsReview());
    }

    @Test
    void policyUsesItsOwnEventAndMarket() {
        for (Event event : Event.values()) {
            var rules = List.of(new Rule("JP", "旧", event, order, boundary, "原规则"),
                    new Rule("JP", "新", event, boundary, null, "修订"),
                    new Rule("US", "其他市场", event, order, null, "不适用"));
            var hit = Policy.select("JP", rules, order, application);
            if (event == Event.UNKNOWN) assertNull(hit);
            else assertEquals(event == Event.ORDER ? "旧" : "新", hit.version());
            assertNull(Policy.select("JP", rules, null, null));
        }
    }

    @Test
    void effectiveRuleRequiresItsOwnVersion() {
        var valid = new Rule("JP", "v1", Event.ORDER, order, boundary, "原规则");
        var unnamed = new Rule("JP", "", Event.ORDER, order, boundary, "未标版本");
        assertEquals(valid, Policy.select("JP", List.of(valid), order, application));
        assertNull(Policy.select("JP", List.of(valid, unnamed), order, application));
        var outside = new Rule("JP", "", Event.ORDER, boundary, null, "后续修订");
        assertEquals(valid, Policy.select("JP", List.of(valid, outside), order, application));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "  ", "　\t", "\u00a0"})
    void anUnversionedPolicyCannotBeVerified(String version) {
        for (var event : List.of(Event.ORDER, Event.APPLICATION)) {
            var unversioned = new Rule("JP", version, event, order, null, "原规则");
            assertNull(Policy.select("JP", List.of(unversioned), order, application));
        }
    }

    @Test
    void noFallbackAcrossGapOverlapOrZoneBoundary() {
        var next = new Rule("JP", "新", Event.ORDER, boundary, null, "修订");
        assertNull(Policy.select("JP", List.of(next), order, application));
        assertNull(Policy.select("JP", List.of(next, next), application, order));
        assertEquals(next, Policy.select("JP", List.of(next), boundary
                .withOffsetSameInstant(java.time.ZoneOffset.UTC), order));
        assertNull(Policy.select("JP", List.of(next), boundary.minusNanos(1), order));
    }

    @Test
    void twoOrdersDoNotImplyTwoBuyers() {
        var counts = CaseRules.count(List.of(new Scope("shop", "a", "same", "B", 3),
                new Scope("shop", "b", "same", null, 1),
                new Scope("shop", null, null, null, 1)));
        assertEquals(new CaseRules.Counts(5, 2, 1, 1, 1, 1, 1), counts);
    }

    @Test
    void separateTicketsForOneOrderAndDifferentSources() {
        var counts = CaseRules.count(List.of(new Scope("shop", "a", "x", "B", 3),
                new Scope("shop", "a", "x", null, 1), new Scope("other", "a", "x", "B", 1)));
        assertEquals(new CaseRules.Counts(5, 2, 2, 0, 0, 2, 0), counts);
    }

    @Test
    void blankKeysAreUnknownEvenWithoutAnAdapter() {
        var counts = CaseRules.count(List.of(new Scope("shop", "001", " ", "B", 3),
                new Scope("shop", "1", "　", " ", 1), new Scope("shop", " ", "", null, 1)));
        assertEquals(new CaseRules.Counts(5, 2, 1, 1, 1, 0, 3), counts);
    }

    @Test
    void onlyCurrentBoardMeasurementsCount() {
        var first = new CaseFeed.Mail("d", "m", 1, "トレー取付。天板は40 mmです。画像は45 mmまで。", "l", order);
        var revision = new CaseFeed.Mail("d2", "m", 2, "天板の厚さは3 cmです。画像は45 mmまで。", "l", order);
        var image = new CaseFeed.Mail("d3", "follow", 1, "画像は45 mmまでです。", "l", order);
        assertEquals("40 mm", CaseIntake.extract(List.of(first, image), true, true).measurement());
        assertEquals("30 mm", CaseIntake.extract(List.of(revision, first, image), true, true).measurement());
        assertNull(CaseIntake.extract(List.of(image), true, true).measurement());
        assertNull(CaseIntake.extract(List.of(first), false, true).measurement());
    }

    @Test
    void distinguishNegatedThicknessFromTheActualMeasurement() {
        for (var correction : List.of("天板は40mmではありません。実測は30mmです。",
                "天板の厚さは４０ｍｍではなく、実測値は３ｃｍです。", "天板は40 mmじゃなくて、天板は30 mmです。")) {
            var mail = new CaseFeed.Mail("d", "m", 1, "トレー取付。" + correction, "l", order);
            assertEquals("30 mm", CaseIntake.extract(List.of(mail), true, true).measurement(), correction);
        }
        for (var unclear : List.of("天板は40mmではありません。", "天板は40mmじゃないです。",
                "天板は40mmではなく、たぶん30mmです。", "天板は40mmか30mmです。", "天板は40mmですか？")) {
            var mail = new CaseFeed.Mail("d", "m", 1, "トレー取付。" + unclear, "l", order);
            assertNull(CaseIntake.extract(List.of(mail), true, true).measurement(), unclear);
        }
    }

    @Test
    void onlyAnExplicitDenialResolvesConflictingMessages() {
        var first = new CaseFeed.Mail("d1", "m", 1, "トレー取付。天板は40mmです。", "l", order);
        var correction = new CaseFeed.Mail("d2", "n", 1,
                "天板は40mmではありません。実測は30mmです。", "l", order.plusDays(1));
        var other = new CaseFeed.Mail("d3", "p", 1, "天板は32mmです。", "l", order.plusDays(2));
        var corrected = CaseIntake.extract(List.of(first, correction), true, true);
        assertEquals("30 mm", corrected.measurement());
        assertFalse(corrected.needsReview());
        assertTrue(CaseIntake.extract(List.of(first, other), true, true).needsReview());
        assertTrue(CaseIntake.extract(List.of(first, correction, other), true, true).needsReview());
    }

    @Test
    void laterCorrectionsCannotLeaveAContradictedValueActive() {
        var first = new CaseFeed.Mail("d1", "m", 1, "トレー取付。天板は40mmです。", "l", order);
        var follow = new CaseFeed.Mail("d2", "n", 1,
                "前の40mmというのは間違いでした。実測は30mmです。", "l", order.plusDays(1));
        var unclear = new CaseFeed.Mail("d3", "m", 2,
                "トレー取付。天板は40mm、というのは誤りです。実測したところ30mmでした。", "l", order);
        var control = new CaseFeed.Mail("d4", "m", 3, "トレー取付。うちの天板は40mmです。", "l", order);
        assertAll(
                () -> assertTrue(CaseIntake.extract(List.of(first, follow), true, true).needsReview()),
                () -> assertTrue(CaseIntake.extract(List.of(unclear), true, true).needsReview()),
                () -> assertEquals("40 mm", CaseIntake.extract(List.of(control), true, true).measurement()));
    }

    @Test
    void aDenialDoesNotSuppressLaterContradictoryMeasurements() {
        var correction = new CaseFeed.Mail("d1", "a", 1, "天板は40mmではなく、32mmです。", "l", order);
        var later = new CaseFeed.Mail("d2", "b", 1, "天板は40mmです。", "l", order.plusMinutes(5));
        var same = new CaseFeed.Mail("d3", "c", 1, "天板は3.2cmです。", "l", order.plusMinutes(5));
        assertEquals("32 mm", CaseIntake.extract(List.of(correction, same), true, true).measurement());
        var result = CaseIntake.extract(List.of(later, correction), true, true);
        assertNull(result.measurement());
        assertTrue(result.needsReview());
        var simultaneous = new CaseFeed.Mail("d4", "d", 1, later.excerpt(), "l", order);
        assertTrue(CaseIntake.extract(List.of(correction, simultaneous), true, true).needsReview());
    }

    @ParameterizedTest
    @ValueSource(strings = {"先ほどお伝えした天板の厚さは間違いです。正しい厚さはまだ分かりません。",
            "訂正します。天板は35mmです。今お伝えした厚さも間違いです。正しい厚さはまだ分かりません。",
            "私の机の厚さは40mmです。\n追記：先ほどお伝えした天板の厚さは間違いです。正しい厚さはまだ分かりません。",
            "訂正します。まだ測っていません。", "訂正します。画像は35mmですが、実寸は未確認です。"})
    void aWithdrawalWithoutAConfirmedValueBlocksTheOldDraft(String excerpt) {
        var first = new CaseFeed.Mail("d1", "a", 1, "トレー取付。天板は40mmです。", "l", order);
        var later = new CaseFeed.Mail("d2", "b", 1, excerpt, "l", order.plusMinutes(5));
        var result = CaseIntake.extract(List.of(first, later), true, true);
        assertNull(result.measurement());
        assertTrue(result.needsReview());
    }

    @Test
    void aSpecificDenialOnlyRemovesThatMeasurement() {
        var first = new CaseFeed.Mail("d1", "a", 1, "天板は40mmです。", "l", order);
        var second = new CaseFeed.Mail("d2", "b", 1, "天板は3.2cmです。", "l", order.plusMinutes(2));
        var denial = new CaseFeed.Mail("d3", "c", 1, "天板は40mmではありません。", "l", order.plusMinutes(5));
        assertTrue(CaseIntake.extract(List.of(first, second), true, true).needsReview());
        assertEquals("32 mm", CaseIntake.extract(List.of(denial, second, first), true, true).measurement());
        for (var text : List.of("先ほどの40mmを撤回します。", "40mmは誤りです。", "天板は4cmではありません。",
                "訂正します。天板は40mmではありません。", "先ほどの40mmは画像の数値です。")) {
            var withdrawn = new CaseFeed.Mail("d3", "c", 1, text, "l", order.plusMinutes(5));
            assertEquals("32 mm", CaseIntake.extract(List.of(first, second, withdrawn), true, true).measurement(), text);
        }
        for (var text : List.of("もう一度ご確認ください。", "天板に取り付けられるか分かりません。")) {
            var follow = new CaseFeed.Mail("d4", "d", 1, text, "l", order.plusMinutes(6));
            assertEquals("40 mm", CaseIntake.extract(List.of(first, follow), true, true).measurement(), text);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"先ほどお伝えした天板の厚さは正しくありません。正しい厚さはまだ分かりません。",
            "先ほどの回答は誤りです。天板の厚さは不明です。", "先ほどの数字を撤回します。まだ天板の厚さは測っていません。",
            "天板の厚みは未測定です。", "天板は40です。", "机の厚さは３．２です。", "天板の厚さ：42",
            "天板は40ですが、取り付けられますか？", "天板の厚さはまだ測れていません。"})
    void aLostOrIncompleteMeasurementCannotReuseTheOldNumber(String followUp) {
        var first = new CaseFeed.Mail("d1", "m", 1, "トレー取付。天板は30mmです。", "l", order);
        var later = new CaseFeed.Mail("d2", "n", 1, followUp, "l", order.plusMinutes(1));
        var result = CaseIntake.extract(List.of(first, later), true, true);
        assertNull(result.measurement());
        assertFalse(result.missing().isBlank());
    }

    @Test
    void aNewMeasurementCanResolveAnEarlierWithdrawal() {
        var first = new CaseFeed.Mail("d1", "a", 1, "天板は40mmです。", "l", order);
        var withdrawn = new CaseFeed.Mail("d2", "b", 1, "天板の厚さは間違いです。", "l", order.plusMinutes(5));
        var fresh = new CaseFeed.Mail("d3", "c", 1, "天板は32mmです。", "l", order.plusMinutes(10));
        var result = CaseIntake.extract(List.of(first, withdrawn, fresh), true, true);
        assertEquals("32 mm", result.measurement());
        assertFalse(result.needsReview());
        var denied = new CaseFeed.Mail("d4", "d", 1, "天板は40mmではありません。", "l", order.plusMinutes(5));
        var corrected = new CaseFeed.Mail("d5", "e", 1, "天板は40mmではなく、32mmです。", "l", order.plusMinutes(10));
        assertEquals("32 mm", CaseIntake.extract(List.of(first, denied, corrected), true, true).measurement());
    }

    @Test
    void aLineBreakDoesNotEndTheAssertion() {
        var denied = new CaseFeed.Mail("d", "a", 1, "天板は35mm\nではありません。", "l", order);
        var result = CaseIntake.extract(List.of(denied), true, true);
        assertNull(result.measurement());
        assertTrue(result.needsReview());
    }

    @ParameterizedTest
    @ValueSource(strings = {"訂正します。天板は40ミリです。",
            "訂正します。画像は35mmですが、私の机の厚さは40mmです。"})
    void anExplicitCorrectionSupersedesThePreviousValue(String excerpt) {
        var first = new CaseFeed.Mail("d1", "a", 1, "トレー取付。天板は35mmです。", "l", order);
        var later = new CaseFeed.Mail("d2", "b", 1, excerpt, "l", order.plusMinutes(5));
        var result = CaseIntake.extract(List.of(later, first), true, true);
        assertEquals("40 mm", result.measurement());
        assertFalse(result.needsReview());
    }

    @Test
    void anotherPartsMeasurementDoesNotResolveTheBoardThickness() {
        var legs = new CaseFeed.Mail("d", "m", 1,
                "トレー取付。天板の厚さは不明です。脚の幅を測りました。実測は40mmです。", "l", order);
        var result = CaseIntake.extract(List.of(legs), true, true);
        assertNull(result.measurement());
        assertTrue(result.needsReview());
        assertEquals("转人工核对桌板厚度及单位", result.missing());
    }

    @Test
    void publicRewriteCannotAppendPrivateAdviceOrPromises() {
        String core = "天板の厚さをご確認ください。";
        assertTrue(CaseRules.publishable("お問い合わせありがとうございます。" + core, core));
        for (String addition : List.of("内部建议", "明日返金します", "12月25日", "att2", "旧图 45 mm")) {
            assertFalse(CaseRules.publishable(core + addition, core));
        }
    }

    @Test
    void indirectReadingCannotSwallowUnpunctuatedConflictOrWithdrawal() {
        for (var text : List.of("45mmは画像の数値ですが天板は30mmです。",
                "45mmは画像の数値ですが先ほどの40mmは間違いです。",
                "45mmは画像の数値ですが別の机の厚さを確認したいです。",
                "45mmは画像の数値、天板は30mmです。",
                "天板はまだ測っていませんが、45mmは画像の数値です。",
                "天板の厚さは分かりませんが、45mmは画像の数値です。",
                "まだ測っていませんが、45mmは画像の数値です。",
                "天板は30mmで45mmは画像の数値です。",
                "天板は30mm、45mmは画像の数値です。",
                "先ほどの40mmは間違いで45mmは画像の数値です。",
                "先ほどの40mmは間違いましたが、45mmは画像の数値です。",
                "45mmは画像の数値、机は30mmです、画像と同じです。")) {
            var result = followUp(text);
            assertNull(result.measurement(), text);
            assertTrue(result.needsReview(), text);
        }
        var control = followUp("45mmは画像の数値です。");
        assertEquals("40 mm", control.measurement());
        assertFalse(control.needsReview());
    }

    @Test
    void subjectlessNotYetMeasuredStatementClearsPriorThickness() {
        for (var text : List.of("すみません、まだ測っていません。", "実はまだ測っていません。",
                "45mmは画像の数値です。まだ測っていません。", "実物、まだ測っていません。",
                "45mmは画像の数値ですがまだ測っていません。")) {
            var result = followUp(text);
            assertNull(result.measurement(), text);
            assertTrue(result.needsReview(), text);
            assertEquals("转人工核对桌板厚度及单位", result.missing(), text);
        }
        for (var controlText : List.of("まだ届いていません。", "まだ試していません。",
                "脚の幅はまだ測っていません。", "脚の幅は、まだ測っていません。", "横幅は、まだ測っていません。")) {
            var control = followUp(controlText);
            assertEquals("40 mm", control.measurement(), controlText);
            assertFalse(control.needsReview(), controlText);
        }
    }

    @Test
    void commonJapaneseCancellationPhrasesPauseInstallationAdvice() {
        for (var text : List.of("やっぱり取り付けはやめました。", "設置は中止します。", "取り付けは諦めました。",
                "取り付けは諦めます。", "取り付けはあきらめます。", "取り付けはやっぱりやめました。",
                "設置はやはり中止します。", "取り付けはやめましたが、領収書をください。",
                "取り付けは結構ですが、領収書をください。", "もう取り付けません。",
                "取り付けは結構です。", "設置はもういいです。", "取り付けはしません。領収書をください。")) {
            var result = followUp(text);
            assertNotEquals("安装适配", result.intent(), text);
            assertTrue(result.needsReview(), text);
            assertNull(result.measurement(), text);
        }
        for (var controlText : List.of("取り付けたいです。", "取り付けはできますか？",
                "まだ取り付けはしませんが、確認したいです。",
                "取り付けはやめるつもりはありません。", "取り付けはやめましょうか？")) {
            var control = followUp(controlText);
            assertEquals("安装适配", control.intent(), controlText);
            assertEquals("40 mm", control.measurement(), controlText);
            assertFalse(control.needsReview(), controlText);
        }
    }
}
