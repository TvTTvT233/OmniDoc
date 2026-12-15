package com.javaee.file;

import com.javaee.common.model.Result;
import com.javaee.fileservice.config.FileStorageConfig;
import com.javaee.fileservice.controller.FileController;
import com.javaee.fileservice.entity.FileMetadata;
import com.javaee.fileservice.mapper.FileMetadataMapper;
import com.javaee.fileservice.security.BucketPermissionService;
import com.javaee.fileservice.service.FileMetadataService;
import com.javaee.fileservice.service.impl.FileMetadataServiceImpl;
import com.javaee.fileservice.service.impl.FileServiceImpl;
import io.minio.BucketExistsArgs;
import io.minio.ComposeObjectArgs;
import io.minio.ComposeSource;
import io.minio.GetObjectArgs;
import io.minio.GetObjectResponse;
import io.minio.ListObjectsArgs;
import io.minio.MinioClient;
import io.minio.ObjectWriteResponse;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.messages.Item;
import okhttp3.Headers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FileServiceStreamingChunkTest {

    private static final String BUCKET = "omnidoc";

    @TempDir
    Path tempDir;

    private FakeRedisState redisState;
    private StringRedisTemplate redisTemplate;
    private InMemoryMinioStore minioStore;
    private MinioClient minioClient;
    private FileMetadataMapper metadataMapper;
    private Map<String, FileMetadata> metadataTable;
    private FileMetadataServiceImpl realMetadataService;
    private BucketPermissionService bucketPermissionService;

    @BeforeEach
    void setUp() throws Exception {
        redisState = new FakeRedisState();
        redisTemplate = redisState.createTemplate();
        minioStore = new InMemoryMinioStore();
        minioClient = minioStore.createClient();
        metadataTable = new ConcurrentHashMap<>();
        metadataMapper = mock(FileMetadataMapper.class);
        when(metadataMapper.insert(any(FileMetadata.class))).thenAnswer(inv -> {
            FileMetadata meta = inv.getArgument(0);
            metadataTable.put(meta.getFileId(), meta);
            return 1;
        });
        when(metadataMapper.selectByFileId(anyString())).thenAnswer(inv -> metadataTable.get(inv.getArgument(0)));

        bucketPermissionService = mock(BucketPermissionService.class);
        doNothing().when(bucketPermissionService).assertCanAccess(anyString());
    }

    @Test
    void localMultiChunkUploadAndZeroCopyMergeMatchExactSha256AndCleanUpSession() throws Exception {
        FileServiceImpl service = createService("local");
        byte[] original = deterministicBytes(149_507, 20261214L);
        byte[] chunk0 = Arrays.copyOfRange(original, 0, 65_536);
        byte[] chunk1 = Arrays.copyOfRange(original, 65_536, 131_072);
        byte[] chunk2 = Arrays.copyOfRange(original, 131_072, original.length);
        String fileId = "chunk-local-sha256-01";

        service.uploadChunk(new MockMultipartFile("chunk", "part0", "application/octet-stream", chunk0), fileId, 0, 3);
        service.uploadChunk(new MockMultipartFile("chunk", "part2", "application/octet-stream", chunk2), fileId, 2, 3);
        service.uploadChunk(new MockMultipartFile("chunk", "part1", "application/octet-stream", chunk1), fileId, 1, 3);

        String sessionKey = FileServiceImpl.CHUNK_SESSION_KEY_PREFIX + fileId;
        assertThat(redisState.hashes.get(sessionKey))
                .containsEntry("totalChunks", "3")
                .containsEntry("part:0", String.valueOf(chunk0.length))
                .containsEntry("part:1", String.valueOf(chunk1.length))
                .containsEntry("part:2", String.valueOf(chunk2.length));
        assertThat(redisState.ttls.get(sessionKey)).isEqualTo(Duration.ofHours(24));
        assertThat(tempDir.resolve(".chunks").resolve(fileId).resolve("part-0")).exists();

        String mergedId = service.mergeChunk(fileId, "scholarship-material.pdf");

        assertThat(mergedId).isEqualTo(fileId);
        Path targetFile = tempDir.resolve(fileId + ".pdf");
        assertThat(targetFile).exists();
        byte[] mergedBytes = Files.readAllBytes(targetFile);
        assertThat(sha256(mergedBytes)).isEqualTo(sha256(original));
        assertThat(service.download(fileId)).isEqualTo(original);
        assertThat(metadataTable.get(fileId).getFileSize()).isEqualTo(original.length);
        assertThat(tempDir.resolve(".chunks").resolve(fileId)).doesNotExist();
        assertThat(redisState.hashes).doesNotContainKey(sessionKey);
    }

    @Test
    void minioSmallChunksStreamLazilyInConstantBufferAndMatchExactSha256() throws Exception {
        FileServiceImpl service = createService("minio");
        byte[] original = deterministicBytes(74_321, 99L);
        byte[] chunk0 = Arrays.copyOfRange(original, 0, 30_000);
        byte[] chunk1 = Arrays.copyOfRange(original, 30_000, 60_000);
        byte[] chunk2 = Arrays.copyOfRange(original, 60_000, original.length);
        String fileId = "chunk-minio-small-01";

        List<String> openOrder = new ArrayList<>();
        minioStore.onOpenHook = (objectKey) -> {
            openOrder.add("open:" + objectKey);
            if (objectKey.endsWith("part-1")) {
                assertThat(minioStore.closedStreams).contains(BUCKET + "/chunks/" + fileId + "/part-0");
            }
            if (objectKey.endsWith("part-2")) {
                assertThat(minioStore.closedStreams).contains(BUCKET + "/chunks/" + fileId + "/part-1");
            }
        };

        service.uploadChunk(new MockMultipartFile("chunk", "p0", "application/octet-stream", chunk0), fileId, 0, 3);
        service.uploadChunk(new MockMultipartFile("chunk", "p1", "application/octet-stream", chunk1), fileId, 1, 3);
        service.uploadChunk(new MockMultipartFile("chunk", "p2", "application/octet-stream", chunk2), fileId, 2, 3);

        String mergedId = service.mergeChunk(fileId, "evidence.txt");

        assertThat(mergedId).isEqualTo(fileId);
        verify(minioClient, never()).composeObject(any(ComposeObjectArgs.class));
        assertThat(openOrder).containsExactly(
                "open:chunks/" + fileId + "/part-0",
                "open:chunks/" + fileId + "/part-1",
                "open:chunks/" + fileId + "/part-2"
        );
        byte[] mergedInMinio = minioStore.objects.get(BUCKET + "/" + fileId + ".txt");
        assertThat(mergedInMinio).isNotNull();
        assertThat(sha256(mergedInMinio)).isEqualTo(sha256(original));
        assertThat(minioStore.objects.keySet())
                .noneMatch(key -> key.contains("/chunks/" + fileId + "/"));
        assertThat(redisState.hashes).doesNotContainKey(FileServiceImpl.CHUNK_SESSION_KEY_PREFIX + fileId);
        assertThat(metadataTable.get(fileId).getFileSize()).isEqualTo(original.length);
    }

    @Test
    void minioChunksAtLeast5MiBUseServerSideComposeObjectWithoutDownloadingParts() throws Exception {
        FileServiceImpl service = createService("minio");
        String fileId = "chunk-minio-compose-01";
        String sessionKey = FileServiceImpl.CHUNK_SESSION_KEY_PREFIX + fileId;
        long part0Size = FileServiceImpl.MIN_COMPOSE_PART_SIZE;
        long part1Size = FileServiceImpl.MIN_COMPOSE_PART_SIZE + 512L;
        long part2Size = 4096L; // Final part < 5MB is allowed by S3/MinIO composeObject
        long expectedTotal = part0Size + part1Size + part2Size;

        Map<String, String> hash = redisState.hashes.computeIfAbsent(sessionKey, k -> new LinkedHashMap<>());
        hash.put("createdAt", String.valueOf(System.currentTimeMillis()));
        hash.put("totalChunks", "3");
        hash.put("storageType", "minio");
        hash.put("bucket", BUCKET);
        hash.put("part:0", String.valueOf(part0Size));
        hash.put("part:1", String.valueOf(part1Size));
        hash.put("part:2", String.valueOf(part2Size));
        minioStore.objects.put(BUCKET + "/chunks/" + fileId + "/part-0", new byte[]{1});
        minioStore.objects.put(BUCKET + "/chunks/" + fileId + "/part-1", new byte[]{2});
        minioStore.objects.put(BUCKET + "/chunks/" + fileId + "/part-2", new byte[]{3});

        String mergedId = service.mergeChunk(fileId, "large-bundle.zip");

        assertThat(mergedId).isEqualTo(fileId);
        ArgumentCaptor<ComposeObjectArgs> composeCaptor = ArgumentCaptor.forClass(ComposeObjectArgs.class);
        verify(minioClient, times(1)).composeObject(composeCaptor.capture());
        verify(minioClient, never()).getObject(any(GetObjectArgs.class));

        ComposeObjectArgs args = composeCaptor.getValue();
        assertThat(args.bucket()).isEqualTo(BUCKET);
        assertThat(args.object()).isEqualTo(fileId + ".zip");
        assertThat(args.sources()).extracting(ComposeSource::object).containsExactly(
                "chunks/" + fileId + "/part-0",
                "chunks/" + fileId + "/part-1",
                "chunks/" + fileId + "/part-2"
        );
        assertThat(metadataTable.get(fileId).getFileSize()).isEqualTo(expectedTotal);
        assertThat(minioStore.objects.keySet()).noneMatch(key -> key.contains("/chunks/" + fileId + "/"));
        assertThat(redisState.hashes).doesNotContainKey(sessionKey);
    }

    @Test
    void missingChunkFailsCleanlyWithoutDirtyTargetOrMetadataAndAllowsSubsequentCompletion() throws Exception {
        FileServiceImpl service = createService("local");
        String fileId = "chunk-incomplete-01";
        byte[] part0 = "alpha-".getBytes(StandardCharsets.UTF_8);
        byte[] part1 = "beta-".getBytes(StandardCharsets.UTF_8);
        byte[] part2 = "gamma".getBytes(StandardCharsets.UTF_8);

        service.uploadChunk(new MockMultipartFile("chunk", "p0", "application/octet-stream", part0), fileId, 0, 3);
        service.uploadChunk(new MockMultipartFile("chunk", "p2", "application/octet-stream", part2), fileId, 2, 3);

        assertThatThrownBy(() -> service.mergeChunk(fileId, "draft.txt"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("分片不完整");

        assertThat(tempDir.resolve(fileId + ".txt")).doesNotExist();
        assertThat(metadataTable).doesNotContainKey(fileId);
        // Existing chunks remain intact so uploading missing chunk 1 allows retry to succeed
        assertThat(tempDir.resolve(".chunks").resolve(fileId).resolve("part-0")).exists();
        assertThat(tempDir.resolve(".chunks").resolve(fileId).resolve("part-2")).exists();

        service.uploadChunk(new MockMultipartFile("chunk", "p1", "application/octet-stream", part1), fileId, 1, 3);
        String mergedId = service.mergeChunk(fileId, "draft.txt");

        assertThat(mergedId).isEqualTo(fileId);
        assertThat(Files.readString(tempDir.resolve(fileId + ".txt"), StandardCharsets.UTF_8))
                .isEqualTo("alpha-beta-gamma");
    }

    @Test
    void illegalFileIdsAndInvalidChunkBoundsAreRejected() {
        FileServiceImpl service = createService("local");
        MockMultipartFile sample = new MockMultipartFile(
                "chunk", "p0", "application/octet-stream", "data".getBytes(StandardCharsets.UTF_8));

        for (String maliciousId : List.of(
                "../evil", "..\\evil", "dir/file", "dir\\file", "/etc/passwd",
                ".hidden", "", "   ", "a".repeat(65), "bad:id")) {
            assertThatThrownBy(() -> service.uploadChunk(sample, maliciousId, 0, 1))
                    .as("reject uploadChunk for fileId=%s", maliciousId)
                    .isInstanceOf(RuntimeException.class);
            assertThatThrownBy(() -> service.mergeChunk(maliciousId, "out.txt"))
                    .as("reject mergeChunk for fileId=%s", maliciousId)
                    .isInstanceOf(RuntimeException.class);
        }

        assertThatThrownBy(() -> service.uploadChunk(sample, "valid-id-1", -1, 2))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> service.uploadChunk(sample, "valid-id-1", 2, 2))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> service.uploadChunk(sample, "valid-id-1", 0, 0))
                .isInstanceOf(RuntimeException.class);

        assertThat(metadataTable).isEmpty();
    }

    @Test
    void databaseMetadataFailureTriggersStorageCompensationInBothUploadAndMerge() throws Exception {
        // 1. MinIO upload compensation with real FileMetadataServiceImpl throwing on mapper.insert
        FileServiceImpl minioService = createService("minio");
        when(metadataMapper.insert(any(FileMetadata.class))).thenThrow(new RuntimeException("simulated-db-down"));

        MockMultipartFile uploadFile = new MockMultipartFile(
                "file", "application.pdf", "application/pdf", "%PDF-1.7-compensation".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> minioService.upload(uploadFile))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("文件上传失败");
        assertThat(minioStore.objects).isEmpty();
        verify(minioClient, times(1)).removeObject(any(RemoveObjectArgs.class));

        // 2. MinIO mergeChunk compensation
        String minioChunkId = "comp-minio-merge-01";
        minioService.uploadChunk(new MockMultipartFile("chunk", "p0", "application/octet-stream",
                "partA-".getBytes(StandardCharsets.UTF_8)), minioChunkId, 0, 2);
        minioService.uploadChunk(new MockMultipartFile("chunk", "p1", "application/octet-stream",
                "partB".getBytes(StandardCharsets.UTF_8)), minioChunkId, 1, 2);
        assertThatThrownBy(() -> minioService.mergeChunk(minioChunkId, "merged.txt"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("分片合并失败");
        assertThat(minioStore.objects).doesNotContainKey(BUCKET + "/" + minioChunkId + ".txt");

        // 3. Local upload & mergeChunk compensation
        FileServiceImpl localService = createService("local");
        assertThatThrownBy(() -> localService.upload(uploadFile))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("文件上传失败");
        try (var files = Files.list(tempDir)) {
            assertThat(files.filter(Files::isRegularFile).toList()).isEmpty();
        }

        String localChunkId = "comp-local-merge-01";
        localService.uploadChunk(new MockMultipartFile("chunk", "p0", "application/octet-stream",
                "hello-".getBytes(StandardCharsets.UTF_8)), localChunkId, 0, 2);
        localService.uploadChunk(new MockMultipartFile("chunk", "p1", "application/octet-stream",
                "world".getBytes(StandardCharsets.UTF_8)), localChunkId, 1, 2);
        assertThatThrownBy(() -> localService.mergeChunk(localChunkId, "local-merged.txt"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("分片合并失败");
        assertThat(tempDir.resolve(localChunkId + ".txt")).doesNotExist();
    }

    @Test
    void scheduledCleanupPurgesExpiredOrphanChunksWhilePreservingActiveSessions() throws Exception {
        // Local orphan cleanup
        FileServiceImpl localService = createService("local");
        Instant now = Instant.now();
        Instant expiredTime = now.minus(Duration.ofHours(26));
        Instant cutoff = now.minus(Duration.ofHours(24));

        localService.uploadChunk(new MockMultipartFile("chunk", "p0", "application/octet-stream",
                "stale".getBytes(StandardCharsets.UTF_8)), "expired-local-01", 0, 2);
        localService.uploadChunk(new MockMultipartFile("chunk", "p0", "application/octet-stream",
                "fresh".getBytes(StandardCharsets.UTF_8)), "active-local-01", 0, 2);

        // Age expired-local-01 in both Redis and filesystem
        redisState.hashes.get(FileServiceImpl.CHUNK_SESSION_KEY_PREFIX + "expired-local-01")
                .put("createdAt", String.valueOf(expiredTime.toEpochMilli()));
        redisState.zsets.get(FileServiceImpl.CHUNK_INDEX_KEY)
                .put("local||expired-local-01", (double) expiredTime.toEpochMilli());
        Path expiredDir = tempDir.resolve(".chunks").resolve("expired-local-01");
        Files.setLastModifiedTime(expiredDir.resolve("part-0"), FileTime.from(expiredTime));
        Files.setLastModifiedTime(expiredDir, FileTime.from(expiredTime));

        // Also create an unindexed disk-only orphan whose Redis TTL already elapsed
        Path ttlEvictedDir = tempDir.resolve(".chunks").resolve("evicted-local-02");
        Files.createDirectories(ttlEvictedDir);
        Path ttlEvictedPart = ttlEvictedDir.resolve("part-0");
        Files.writeString(ttlEvictedPart, "orphan", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(ttlEvictedPart, FileTime.from(expiredTime));
        Files.setLastModifiedTime(ttlEvictedDir, FileTime.from(expiredTime));

        localService.cleanupExpiredChunks(cutoff);

        assertThat(expiredDir).doesNotExist();
        assertThat(ttlEvictedDir).doesNotExist();
        assertThat(redisState.hashes).doesNotContainKey(FileServiceImpl.CHUNK_SESSION_KEY_PREFIX + "expired-local-01");
        assertThat(tempDir.resolve(".chunks").resolve("active-local-01").resolve("part-0")).exists();
        assertThat(redisState.hashes).containsKey(FileServiceImpl.CHUNK_SESSION_KEY_PREFIX + "active-local-01");

        // MinIO orphan cleanup
        FileServiceImpl minioService = createService("minio");
        minioStore.objects.put(BUCKET + "/chunks/evicted-minio-01/part-0", new byte[]{9});
        minioStore.timestamps.put(BUCKET + "/chunks/evicted-minio-01/part-0",
                ZonedDateTime.ofInstant(expiredTime, ZoneOffset.UTC));
        minioStore.objects.put(BUCKET + "/chunks/active-minio-01/part-0", new byte[]{8});
        minioStore.timestamps.put(BUCKET + "/chunks/active-minio-01/part-0",
                ZonedDateTime.ofInstant(now, ZoneOffset.UTC));

        minioService.cleanupExpiredChunks(cutoff);

        assertThat(minioStore.objects).doesNotContainKey(BUCKET + "/chunks/evicted-minio-01/part-0");
        assertThat(minioStore.objects).containsKey(BUCKET + "/chunks/active-minio-01/part-0");
    }

    @Test
    void legacyFileControllerJsonContractRemainsCompatibleWithoutRabbitMq() {
        FileServiceImpl service = createService("local");
        FileController controller = new FileController();
        ReflectionTestUtils.setField(controller, "fileService", service);
        ReflectionTestUtils.setField(controller, "fileMetadataService", realMetadataService);

        Result<Map<String, String>> uploadResult = controller.upload(
                new MockMultipartFile("file", "notice.txt", "text/plain", "notice-body".getBytes(StandardCharsets.UTF_8)),
                "42");
        assertThat(uploadResult.getCode()).isEqualTo(200);
        String uploadedId = uploadResult.getData().get("fileId");
        assertThat(uploadedId).isNotBlank();
        assertThat(controller.getFileName(uploadedId).getBody()).isEqualTo("notice.txt");
        assertThat(controller.download(uploadedId, "42").getBody())
                .isEqualTo("notice-body".getBytes(StandardCharsets.UTF_8));

        ResponseEntity<Map<String, String>> c0 = controller.uploadChunk(
                new MockMultipartFile("chunk", "c0", "application/octet-stream", "hello-".getBytes(StandardCharsets.UTF_8)),
                "ctrl-chunk-01", 0, 2);
        ResponseEntity<Map<String, String>> c1 = controller.uploadChunk(
                new MockMultipartFile("chunk", "c1", "application/octet-stream", "omnidoc".getBytes(StandardCharsets.UTF_8)),
                "ctrl-chunk-01", 1, 2);
        assertThat(c0.getStatusCode().value()).isEqualTo(200);
        assertThat(c0.getBody()).containsEntry("chunkIndex", "0");
        assertThat(c1.getStatusCode().value()).isEqualTo(200);

        ResponseEntity<Map<String, String>> merged = controller.mergeChunk("ctrl-chunk-01", "greeting.txt");
        assertThat(merged.getStatusCode().value()).isEqualTo(200);
        assertThat(merged.getBody()).containsEntry("fileId", "ctrl-chunk-01");
        assertThat(controller.download("ctrl-chunk-01", "42").getBody())
                .isEqualTo("hello-omnidoc".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void sourceCodeEliminatesSystemOutPrintStackTraceAndHeapByteArrayMerge() throws IOException {
        Path basedir = Path.of(System.getProperty("basedir", "."));
        Path implPath = basedir.resolve("src/main/java/com/javaee/fileservice/service/impl/FileServiceImpl.java");
        if (!Files.exists(implPath)) {
            implPath = basedir.resolve("file-service/src/main/java/com/javaee/fileservice/service/impl/FileServiceImpl.java");
        }
        String source = Files.readString(implPath, StandardCharsets.UTF_8);

        assertThat(source)
                .doesNotContain("System.out")
                .doesNotContain("System.err")
                .doesNotContain("printStackTrace")
                .doesNotContain("ByteArrayOutputStream")
                .doesNotContain("chunkMap");
    }

    private FileServiceImpl createService(String storageType) {
        FileStorageConfig config = new FileStorageConfig();
        ReflectionTestUtils.setField(config, "storageType", storageType);
        ReflectionTestUtils.setField(config, "localPath", tempDir.toString());
        ReflectionTestUtils.setField(config, "maxSize", 1024L);
        ReflectionTestUtils.setField(config, "bucketName", BUCKET);

        realMetadataService = new FileMetadataServiceImpl();
        ReflectionTestUtils.setField(realMetadataService, "fileMetadataMapper", metadataMapper);
        ReflectionTestUtils.setField(realMetadataService, "fileStorageConfig", config);

        FileServiceImpl service = new FileServiceImpl();
        ReflectionTestUtils.setField(service, "fileStorageConfig", config);
        ReflectionTestUtils.setField(service, "fileMetadataService", realMetadataService);
        ReflectionTestUtils.setField(service, "minioClient", minioClient);
        ReflectionTestUtils.setField(service, "bucketPermissionService", bucketPermissionService);
        ReflectionTestUtils.setField(service, "stringRedisTemplate", redisTemplate);
        ReflectionTestUtils.setField(service, "chunkExpireHours", 24L);
        return service;
    }

    private static byte[] deterministicBytes(int length, long seed) {
        byte[] data = new byte[length];
        new Random(seed).nextBytes(data);
        return data;
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static final class FakeRedisState {
        final Map<String, Map<String, String>> hashes = new HashMap<>();
        final Map<String, Duration> ttls = new HashMap<>();
        final Map<String, Map<String, Double>> zsets = new HashMap<>();

        @SuppressWarnings("unchecked")
        StringRedisTemplate createTemplate() {
            StringRedisTemplate template = mock(StringRedisTemplate.class);
            HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
            ZSetOperations<String, String> zSetOps = mock(ZSetOperations.class);

            when(template.opsForHash()).thenReturn(hashOps);
            when(template.opsForZSet()).thenReturn(zSetOps);

            doAnswer(inv -> {
                String key = inv.getArgument(0);
                String field = inv.getArgument(1).toString();
                String value = inv.getArgument(2).toString();
                hashes.computeIfAbsent(key, k -> new LinkedHashMap<>()).put(field, value);
                return null;
            }).when(hashOps).put(anyString(), any(), any());

            when(hashOps.putIfAbsent(anyString(), any(), any())).thenAnswer(inv -> {
                String key = inv.getArgument(0);
                String field = inv.getArgument(1).toString();
                String value = inv.getArgument(2).toString();
                Map<String, String> map = hashes.computeIfAbsent(key, k -> new LinkedHashMap<>());
                if (map.containsKey(field)) {
                    return false;
                }
                map.put(field, value);
                return true;
            });

            when(hashOps.get(anyString(), any())).thenAnswer(inv -> {
                Map<String, String> map = hashes.get(inv.getArgument(0));
                return map == null ? null : map.get(inv.getArgument(1).toString());
            });

            when(hashOps.entries(anyString())).thenAnswer(inv -> {
                Map<String, String> map = hashes.get(inv.getArgument(0));
                return map == null ? Collections.emptyMap() : new LinkedHashMap<Object, Object>(map);
            });

            when(template.expire(anyString(), any(Duration.class))).thenAnswer(inv -> {
                ttls.put(inv.getArgument(0), inv.getArgument(1));
                return true;
            });

            when(template.delete(anyString())).thenAnswer(inv -> {
                String key = inv.getArgument(0);
                ttls.remove(key);
                return hashes.remove(key) != null;
            });

            when(zSetOps.add(anyString(), anyString(), anyDouble())).thenAnswer(inv -> {
                String key = inv.getArgument(0);
                String member = inv.getArgument(1);
                Double score = inv.getArgument(2);
                zsets.computeIfAbsent(key, k -> new LinkedHashMap<>()).put(member, score);
                return true;
            });

            when(zSetOps.rangeByScore(anyString(), anyDouble(), anyDouble())).thenAnswer(inv -> {
                String key = inv.getArgument(0);
                double min = inv.getArgument(1);
                double max = inv.getArgument(2);
                Map<String, Double> zset = zsets.get(key);
                if (zset == null) {
                    return Collections.emptySet();
                }
                return zset.entrySet().stream()
                        .sorted(Comparator.comparingDouble(Map.Entry::getValue))
                        .filter(e -> e.getValue() >= min && e.getValue() <= max)
                        .map(Map.Entry::getKey)
                        .collect(Collectors.toCollection(LinkedHashSet::new));
            });

            when(zSetOps.remove(anyString(), any(Object[].class))).thenAnswer(inv -> {
                String key = inv.getArgument(0);
                Map<String, Double> zset = zsets.get(key);
                if (zset == null) {
                    return 0L;
                }
                long removed = 0L;
                Object[] values = Arrays.copyOfRange(inv.getArguments(), 1, inv.getArguments().length);
                for (Object val : values) {
                    if (val instanceof Object[] nested) {
                        for (Object inner : nested) {
                            if (zset.remove(String.valueOf(inner)) != null) {
                                removed++;
                            }
                        }
                    } else if (zset.remove(String.valueOf(val)) != null) {
                        removed++;
                    }
                }
                return removed;
            });

            return template;
        }
    }

    private static final class InMemoryMinioStore {
        final Map<String, byte[]> objects = new LinkedHashMap<>();
        final Map<String, ZonedDateTime> timestamps = new LinkedHashMap<>();
        final Set<String> closedStreams = new LinkedHashSet<>();
        java.util.function.Consumer<String> onOpenHook;

        MinioClient createClient() throws Exception {
            MinioClient client = mock(MinioClient.class);

            when(client.bucketExists(any(BucketExistsArgs.class))).thenReturn(true);

            when(client.putObject(any(PutObjectArgs.class))).thenAnswer(inv -> {
                PutObjectArgs args = inv.getArgument(0);
                ByteArrayOutputStream sink = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                InputStream stream = args.stream();
                while ((n = stream.read(buf)) != -1) {
                    sink.write(buf, 0, n);
                }
                byte[] stored = sink.toByteArray();
                if (args.objectSize() >= 0) {
                    assertThat((long) stored.length).isEqualTo(args.objectSize());
                }
                String fullKey = args.bucket() + "/" + args.object();
                objects.put(fullKey, stored);
                timestamps.put(fullKey, ZonedDateTime.now(ZoneOffset.UTC));
                return mock(ObjectWriteResponse.class);
            });

            when(client.getObject(any(GetObjectArgs.class))).thenAnswer(inv -> {
                GetObjectArgs args = inv.getArgument(0);
                if (onOpenHook != null) {
                    onOpenHook.accept(args.object());
                }
                String fullKey = args.bucket() + "/" + args.object();
                byte[] content = objects.get(fullKey);
                if (content == null) {
                    throw new IOException("NoSuchKey: " + fullKey);
                }
                InputStream tracking = new FilterInputStream(new ByteArrayInputStream(content)) {
                    @Override
                    public void close() throws IOException {
                        closedStreams.add(fullKey);
                        super.close();
                    }
                };
                return new GetObjectResponse(Headers.of(), args.bucket(), "us-east-1", args.object(), tracking);
            });

            when(client.composeObject(any(ComposeObjectArgs.class))).thenAnswer(inv -> {
                ComposeObjectArgs args = inv.getArgument(0);
                ByteArrayOutputStream composed = new ByteArrayOutputStream();
                for (ComposeSource src : args.sources()) {
                    byte[] part = objects.get(src.bucket() + "/" + src.object());
                    if (part != null) {
                        composed.write(part);
                    }
                }
                String fullKey = args.bucket() + "/" + args.object();
                objects.put(fullKey, composed.toByteArray());
                timestamps.put(fullKey, ZonedDateTime.now(ZoneOffset.UTC));
                return mock(ObjectWriteResponse.class);
            });

            doAnswer(inv -> {
                RemoveObjectArgs args = inv.getArgument(0);
                String fullKey = args.bucket() + "/" + args.object();
                objects.remove(fullKey);
                timestamps.remove(fullKey);
                return null;
            }).when(client).removeObject(any(RemoveObjectArgs.class));

            when(client.listObjects(any(ListObjectsArgs.class))).thenAnswer(inv -> {
                ListObjectsArgs args = inv.getArgument(0);
                String prefix = args.prefix() == null ? "" : args.prefix();
                String bucketPrefix = args.bucket() + "/";
                List<io.minio.Result<Item>> list = new ArrayList<>();
                for (String fullKey : new ArrayList<>(objects.keySet())) {
                    if (!fullKey.startsWith(bucketPrefix)) {
                        continue;
                    }
                    String objName = fullKey.substring(bucketPrefix.length());
                    if (!objName.startsWith(prefix)) {
                        continue;
                    }
                    Item item = mock(Item.class);
                    when(item.isDir()).thenReturn(false);
                    when(item.objectName()).thenReturn(objName);
                    ZonedDateTime ts = timestamps.getOrDefault(fullKey, ZonedDateTime.now(ZoneOffset.UTC));
                    when(item.lastModified()).thenReturn(ts);
                    list.add(new io.minio.Result<>(item));
                }
                return list;
            });

            return client;
        }
    }
}
