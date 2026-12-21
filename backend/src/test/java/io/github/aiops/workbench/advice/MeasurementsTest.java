package io.github.aiops.workbench.advice;

import java.math.BigDecimal;
import java.util.List;

import io.github.aiops.workbench.facts.FactReviews.Part;
import org.junit.jupiter.api.Test;

import static io.github.aiops.workbench.advice.AnswerPreview.Conclusion.ASK;
import static io.github.aiops.workbench.advice.AnswerPreview.Conclusion.FIT;
import static io.github.aiops.workbench.advice.AnswerPreview.Conclusion.OUTSIDE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class MeasurementsTest {
    @Test
    void keepsSignificantDigitsAndUnitsInEachLanguage() {
        for (var question : List.of("35 mm", "35.0MM", "3.5 cm", "天板の厚みは３．５ｃｍです。使えますか？",
                "桌板厚 3.5 厘米，能用吗？", "35 毫米", "天板の厚さは35ミリです")) {
            assertEquals("35", Measurements.read(question, false).display(), question);
        }
        assertEquals("40", Measurements.read("My desk is 4 cm thick. Will this clamp fit?", false).display());
        assertEquals("35.00001", Measurements.read("3.500001 cm", false).display());
        assertEquals("unit", Measurements.read("35", false).missing());
        assertEquals("value", Measurements.read("", false).missing());
    }

    @Test
    void asksRatherThanChoosingAnInterpretation() {
        for (var question : List.of("3 cm or 4 cm", "35", "35.1", "35 mm or cm", "1.5 inches", "桌板厚 35 mm / inch",
                "width 30 mm", "桌边宽 30 mm", "厚度未知，桌沿深 30 mm", "天板の幅は35mm", "约35 mm", "不是 35 mm",
                "My desk is not 35 mm thick.", "35 mm 未満", "35 mm²", "0 mm", "-35 mm", "−35 mm",
                "My desk is 35 mm thick or thinner.", "厚度 35 mm 左右", "厚度小于 35 mm",
                "负35毫米", "35,1 mm", "厚度 4.5.3 cm", "厚度 - 35 mm", "厚度 3e1 mm", "3/4 cm", ".35 cm")) {
            assertNull(Measurements.read(question, false).value(), question);
        }
    }

    @Test
    void onlySuggestsTwoDistinctExplicitCandidateThicknesses() {
        for (var text : List.of("My desktop may be 3 cm or 40 mm thick. Will this work?",
                "桌板厚 30 毫米或者 4 厘米", "天板の厚みは３ｃｍか４ｃｍですか？")) {
            assertNull(Measurements.read(text, false).value());
            assertEquals(List.of("30", "40"),
                    Measurements.alternatives(text).stream().map(Measurements.Input::display).toList());
        }
        for (var text : List.of("3 cm or 30 mm", "3 or 4 cm", "3 cm or 4 cm or 5 cm",
                "3 cm or 4 cm wide", "not 3 cm or 4 cm", "3 cm or 4 cm/inch", "-3 cm or 4 cm", ".3 cm or 4 cm")) {
            assertEquals(List.of(), Measurements.alternatives(text), text);
        }
    }

    @Test
    void boxCountsNeverUseTheNumberOfIndividualItems() {
        for (var question : List.of("两盒", "2 盒", "two boxes", "2 boxes", "2箱", "买两盒一共多少枚？",
                "2箱で合計何枚ですか？", "I bought two boxes. How many pieces?")) {
            assertEquals("2", Measurements.read(question, true).display(), question);
        }
        for (var question : List.of("2", "2 枚", "2 items", "十二盒", "twenty two boxes", "0 盒", "-2 盒",
                "与两盒无关", "2.5盒", "两盒或三盒", "2盒 8枚", "2 mm", "不是两盒", "负两盒")) {
            assertNull(Measurements.read(question, true).value(), question);
        }
    }

    @Test
    void respectsEachApprovedEndpointAndMissingComponents() {
        var low = new BigDecimal("15.00");
        var high = new BigDecimal("35.0");
        assertEquals(FIT, Measurements.compare(low, Part.FULL, "[15,35]"));
        assertEquals(FIT, Measurements.compare(high, Part.FULL, "[15,35]"));
        assertEquals(OUTSIDE, Measurements.compare(low, Part.FULL, "(15,35]"));
        assertEquals(OUTSIDE, Measurements.compare(high, Part.FULL, "[15,35)"));
        assertEquals(OUTSIDE, Measurements.compare(new BigDecimal("14.9"), Part.FULL, "[15,35]"));
        assertEquals(OUTSIDE, Measurements.compare(new BigDecimal("35.00001"), Part.FULL, "[15,35]"));
        assertEquals(ASK, Measurements.compare(high, Part.MAX, "35"));
        assertEquals(ASK, Measurements.compare(low, Part.MAX, "35"));
        assertEquals(OUTSIDE, Measurements.compare(new BigDecimal("35.1"), Part.MAX, "35"));
        assertEquals(ASK, Measurements.compare(high, Part.FULL, "≤35"));
        assertEquals(OUTSIDE, Measurements.compare(high, Part.FULL, "<35"));
    }
}
