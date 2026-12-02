package com.finguard.document.service;

import org.junit.jupiter.api.Test;
import java.util.Random;
import static org.assertj.core.api.Assertions.*;

class ContextChunkerTest {
    @Test void preservesParagraphsAndPrefersTheirBoundaries() {
        String paragraph = "은행에 지급정지를 요청합니다. ".repeat(30);
        String text = paragraph + "\r\n\r\n" + "예외 조건을 확인합니다. ".repeat(45);
        var splitter = new ContextChunker(800, 120);
        var spans = splitter.split(text);
        assertThat(ContextChunker.normalize(text)).contains("\n\n");
        assertThat(spans.getFirst().content()).endsWith("\n\n");
        verify(text, splitter, 800, 120);
    }
    @Test void sentenceBoundaryAndWordOverlapAreUsed() {
        String text = "가".repeat(39) + ". " + "나".repeat(28) + ". " + "다".repeat(80);
        var spans = new ContextChunker(80, 12).split(text);
        assertThat(spans.getFirst().content()).endsWith(".");
        assertThat(spans.get(1).start()).isLessThan(spans.getFirst().end());
        verify(text, new ContextChunker(80, 12), 80, 12);
    }
    @Test void shortExactAndEmptyInputsNeverCreateOverlapOnlyTail() {
        var splitter = new ContextChunker(800, 120);
        assertThat(splitter.split(null)).isEmpty();
        assertThat(splitter.split(" \n\t\u00a0 ")).isEmpty();
        assertThat(splitter.split("짧은 문서")).hasSize(1);
        assertThat(splitter.split("가".repeat(800))).hasSize(1);
        assertThat(splitter.split("가".repeat(801))).hasSize(2);
    }
    @Test void longUnbrokenUnicodeUsesCodePointsWithoutLoss() {
        String text = "😀한글𠮷".repeat(1300);
        verify(text, new ContextChunker(400, 60), 400, 60);
        for (var span : new ContextChunker(400, 60).split(text)) {
            assertThat(Character.isLowSurrogate(span.content().charAt(0))).isFalse();
            assertThat(Character.isHighSurrogate(span.content().charAt(span.content().length()-1))).isFalse();
        }
    }
    @Test void invalidConfigurationFailsInsteadOfLooping() {
        for (int[] pair : new int[][]{{0,0},{63,0},{4001,0},{800,-1},{800,401},{800,800}}) {
            assertThatThrownBy(() -> new ContextChunker(pair[0], pair[1])).isInstanceOf(IllegalArgumentException.class);
        }
    }
    @Test void deterministicRandomizedCoverageAndProgress() {
        Random random = new Random(47);
        String[] pieces = {"금융", "😀", " 조건입니다. ", "\n\n", "가", "\t", "! ", " 예외 "};
        for (int sample=0; sample<120; sample++) {
            StringBuilder text = new StringBuilder();
            for (int i=0; i<500; i++) text.append(pieces[random.nextInt(pieces.length)]);
            int size = sample % 2 == 0 ? 400 : 800;
            int overlap = sample % 3 == 0 ? 0 : size * 15 / 100;
            verify(text.toString(), new ContextChunker(size, overlap), size, overlap);
        }
    }
    static void verify(String input, ContextChunker splitter, int size, int overlap) {
        int[] normalized = ContextChunker.normalize(input).codePoints().toArray();
        var spans = splitter.split(input);
        assertThat(splitter.split(input)).isEqualTo(spans);
        int previousEnd = 0;
        StringBuilder reconstructed = new StringBuilder();
        for (var span : spans) {
            assertThat(span.start()).isBetween(Math.max(0, previousEnd-overlap), previousEnd);
            assertThat(span.end()).isGreaterThan(previousEnd);
            assertThat(span.end()-span.start()).isLessThanOrEqualTo(size);
            assertThat(span.content()).isEqualTo(new String(normalized, span.start(), span.end()-span.start()));
            reconstructed.append(new String(normalized, previousEnd, span.end()-previousEnd));
            previousEnd = span.end();
        }
        assertThat(previousEnd).isEqualTo(normalized.length);
        assertThat(reconstructed.toString()).isEqualTo(ContextChunker.normalize(input));
    }
}
