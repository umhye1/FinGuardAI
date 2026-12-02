package com.finguard.document.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Synthetic boundary stress/lexical retrieval experiment, NOT embedding or LLM quality. */
public class ChunkingBenchmark {
    record Example(String text, String answer, List<String> terms) {}
    public static void main(String[] args) throws Exception {
        List<Example> fixtures = new ArrayList<>();
        String background = "일반적인 예방 안내를 읽고 문서의 출처와 작성일을 확인합니다.\n\n";
        for (int offset=0; offset<=925; offset+=37) {
            for (String answer : List.of(
                    "지급정지 신청은 해당 은행에 문의합니다. 단, 모든 거래에 동일한 절차가 적용되는 것은 아닙니다.",
                    "소액결제 내역을 먼저 확인합니다. 이때 거래 시각과 서비스명을 확인하고 관련 자료를 보관합니다. 단, 이 안내만으로 환급이 보장되지는 않습니다.",
                    "악성앱 설치가 의심되면 추가 입력을 중단합니다. " + "안내의 적용 조건과 예외를 확인합니다. ".repeat(12) + "단, 정상 앱까지 무조건 삭제하라는 뜻은 아닙니다.")) {
                String prefix = background.repeat(40).substring(0, offset);
                fixtures.add(new Example(prefix + answer + "\n\n" + background.repeat(35), answer,
                        answer.startsWith("지급") ? List.of("지급정지", "은행", "거래") :
                        answer.startsWith("소액") ? List.of("소액결제", "내역", "환급") : List.of("악성앱", "설치", "삭제")));
            }
        }
        List<Map<String,Object>> results = new ArrayList<>();
        for (int[] setting : new int[][]{{800,0,-1},{400,0,0},{400,60,0},{800,0,0},{800,120,0}}) {
            int contained=0, retrieved=0, chunks=0, chars=0, normalizedChars=0;
            for (Example fixture : fixtures) {
                String normalized;
                List<String> texts;
                if (setting[2] == -1) {
                    normalized=fixture.text().replaceAll("\\s+", " ").trim();
                    texts=new ArrayList<>();
                    for (int i=0; i<normalized.length(); i+=800) texts.add(normalized.substring(i, Math.min(i+800, normalized.length())));
                } else {
                    normalized=ContextChunker.normalize(fixture.text());
                    texts=new ContextChunker(setting[0],setting[1]).split(fixture.text()).stream().map(ContextChunker.Span::content).toList();
                }
                String answer=fixture.answer();
                if (texts.stream().anyMatch(t -> t.contains(answer))) contained++;
                // Identical, deterministic substring-ranking baseline for each configuration.
                var ranked=texts.stream().sorted(Comparator.comparingInt((String t) ->
                        (int)fixture.terms().stream().filter(t::contains).count()).reversed()).limit(3).toList();
                if (ranked.stream().anyMatch(t -> t.contains(answer))) retrieved++;
                chunks+=texts.size(); chars+=texts.stream().mapToInt(t -> t.codePointCount(0,t.length())).sum();
                normalizedChars+=normalized.codePointCount(0,normalized.length());
            }
            Map<String,Object> row=new LinkedHashMap<>();
            row.put("strategy",setting[2] == -1 ? "legacy-fixed-utf16" : "boundary-v2-codepoints");
            row.put("size",setting[0]); row.put("overlap",setting[1]); row.put("cases",fixtures.size());
            row.put("completeEvidenceContained",contained); row.put("lexicalTop3CompleteEvidence",retrieved);
            row.put("chunks",chunks); row.put("inputCodePoints",chars); row.put("normalizedCodePoints",normalizedChars);
            row.put("overlapCodePoints",chars-normalizedChars); results.add(row);
        }
        var mapper=new ObjectMapper();
        Map<String,Object> report=new LinkedHashMap<>();
        report.put("synthetic",true); report.put("externalProviderCalls",0);
        report.put("fixtureSha256",HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(mapper.writeValueAsBytes(fixtures))));
        report.put("limitation","Synthetic boundary stress and substring top-3; no pgvector/model quality or timing claim");
        report.put("results",results);
        Path output=Path.of(args.length == 0 ? "build/reports/chunking/comparison.json" : args[0]);
        Files.createDirectories(output.toAbsolutePath().getParent());
        mapper.writerWithDefaultPrettyPrinter().writeValue(output.toFile(),report);
        System.out.println(mapper.writeValueAsString(report));
    }
}
