package com.finguard;

import com.finguard.auth.jwt.JwtTokenProvider;
import com.finguard.auth.service.TokenSessionStore;
import com.finguard.document.dto.request.DocumentCreateRequest;
import com.finguard.document.repository.*;
import com.finguard.document.service.DocumentService;
import com.finguard.job.service.*;
import com.finguard.job.repository.ProcessingJobRepository;
import com.finguard.job.domain.ProcessingJob;
import com.finguard.user.domain.*;
import com.finguard.user.repository.UserRepository;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.utility.DockerImageName;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@Testcontainers
@SpringBootTest(properties = {"spring.config.location=classpath:application-test.properties", "jobs.worker.enabled=false"})
@AutoConfigureMockMvc
class FinguardApiApplicationTests {
    @Container static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"));
    @Container static GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);
    static Path uploads;
    static { try { uploads = Files.createTempDirectory("finguard-test-uploads-"); } catch(Exception e) { throw new RuntimeException(e); } }
    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", postgres::getJdbcUrl);
        r.add("spring.datasource.username", postgres::getUsername);
        r.add("spring.datasource.password", postgres::getPassword);
        r.add("spring.data.redis.host", redis::getHost);
        r.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        r.add("file.upload-dir", uploads::toString);
    }
    @Autowired JdbcTemplate jdbc;
    @Autowired DocumentService documents;
    @Autowired DocumentRepository documentRepository;
    @Autowired DocumentChunkRepository chunks;
    @Autowired DocumentJobService jobs;
    @Autowired ProcessingJobRepository jobRepository;
    @Autowired UserRepository users;
    @Autowired TokenSessionStore sessions;
    @Autowired JwtTokenProvider tokens;
    @Autowired com.finguard.analysis.service.AnalysisService analyses;
    @Autowired com.finguard.review.service.ReviewService reviews;
    @Autowired com.finguard.chat.service.ChatAnswerWriter chatWriter;
    @Autowired com.finguard.chat.repository.ChatSessionRepository chatSessions;
    @Autowired MockMvc mvc;
    User admin;
    @BeforeEach void setup() {
        jdbc.execute("TRUNCATE users CASCADE");
        admin = users.save(User.builder().email("admin@test.dev").name("Admin").password("unused").role(UserRole.ADMIN).build());
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(admin.getEmail(), null, List.of()));
    }
    @AfterEach void cleanup() { org.springframework.security.test.context.TestSecurityContextHolder.clearContext(); }
    @AfterAll static void removeFiles() throws Exception {
        try (var paths = Files.walk(uploads)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }
    DocumentCreateRequest request() throws Exception {
        return new com.fasterxml.jackson.databind.ObjectMapper().readValue("{\"title\":\"Guide\",\"source\":\"Official\"}", DocumentCreateRequest.class);
    }
    @Autowired com.finguard.document.service.DocumentTextExtractor extractor;
    @Autowired com.finguard.document.service.ContextChunker contextChunker;

    @Test void uploadProcessReadSearchAndReprocessUseVersionedOverlappingChunks() throws Exception {
        String text = "금융 피해 대응 안내입니다. 조건을 먼저 확인하세요.\n\n".repeat(100);
        var file = new MockMultipartFile("file", "guide.txt", "text/plain", text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        org.springframework.security.test.context.TestSecurityContextHolder.clearContext();
        mvc.perform(multipart("/api/admin/documents").file(file).param("title","Guide").param("source","synthetic"))
                .andExpect(status().isUnauthorized());
        mvc.perform(multipart("/api/admin/documents").file(file).param("title","Guide").param("source","synthetic")
                .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user("regular").roles("USER")))
                .andExpect(status().isForbidden());
        var auth = org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user(admin.getEmail()).roles("ADMIN");
        String response = mvc.perform(multipart("/api/admin/documents").file(file).param("title","Guide").param("source","synthetic").with(auth))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        long id = new com.fasterxml.jackson.databind.ObjectMapper().readTree(response).path("data").path("documentId").asLong();
        var work = jobs.claim().orElseThrow();
        jobs.complete(work, extractor.extract(work.filePath()));
        var expected = contextChunker.split(text).stream().map(com.finguard.document.service.ContextChunker.Span::content).toList();
        var actual = jdbc.queryForList("SELECT content FROM document_chunks WHERE document_id=? ORDER BY chunk_index", String.class, id);
        assertThat(actual).containsExactlyElementsOf(expected);
        assertThat(actual.size()).isGreaterThan(1);
        mvc.perform(get("/api/admin/documents/"+id).with(auth)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.chunkCount").value(expected.size()))
                .andExpect(jsonPath("$.data.chunkingVersion").value(contextChunker.version()));
        mvc.perform(get("/api/admin/documents/chunks/search").param("keyword","조건").with(auth))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").isNotEmpty());
        var oldIds = jdbc.queryForList("SELECT chunk_id FROM document_chunks WHERE document_id=?", Long.class, id);
        addVector(oldIds.getFirst(), "model-a");
        mvc.perform(post("/api/admin/documents/"+id+"/processing-jobs").with(auth)).andExpect(status().isAccepted());
        var retry = jobs.claim().orElseThrow();
        jobs.complete(retry, extractor.extract(retry.filePath()));
        var newIds = jdbc.queryForList("SELECT chunk_id FROM document_chunks WHERE document_id=?", Long.class, id);
        assertThat(newIds).hasSize(expected.size()).doesNotContainAnyElementsOf(oldIds);
        assertThat(documentRepository.findById(id).orElseThrow().getChunkingVersion()).isEqualTo(contextChunker.version());
        assertThat(jdbc.queryForList("SELECT content FROM document_chunks WHERE document_id=? ORDER BY chunk_index", String.class, id))
                .containsExactlyElementsOf(expected);
        mvc.perform(get("/api/admin/documents/"+id+"/index-status").param("model","model-a").with(auth))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("NOT_INDEXED"));
    }

    @Test void migrationAndDocumentRetryAreDurableAndDoNotDuplicateChunks() throws Exception {
        var upload = documents.createDocument(new MockMultipartFile("file", "guide.txt", "text/plain", "official guide".getBytes()), request(), "127.0.0.1");
        var work = jobs.claim().orElseThrow();
        assertThatThrownBy(() -> jobs.complete(work, " ")).isInstanceOf(IllegalArgumentException.class);
        jobs.fail(work, "EMPTY_TEXT");
        assertThat(jobRepository.findById(upload.getJobId()).orElseThrow().getStatus()).isEqualTo(ProcessingJob.Status.FAILED);
        assertThat(documentRepository.findById(upload.getDocumentId()).orElseThrow().getStatus().name()).isEqualTo("FAILED");
        documents.retry(upload.getDocumentId());
        var retry = jobs.claim().orElseThrow();
        jobs.complete(retry, "official guide");
        jobs.complete(retry, "duplicate result");
        assertThat(chunks.count()).isEqualTo(1);
        assertThat(documentRepository.findById(upload.getDocumentId()).orElseThrow().getChunkCount()).isEqualTo(1);
        documents.retry(upload.getDocumentId());
        jobs.complete(jobs.claim().orElseThrow(), "replacement guide");
        assertThat(chunks.count()).isEqualTo(1);
    }
    @Test void duplicateProcessingAndDeleteWhilePendingAreRejected() throws Exception {
        var doc = documents.createDocument(new MockMultipartFile("file", "guide.txt", "text/plain", "guide".getBytes()), request(), "ip");
        assertThatThrownBy(() -> documents.retry(doc.getDocumentId())).isInstanceOf(com.finguard.global.exception.ConflictException.class);
        assertThatThrownBy(() -> documents.deleteDocument(doc.getDocumentId(), "ip")).isInstanceOf(com.finguard.global.exception.ConflictException.class);
    }
    @Test void oldWorkerCannotPublishAfterLeaseIsReclaimed() throws Exception {
        var doc = documents.createDocument(new MockMultipartFile("file", "guide.txt", "text/plain", "guide".getBytes()), request(), "ip");
        var old = jobs.claim().orElseThrow();
        jdbc.update("UPDATE processing_jobs SET lease_until = now() - interval '1 minute' WHERE job_id = ?", doc.getJobId());
        var current = jobs.claim().orElseThrow();
        jobs.complete(old, "stale");
        assertThat(chunks.count()).isZero();
        jobs.complete(current, "current");
        assertThat(chunks.findAll().getFirst().getContent()).isEqualTo("current");
    }
    @Test void rejectsUnsupportedFilesBeforeSaving() throws Exception {
        assertThatThrownBy(() -> documents.createDocument(new MockMultipartFile("file", "noextension", "text/plain", "guide".getBytes()), request(), "ip"))
                .isInstanceOf(com.finguard.global.exception.BadRequestException.class);
        assertThat(documentRepository.count()).isZero();
    }
    @Test void redisRotationIsAtomicAndLogoutRevokesApiAccess() throws Exception {
        String sid = UUID.randomUUID().toString();
        String access = tokens.createAccessToken(admin.getUserId(), admin.getEmail(), admin.getRole(), sid);
        String refresh = tokens.createRefreshToken(admin.getUserId(), admin.getEmail(), sid);
        sessions.create(sid, refresh, 120000);
        org.springframework.security.test.context.TestSecurityContextHolder.clearContext();
        mvc.perform(get("/api/admin/dashboard").header("Authorization", "Bearer " + refresh)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/dashboard").header("Authorization", "Bearer " + access)).andExpect(status().isOk());
        assertThat(sessions.rotate(sid, refresh, "replacement", 120000)).isTrue();
        assertThat(sessions.rotate(sid, refresh, "reused", 120000)).isFalse();
        mvc.perform(post("/api/auth/logout").header("Authorization", "Bearer " + access)
                .contentType("application/json").content("{\"refreshToken\":\"" + refresh + "\"}"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + access)).andExpect(status().isUnauthorized());
    }
    @Test void analysisPersistsWithoutAiAndFeedbackRequiresOwnership() throws Exception {
        var request = new com.fasterxml.jackson.databind.ObjectMapper().readValue("{\"text\":\"hello\"}", com.finguard.analysis.dto.request.AnalysisRequest.class);
        var analysis = analyses.analyze(request);
        assertThat(analysis.getModelResult().status()).isEqualTo(com.finguard.ai.dto.ClassificationResult.Status.NOT_REQUESTED);
        assertThat(analyses.getDetail(analysis.getAnalysisId()).getModelResult().status()).isEqualTo(analysis.getModelResult().status());
        var feedback = reviews.submit(admin.getEmail(), analysis.getAnalysisId(), com.finguard.review.domain.AnalysisReview.FeedbackType.OTHER, "검토 요청");
        var reviewed = reviews.review(admin.getEmail(), feedback.getReviewId(), feedback.getVersion(),
                com.finguard.review.domain.AnalysisReview.Label.NORMAL, "정상 메시지");
        assertThat(reviewed.getStatus()).isEqualTo(com.finguard.review.domain.AnalysisReview.Status.REVIEWED);
        assertThatThrownBy(() -> reviews.review(admin.getEmail(), feedback.getReviewId(), feedback.getVersion(),
                com.finguard.review.domain.AnalysisReview.Label.PHISHING, "stale"))
                .isInstanceOf(com.finguard.global.exception.ConflictException.class);
        var other = users.save(User.builder().email("other@test.dev").name("Other").password("unused").role(UserRole.USER).build());
        assertThatThrownBy(() -> reviews.submit(other.getEmail(), analysis.getAnalysisId(), com.finguard.review.domain.AnalysisReview.FeedbackType.OTHER, null))
                .isInstanceOf(com.finguard.global.exception.NotFoundException.class);
    }
    @Test void fabricatedRagCitationIsRejectedAndKnownCitationIsSnapshotted() throws Exception {
        var session = chatSessions.save(com.finguard.chat.domain.ChatSession.builder().user(admin).title("test").build());
        var fabricated = new com.finguard.ai.service.RagClient.Result(com.finguard.ai.service.RagClient.Status.ANSWERED,
                "untrusted", List.of(999999L), "model1", "prompt1");
        var rejected = chatWriter.save(admin.getEmail(), session.getSessionId(), "question", fabricated);
        assertThat(rejected.getAiMessage().getGenerationStatus()).isEqualTo("FAILED");
        assertThat(rejected.getAiMessage().getReferencedChunks()).isEmpty();
        documents.createDocument(new MockMultipartFile("file", "guide.txt", "text/plain", "guide".getBytes()), request(), "ip");
        jobs.complete(jobs.claim().orElseThrow(), "official guide");
        Long chunkId = chunks.findAll().getFirst().getChunkId();
        var unreviewed = chatWriter.save(admin.getEmail(), session.getSessionId(), "question",
                new com.finguard.ai.service.RagClient.Result(com.finguard.ai.service.RagClient.Status.ANSWERED,
                        "answer", List.of(chunkId), "model1", "prompt1"));
        assertThat(unreviewed.getAiMessage().getGenerationStatus()).isEqualTo("FAILED");
        String hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest("official guide".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var metadata = mapper.createObjectNode().put("kind", "OFFICIAL_GUIDANCE")
                .put("content_sha256", hash).put("source_url", "https://www.fsc.go.kr/no010101/83889")
                .put("review_due", java.time.LocalDate.now().plusDays(30).toString());
        jdbc.update("UPDATE documents SET evidence_metadata = ?, source_url = ? WHERE document_id = ?",
                metadata.toString(), metadata.path("source_url").asText(), chunks.findById(chunkId).orElseThrow().getDocument().getDocumentId());
        var result = new com.finguard.ai.service.RagClient.Result(com.finguard.ai.service.RagClient.Status.ANSWERED,
                "answer", List.of(chunkId), "model1", "prompt1", null, "evidence-policy-v3",
                Map.of(String.valueOf(chunkId), new com.finguard.ai.service.RagClient.CitationSnapshot(hash, metadata)));
        var accepted = chatWriter.save(admin.getEmail(), session.getSessionId(), "question", result);
        assertThat(accepted.getAiMessage().getReferencedChunks()).hasSize(1);
        assertThat(accepted.getAiMessage().getReferencedChunks().getFirst().getContentPreview()).isEqualTo("official guide");
        assertThat(accepted.getAiMessage().getPolicyVersion()).isEqualTo("evidence-policy-v3");
        for (String version : new String[]{"evidence-policy-v1", "evidence-policy-v2", "unknown"}) {
            var outdated = new com.finguard.ai.service.RagClient.Result(result.status(), result.answer(),
                    result.chunkIds(), result.modelVersion(), result.promptVersion(), null, version, result.evidenceSnapshots());
            assertThat(chatWriter.save(admin.getEmail(), session.getSessionId(), "question", outdated)
                    .getAiMessage().getGenerationStatus()).isEqualTo("FAILED");
        }
        jdbc.update("UPDATE document_chunks SET content = 'changed after generation' WHERE chunk_id = ?", chunkId);
        var changed = chatWriter.save(admin.getEmail(), session.getSessionId(), "question", result);
        assertThat(changed.getAiMessage().getGenerationStatus()).isEqualTo("FAILED");

    }
    @Test void concurrentRefreshHasExactlyOneWinner() {
        String sid = UUID.randomUUID().toString();
        sessions.create(sid, "old-token", 60000);
        var futures = java.util.stream.IntStream.range(0, 10).mapToObj(i ->
                java.util.concurrent.CompletableFuture.supplyAsync(() -> sessions.rotate(sid, "old-token", "new-" + i, 60000))).toList();
        long winners = futures.stream().map(java.util.concurrent.CompletableFuture::join).filter(Boolean::booleanValue).count();
        assertThat(winners).isEqualTo(1);
        sessions.revoke(sid);
    }

    @Autowired com.finguard.document.service.DocumentIndexStatusService indexStatus;

    private long indexFixture() {
        return jdbc.queryForObject("""
            INSERT INTO documents(title,source,file_path,status,created_at,original_file_name,stored_file_name,chunk_count,uploaded_by)
            VALUES ('index fixture','test','unused','COMPLETED',now(),'test.txt','test.txt',999,?) RETURNING document_id
            """, Long.class, admin.getUserId());
    }
    private long addIndexChunk(long doc, int number, String text) {
        return jdbc.queryForObject("INSERT INTO document_chunks(document_id,chunk_index,content,created_at) VALUES (?,?,?,now()) RETURNING chunk_id",
                Long.class, doc, number, text);
    }
    @Test void legacyChunkWriterResetsNewProvenanceLabel() {
        long doc = indexFixture();
        jdbc.update("UPDATE documents SET chunking_version=? WHERE document_id=?", contextChunker.version(), doc);
        addIndexChunk(doc, 0, "legacy output");
        assertThat(jdbc.queryForObject("SELECT chunking_version FROM documents WHERE document_id=?", String.class, doc))
                .isEqualTo("legacy-v1");
    }

    @Test void oversizedRetryKeepsCompletedChunksVectorsAndVersion() throws Exception {
        var upload = documents.createDocument(new MockMultipartFile("file", "guide.txt", "text/plain",
                "original".getBytes()), request(), "127.0.0.1");
        jobs.complete(jobs.claim().orElseThrow(), "original");
        long id = upload.getDocumentId();
        long oldChunk = jdbc.queryForObject("SELECT chunk_id FROM document_chunks WHERE document_id=?", Long.class, id);
        addVector(oldChunk, "model-a");
        documents.retry(id);
        assertThat(documentRepository.findById(id).orElseThrow().getStatus()).isEqualTo(com.finguard.document.domain.DocumentStatus.PROCESSING);
        assertThat(indexStatus.get(id, "model-a").status().name()).isEqualTo("TEXT_NOT_READY");
        var retry = jobs.claim().orElseThrow();
        assertThatThrownBy(() -> jobs.complete(retry, "x".repeat(1_500_000)))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("CHUNK_LIMIT_EXCEEDED");
        jobs.fail(retry, "CHUNK_LIMIT_EXCEEDED");
        assertThat(jobRepository.findById(retry.jobId()).orElseThrow().getStatus()).isEqualTo(ProcessingJob.Status.FAILED);
        assertThat(documentRepository.findById(id).orElseThrow().getStatus()).isEqualTo(com.finguard.document.domain.DocumentStatus.COMPLETED);
        assertThat(documentRepository.findById(id).orElseThrow().getChunkingVersion()).isEqualTo(contextChunker.version());
        assertThat(jdbc.queryForObject("SELECT chunk_id FROM document_chunks WHERE document_id=?", Long.class, id)).isEqualTo(oldChunk);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM document_embeddings WHERE chunk_id=?", Long.class, oldChunk)).isEqualTo(1);
        assertThat(indexStatus.get(id, "model-a").status().name()).isEqualTo("INDEXED");
    }
    private void addVector(long chunk, String model) {
        String vector = "[1," + "0,".repeat(766) + "0]";
        jdbc.update("""
            INSERT INTO document_embeddings(chunk_id,embedding_model,content_hash,embedding)
            SELECT chunk_id,?,encode(sha256(convert_to(content,'UTF8')),'hex'),?::vector
            FROM document_chunks WHERE chunk_id=?
            """, model, vector, chunk);
    }
    @Test void indexCoverageUsesActualChunksSelectedModelAndCurrentUtf8Content() {
        long doc = indexFixture();
        assertThat(indexStatus.get(doc, "model-a").status().name()).isEqualTo("NO_CHUNKS");
        long first = addIndexChunk(doc, 0, "금융사기 신고 안내\n첫 문단");
        long second = addIndexChunk(doc, 1, "두 번째 문단");
        addVector(first, "model-b");
        addVector(second, "model-b");
        var missing = indexStatus.get(doc, "model-a");
        assertThat(missing.status().name()).isEqualTo("NOT_INDEXED");
        assertThat(missing.totalChunks()).isEqualTo(2); // cached count is deliberately wrong
        assertThat(missing.missingChunks()).isEqualTo(2);
        addVector(first, "model-a");
        assertThat(indexStatus.get(doc, "model-a").status().name()).isEqualTo("PARTIAL");
        addVector(second, "model-a");
        assertThat(indexStatus.get(doc, "model-a").status().name()).isEqualTo("INDEXED");
        jdbc.update("UPDATE document_chunks SET content='변경된 문단' WHERE chunk_id=?", first);
        jdbc.update("DELETE FROM document_embeddings WHERE chunk_id=? AND embedding_model='model-a'", second);
        var stale = indexStatus.get(doc, "model-a");
        assertThat(stale.status().name()).isEqualTo("STALE");
        assertThat(stale.staleChunks()).isEqualTo(1);
        assertThat(stale.missingChunks()).isEqualTo(1);
        assertThat(stale.currentChunks()).isZero();
        assertThat(stale.currentChunks() + stale.staleChunks() + stale.missingChunks()).isEqualTo(stale.totalChunks());
        jdbc.update("UPDATE documents SET status='PROCESSING' WHERE document_id=?", doc);
        assertThat(indexStatus.get(doc, "model-a").status().name()).isEqualTo("TEXT_NOT_READY");
        // Diagnostics never repairs or changes stored vectors.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM document_embeddings e JOIN document_chunks c USING(chunk_id) WHERE c.document_id=?", Long.class, doc)).isEqualTo(3);
    }
    @Test void indexStatusApiEnforcesAdminValidationAndNotFound() throws Exception {
        long doc = indexFixture();
        String path = "/api/admin/documents/" + doc + "/index-status";
        org.springframework.security.test.context.TestSecurityContextHolder.clearContext();
        mvc.perform(get(path).param("model", "model-a")).andExpect(status().isUnauthorized());
        mvc.perform(get(path).param("model", "model-a").with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user("user").roles("USER")))
                .andExpect(status().isForbidden());
        var adminRequest = org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user("admin").roles("ADMIN");
        mvc.perform(get(path).param("model", "model-a").with(adminRequest))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("NO_CHUNKS"))
                .andExpect(jsonPath("$.data.missingChunks").value(0));
        for (String model : List.of("", "invalid/model", "x".repeat(101), "model' OR 1=1")) {
            mvc.perform(get(path).param("model", model).with(adminRequest)).andExpect(status().isBadRequest());
        }
        mvc.perform(get(path).with(adminRequest)).andExpect(status().isBadRequest());
        mvc.perform(get("/api/admin/documents/0/index-status").param("model", "model-a").with(adminRequest)).andExpect(status().isBadRequest());
        mvc.perform(get("/api/admin/documents/9223372036854775807/index-status").param("model", "model-a").with(adminRequest)).andExpect(status().isNotFound());
        jdbc.update("DELETE FROM documents WHERE document_id=?", doc);
        mvc.perform(get(path).param("model", "model-a").with(adminRequest)).andExpect(status().isNotFound());
    }
}
