package com.finguard.document.service;


import com.finguard.document.domain.Document;
import com.finguard.document.domain.DocumentChunk;
import com.finguard.document.dto.response.DocumentChunkSearchResponse;
import com.finguard.document.repository.DocumentChunkRepository;
import com.finguard.global.exception.BadRequestException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class DocumentChunkService {

    private final ContextChunker chunker;
    private final DocumentChunkRepository documentChunkRepository;

    public List<DocumentChunk> prepareChunks(Document document, String text) {
        List<DocumentChunk> chunks = splitText(document, text);
        if (chunks.size() > 2000) throw new IllegalArgumentException("CHUNK_LIMIT_EXCEEDED");
        return chunks;
    }

    @Transactional
    public int createChunks(List<DocumentChunk> chunks) {
        documentChunkRepository.saveAll(chunks);
        return chunks.size();
    }

    private List<DocumentChunk> splitText(Document document, String text) {
        List<DocumentChunk> chunks = new ArrayList<>();

        int chunkIndex = 0;
        for (ContextChunker.Span span : chunker.split(text)) {
            chunks.add(DocumentChunk.builder().document(document)
                    .chunkIndex(chunkIndex++).content(span.content()).build());
        }
        return chunks;
    }

    public String chunkingVersion() { return chunker.version(); }

    public List<DocumentChunkSearchResponse> searchChunks(String keyword) {
        if(keyword == null || keyword.isBlank()){
            throw new BadRequestException("검색 키워드를 입력해주세요.");
        }

        return documentChunkRepository.searchByKeyword(keyword.trim())
                .stream()
                .map(DocumentChunkSearchResponse::from)
                .toList();
    }


}
