package com.finguard.document.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.util.ArrayList;
import java.util.List;

/** Offsets and limits count Unicode code points in normalized text, never UTF-16 halves. */
@Component
public class ContextChunker {
    private final int size;
    private final int overlap;
    public record Span(int start, int end, String content) {}

    public ContextChunker(@Value("${document.chunking.size:800}") int size,
                          @Value("${document.chunking.overlap:120}") int overlap) {
        if (size < 64 || size > 4000 || overlap < 0 || overlap > size / 2) {
            throw new IllegalArgumentException("Chunk size must be 64..4000 and overlap 0..size/2");
        }
        this.size = size;
        this.overlap = overlap;
    }

    public String version() { return "boundary-v2-cp-" + size + "-o" + overlap; }

    public static String normalize(String text) {
        if (text == null) return "";
        return text.replace("\r\n", "\n").replace('\r', '\n')
                .replaceAll("[\\p{Zs}\\t\\x0B\\f]+", " ")
                .replaceAll(" *\\n *", "\n").replaceAll("\\n{3,}", "\n\n").strip();
    }

    public List<Span> split(String text) {
        int[] points = normalize(text).codePoints().toArray();
        List<Span> result = new ArrayList<>();
        int start = 0;
        int previousEnd = 0;
        while (start < points.length) {
            int hardEnd = Math.min(start + size, points.length);
            int end = hardEnd;
            if (hardEnd < points.length) {
                int lower = Math.max(start + size / 2, previousEnd + 1);
                // Prefer paragraph, line, sentence, then word boundaries in the latter half.
                for (int kind = 0; kind < 4; kind++) {
                    int candidate = lastBoundary(points, lower, hardEnd, kind);
                    if (candidate >= 0) { end = candidate; break; }
                }
            }
            result.add(new Span(start, end, new String(points, start, end - start)));
            if (end == points.length) break; // Never emit an overlap-only tail.
            int next = Math.max(start + 1, end - overlap);
            // Align the repeated suffix to a word boundary when one fits within the overlap budget.
            if (overlap > 0 && next > 0 && !Character.isWhitespace(points[next - 1])) {
                for (int i = next; i < end - 1; i++) {
                    if (Character.isWhitespace(points[i])) { next = i + 1; break; }
                }
            }
            previousEnd = end;
            start = next;
        }
        return List.copyOf(result);
    }

    private int lastBoundary(int[] text, int lower, int upper, int kind) {
        for (int i = upper; i >= lower; i--) {
            int prev = text[i - 1];
            boolean match = switch (kind) {
                case 0 -> i >= 2 && prev == '\n' && text[i - 2] == '\n';
                case 1 -> prev == '\n';
                case 2 -> ".!?。！？".indexOf(prev) >= 0 && (i == text.length || Character.isWhitespace(text[i]));
                default -> Character.isWhitespace(prev);
            };
            if (match) return i;
        }
        return -1;
    }
}
