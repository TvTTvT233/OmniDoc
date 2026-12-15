package com.javaee.fileservice.service.impl;

import com.javaee.fileservice.config.FileStorageConfig;
import com.javaee.fileservice.entity.FileMetadata;
import com.javaee.fileservice.security.BucketPermissionService;
import com.javaee.fileservice.service.FileMetadataService;
import com.javaee.fileservice.service.FileService;
import com.javaee.fileservice.util.FileUtils;
import io.minio.BucketExistsArgs;
import io.minio.ComposeObjectArgs;
import io.minio.ComposeSource;
import io.minio.CopyObjectArgs;
import io.minio.CopySource;
import io.minio.GetObjectArgs;
import io.minio.ListObjectsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.Result;
import io.minio.StatObjectArgs;
import io.minio.messages.Item;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.BufferedInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 文件服务实现类
 */
@Slf4j
@Service
public class FileServiceImpl implements FileService {

    public static final String CHUNK_SESSION_KEY_PREFIX = "file:chunk:session:";
    public static final String CHUNK_INDEX_KEY = "file:chunk:index";
    public static final long MIN_COMPOSE_PART_SIZE = 5L * 1024 * 1024;

    private static final int STREAM_BUFFER_SIZE = 8192;
    private static final long UNKNOWN_STREAM_PART_SIZE = 10L * 1024 * 1024;
    private static final int MAX_TOTAL_CHUNKS = 10000;
    private static final String LOCAL_CHUNK_DIR_NAME = ".chunks";
    private static final String MINIO_CHUNK_PREFIX = "chunks/";
    private static final Pattern SAFE_CHUNK_FILE_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");

    @Autowired
    private FileStorageConfig fileStorageConfig;

    @Autowired
    private FileMetadataService fileMetadataService;

    @Autowired
    private MinioClient minioClient;

    @Autowired
    private BucketPermissionService bucketPermissionService;

    @Autowired(required = false)
    private StringRedisTemplate stringRedisTemplate;

    @Value("${file.chunk.expire-hours:24}")
    private long chunkExpireHours = 24L;

    @Override
    public String upload(MultipartFile file) {
        try {
            if (file == null) {
                throw new IllegalArgumentException("上传文件不能为空");
            }
            assertMinioBucketAccess();
            String storageType = fileStorageConfig.getStorageType();
            String targetBucket = "minio".equals(storageType) ? fileStorageConfig.getBucketName() : null;
            String fileId = UUID.randomUUID().toString();
            String rawFileName = file.getOriginalFilename();
            String fileExtension = FileUtils.getFileExtension(rawFileName);
            String storageFileName = fileId + (fileExtension != null && !fileExtension.isBlank() ? "." + fileExtension : "");
            String effectiveFileName = (rawFileName != null && !rawFileName.isBlank()) ? rawFileName : storageFileName;
            String contentType = file.getContentType() != null ? file.getContentType() : FileUtils.getContentType(effectiveFileName);
            long writtenBytes;

            if ("local".equals(storageType)) {
                Path storagePath = resolveSafeLocalTarget(storageFileName);
                Path storageDir = storagePath.getParent();
                if (storageDir != null && !Files.exists(storageDir)) {
                    Files.createDirectories(storageDir);
                }
                try (InputStream in = file.getInputStream();
                     OutputStream out = Files.newOutputStream(
                             storagePath,
                             StandardOpenOption.CREATE,
                             StandardOpenOption.TRUNCATE_EXISTING,
                             StandardOpenOption.WRITE)) {
                    writtenBytes = copyStream(in, out);
                }
                log.info("本地文件写入完成, size={} bytes", writtenBytes);
            } else if ("minio".equals(storageType)) {
                ensureBucketExists(targetBucket);
                long declaredSize = file.getSize();
                try (CountingInputStream countingIn = new CountingInputStream(file.getInputStream())) {
                    minioClient.putObject(
                            PutObjectArgs.builder()
                                    .bucket(targetBucket)
                                    .object(storageFileName)
                                    .stream(countingIn, declaredSize, declaredSize >= 0 ? -1 : UNKNOWN_STREAM_PART_SIZE)
                                    .contentType(contentType)
                                    .build()
                    );
                    writtenBytes = declaredSize >= 0 ? declaredSize : countingIn.getCount();
                }
                log.info("MinIO文件写入完成, size={} bytes", writtenBytes);
            } else {
                throw new IllegalStateException("不支持的存储类型: " + storageType);
            }

            FileMetadata fileMetadata = new FileMetadata();
            fileMetadata.setFileId(fileId);
            fileMetadata.setFileName(effectiveFileName);
            fileMetadata.setOriginalFileName(rawFileName != null ? rawFileName : effectiveFileName);
            fileMetadata.setFilePath("local".equals(storageType) ? fileStorageConfig.getLocalPath() : "minio:" + targetBucket);
            fileMetadata.setFileType(contentType);
            fileMetadata.setFileSize(writtenBytes);
            fileMetadata.setStorageType(storageType);
            fileMetadata.setBucketName(targetBucket != null ? targetBucket : fileStorageConfig.getBucketName());
            fileMetadata.setObjectKey(storageFileName);
            fileMetadata.setCreateBy("system");

            saveMetadataOrCompensate(fileMetadata, storageType, targetBucket, storageFileName);
            return fileId;
        } catch (Exception e) {
            log.error("文件上传处理失败");
            throw new RuntimeException("文件上传失败: " + e.getMessage(), e);
        }
    }

    @Override
    public String[] uploadMultiple(MultipartFile[] files) {
        String[] fileIds = new String[files.length];
        for (int i = 0; i < files.length; i++) {
            fileIds[i] = upload(files[i]);
        }
        return fileIds;
    }

    @Override
    public void uploadChunk(MultipartFile chunk, String fileId, int chunkIndex, int totalChunks) {
        try {
            validateChunkFileId(fileId);
            if (chunk == null) {
                throw new IllegalArgumentException("分片内容不能为空");
            }
            if (totalChunks <= 0 || totalChunks > MAX_TOTAL_CHUNKS) {
                throw new IllegalArgumentException("非法的分片总数: " + totalChunks);
            }
            if (chunkIndex < 0 || chunkIndex >= totalChunks) {
                throw new IllegalArgumentException("非法的分片索引: " + chunkIndex);
            }

            assertMinioBucketAccess();
            StringRedisTemplate redis = requireChunkRedis();
            String storageType = fileStorageConfig.getStorageType();
            String targetBucket = "minio".equals(storageType) ? fileStorageConfig.getBucketName() : "";
            String sessionKey = chunkSessionKey(fileId);

            Object existingTotal = redis.opsForHash().get(sessionKey, "totalChunks");
            if (existingTotal != null && Integer.parseInt(existingTotal.toString()) != totalChunks) {
                throw new IllegalArgumentException("分片总数与当前会话不一致");
            }
            Object existingStorageType = redis.opsForHash().get(sessionKey, "storageType");
            if (existingStorageType != null && !storageType.equals(existingStorageType.toString())) {
                throw new IllegalArgumentException("存储类型与当前分片会话不一致");
            }
            if ("minio".equals(storageType)) {
                Object existingBucket = redis.opsForHash().get(sessionKey, "bucket");
                if (existingBucket != null && !targetBucket.equals(existingBucket.toString())) {
                    throw new IllegalArgumentException("存储位置与当前分片会话不一致");
                }
            }

            long writtenBytes;
            if ("local".equals(storageType)) {
                Path partPath = resolveLocalChunkPartPath(fileId, chunkIndex);
                Files.createDirectories(partPath.getParent());
                try (InputStream in = chunk.getInputStream();
                     OutputStream out = Files.newOutputStream(
                             partPath,
                             StandardOpenOption.CREATE,
                             StandardOpenOption.TRUNCATE_EXISTING,
                             StandardOpenOption.WRITE)) {
                    writtenBytes = copyStream(in, out);
                }
            } else if ("minio".equals(storageType)) {
                ensureBucketExists(targetBucket);
                String chunkLocator = minioChunkLocator(fileId, chunkIndex);
                long declaredSize = chunk.getSize();
                try (CountingInputStream countingIn = new CountingInputStream(chunk.getInputStream())) {
                    minioClient.putObject(
                            PutObjectArgs.builder()
                                    .bucket(targetBucket)
                                    .object(chunkLocator)
                                    .stream(countingIn, declaredSize, declaredSize >= 0 ? -1 : UNKNOWN_STREAM_PART_SIZE)
                                    .contentType("application/octet-stream")
                                    .build()
                    );
                    writtenBytes = countingIn.getCount();
                }
            } else {
                throw new IllegalStateException("不支持的存储类型: " + storageType);
            }

            try {
                long nowMillis = System.currentTimeMillis();
                redis.opsForHash().putIfAbsent(sessionKey, "createdAt", String.valueOf(nowMillis));
                redis.opsForHash().put(sessionKey, "totalChunks", String.valueOf(totalChunks));
                redis.opsForHash().put(sessionKey, "storageType", storageType);
                if ("minio".equals(storageType)) {
                    redis.opsForHash().put(sessionKey, "bucket", targetBucket);
                }
                redis.opsForHash().put(sessionKey, "part:" + chunkIndex, String.valueOf(writtenBytes));
                redis.expire(sessionKey, Duration.ofHours(effectiveExpireHours()));

                Object createdAtVal = redis.opsForHash().get(sessionKey, "createdAt");
                long createdAtMillis = createdAtVal != null ? parseLongSafe(createdAtVal.toString(), nowMillis) : nowMillis;
                redis.opsForZSet().add(CHUNK_INDEX_KEY, chunkIndexMember(storageType, targetBucket, fileId), createdAtMillis);
            } catch (Exception redisEx) {
                deleteSingleChunkQuietly(storageType, targetBucket, fileId, chunkIndex);
                throw redisEx;
            }
            log.info("分片上传完成, chunkIndex={}, totalChunks={}, size={} bytes", chunkIndex, totalChunks, writtenBytes);
        } catch (Exception e) {
            log.error("分片上传处理失败");
            throw new RuntimeException("分片上传失败: " + e.getMessage(), e);
        }
    }

    @Override
    public String mergeChunk(String fileId, String fileName) {
        try {
            validateChunkFileId(fileId);
            if (fileName == null || fileName.isBlank()) {
                throw new IllegalArgumentException("合并目标文件名不能为空");
            }
            assertMinioBucketAccess();
            StringRedisTemplate redis = requireChunkRedis();
            String sessionKey = chunkSessionKey(fileId);
            Map<Object, Object> session = redis.opsForHash().entries(sessionKey);
            if (session == null || session.isEmpty()) {
                throw new IllegalStateException("没有找到分片会话");
            }

            Object totalChunksObj = session.get("totalChunks");
            if (totalChunksObj == null) {
                throw new IllegalStateException("分片会话缺少totalChunks元数据");
            }
            int totalChunks = Integer.parseInt(totalChunksObj.toString());
            if (totalChunks <= 0 || totalChunks > MAX_TOTAL_CHUNKS) {
                throw new IllegalStateException("非法的分片总数: " + totalChunks);
            }

            String storageType = fileStorageConfig.getStorageType();
            Object sessionStorageType = session.get("storageType");
            if (sessionStorageType != null && !storageType.equals(sessionStorageType.toString())) {
                throw new IllegalStateException("存储类型与分片会话不匹配");
            }

            String targetBucket = "";
            if ("minio".equals(storageType)) {
                targetBucket = fileStorageConfig.getBucketName();
                Object sessionBucket = session.get("bucket");
                if (sessionBucket != null && !sessionBucket.toString().isBlank()
                        && !targetBucket.equals(sessionBucket.toString())) {
                    throw new IllegalStateException("存储位置与分片会话不匹配");
                }
            }

            long[] partSizes = new long[totalChunks];
            long totalSize = 0L;
            for (int i = 0; i < totalChunks; i++) {
                Object partSizeObj = session.get("part:" + i);
                if (partSizeObj == null) {
                    throw new IllegalStateException("分片不完整，缺少分片索引: " + i);
                }
                long partSize = Long.parseLong(partSizeObj.toString());
                if (partSize < 0) {
                    throw new IllegalStateException("非法的分片大小: index=" + i);
                }
                partSizes[i] = partSize;
                totalSize = Math.addExact(totalSize, partSize);
            }

            if ("local".equals(storageType)) {
                for (int i = 0; i < totalChunks; i++) {
                    Path partPath = resolveLocalChunkPartPath(fileId, i);
                    if (!Files.isRegularFile(partPath)) {
                        throw new IllegalStateException("本地分片文件缺失: index=" + i);
                    }
                    long actualDiskSize = Files.size(partPath);
                    if (actualDiskSize != partSizes[i]) {
                        throw new IllegalStateException("本地分片大小不匹配: index=" + i);
                    }
                }
            }

            String fileExtension = FileUtils.getFileExtension(fileName);
            String storageFileName = fileId + (fileExtension != null && !fileExtension.isBlank() ? "." + fileExtension : "");
            String contentType = FileUtils.getContentType(fileName);

            if ("local".equals(storageType)) {
                mergeLocalChunksZeroCopy(fileId, totalChunks, totalSize, storageFileName);
            } else if ("minio".equals(storageType)) {
                mergeMinioChunksStreaming(targetBucket, fileId, totalChunks, partSizes, totalSize, storageFileName, contentType);
            } else {
                throw new IllegalStateException("不支持的存储类型: " + storageType);
            }

            FileMetadata fileMetadata = new FileMetadata();
            fileMetadata.setFileId(fileId);
            fileMetadata.setFileName(fileName);
            fileMetadata.setOriginalFileName(fileName);
            fileMetadata.setFilePath("local".equals(storageType) ? fileStorageConfig.getLocalPath() : "minio:" + targetBucket);
            fileMetadata.setFileType(contentType);
            fileMetadata.setFileSize(totalSize);
            fileMetadata.setStorageType(storageType);
            fileMetadata.setBucketName("minio".equals(storageType) ? targetBucket : fileStorageConfig.getBucketName());
            fileMetadata.setObjectKey(storageFileName);
            fileMetadata.setCreateBy("system");

            saveMetadataOrCompensate(fileMetadata, storageType, targetBucket, storageFileName);
            cleanupChunkSessionArtifacts(storageType, targetBucket, fileId, totalChunks);

            log.info("分片流式合并完成, totalChunks={}, totalBytes={}", totalChunks, totalSize);
            return fileId;
        } catch (Exception e) {
            log.error("分片合并处理失败");
            throw new RuntimeException("分片合并失败: " + e.getMessage(), e);
        }
    }

    /**
     * 定时清理超过保留期（默认 24h）未合并的孤儿分片与过期会话。
     */
    @Scheduled(fixedDelay = 3600000)
    public void cleanupExpiredChunks() {
        cleanupExpiredChunks(Instant.now().minus(Duration.ofHours(effectiveExpireHours())));
    }

    public void cleanupExpiredChunks(Instant cutoff) {
        if (cutoff == null) {
            return;
        }
        int cleanedSessions = 0;
        long cutoffMillis = cutoff.toEpochMilli();

        if (stringRedisTemplate != null) {
            try {
                Set<String> expiredMembers = stringRedisTemplate.opsForZSet()
                        .rangeByScore(CHUNK_INDEX_KEY, Double.NEGATIVE_INFINITY, cutoffMillis);
                if (expiredMembers != null) {
                    for (String member : expiredMembers) {
                        if (cleanupIndexedChunkMember(member, cutoffMillis)) {
                            cleanedSessions++;
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("基于Redis索引清理过期分片时发生异常");
            }
        }

        String storageType = fileStorageConfig != null ? fileStorageConfig.getStorageType() : null;
        if ("local".equals(storageType)) {
            cleanedSessions += sweepLocalOrphanChunkDirectories(cutoff, cutoffMillis);
        } else if ("minio".equals(storageType)) {
            cleanedSessions += sweepMinioOrphanChunkObjects(cutoff, cutoffMillis);
        }

        if (cleanedSessions > 0) {
            log.info("定时清理过期分片完成, cleanedCount={}", cleanedSessions);
        }
    }

    @Override
    public byte[] download(String fileId) {
        try {
            assertMinioBucketAccess();
            FileMetadata fileMetadata;
            String storageFileName = null;

            try {
                fileMetadata = fileMetadataService.getMetadata(fileId);
                if (fileMetadata != null) {
                    storageFileName = fileMetadata.getObjectKey();
                }
            } catch (Exception e) {
                log.warn("查询文件元数据异常，尝试按扩展名降级读取");
                String[] extensions = {"", ".docx", ".pdf", ".txt", ".jpg", ".png", ".jpeg"};
                for (String ext : extensions) {
                    try {
                        String tempFileName = fileId + ext;
                        try (InputStream inputStream = minioClient.getObject(
                                GetObjectArgs.builder()
                                        .bucket(fileStorageConfig.getBucketName())
                                        .object(tempFileName)
                                        .build()
                        )) {
                            return FileUtils.toByteArray(inputStream);
                        }
                    } catch (Exception ex) {
                        log.debug("尝试候选扩展名读取未命中");
                    }
                }
                throw new RuntimeException("文件不存在: " + fileId);
            }

            if (storageFileName == null) {
                storageFileName = fileId;
            }

            if ("local".equals(fileStorageConfig.getStorageType())) {
                Path storagePath = Paths.get(fileStorageConfig.getLocalPath(), storageFileName);
                return Files.readAllBytes(storagePath);
            } else if ("minio".equals(fileStorageConfig.getStorageType())) {
                try (InputStream inputStream = minioClient.getObject(
                        GetObjectArgs.builder()
                                .bucket(fileStorageConfig.getBucketName())
                                .object(storageFileName)
                                .build()
                )) {
                    return FileUtils.toByteArray(inputStream);
                }
            }

            throw new RuntimeException("不支持的存储类型: " + fileStorageConfig.getStorageType());
        } catch (Exception e) {
            log.error("文件下载处理失败");
            throw new RuntimeException("文件下载失败: " + e.getMessage(), e);
        }
    }

    @Override
    public void delete(String fileId) {
        try {
            assertMinioBucketAccess();
            FileMetadata fileMetadata;
            String storageFileName = null;

            try {
                fileMetadata = fileMetadataService.getMetadata(fileId);
                if (fileMetadata != null) {
                    storageFileName = fileMetadata.getObjectKey();
                } else {
                    log.debug("数据库中未找到文件元数据记录");
                }
            } catch (Exception e) {
                log.warn("查询元数据异常，尝试按候选扩展名清理存储对象");
                String[] extensions = {".docx", ".pdf", ".txt", ".jpg", ".png", ".jpeg", ""};
                boolean deleted = false;
                for (String ext : extensions) {
                    try {
                        String tempFileName = fileId + ext;
                        minioClient.removeObject(
                                RemoveObjectArgs.builder()
                                        .bucket(fileStorageConfig.getBucketName())
                                        .object(tempFileName)
                                        .build()
                        );
                        deleted = true;
                    } catch (Exception ex) {
                        log.debug("尝试候选扩展名删除未命中");
                    }
                }
                if (deleted) {
                    return;
                }
                throw new RuntimeException("文件不存在: " + fileId);
            }

            if (storageFileName != null) {
                if ("minio".equals(fileStorageConfig.getStorageType())) {
                    try {
                        minioClient.removeObject(
                                RemoveObjectArgs.builder()
                                        .bucket(fileStorageConfig.getBucketName())
                                        .object(storageFileName)
                                        .build()
                        );
                    } catch (Exception e) {
                        log.error("删除MinIO存储对象失败");
                        throw new RuntimeException("文件删除失败: " + e.getMessage(), e);
                    }
                } else if ("local".equals(fileStorageConfig.getStorageType())) {
                    try {
                        Path storagePath = Paths.get(fileStorageConfig.getLocalPath(), storageFileName);
                        Files.deleteIfExists(storagePath);
                    } catch (Exception e) {
                        log.error("删除本地存储文件失败");
                        throw new RuntimeException("文件删除失败: " + e.getMessage(), e);
                    }
                } else {
                    throw new RuntimeException("不支持的存储类型: " + fileStorageConfig.getStorageType());
                }
            } else {
                String[] extensions = {".txt", ".docx", ".pdf", ".jpg", ".png", ".jpeg", ""};
                boolean deleted = false;
                for (String ext : extensions) {
                    String tempFileName = fileId + ext;
                    try {
                        if ("minio".equals(fileStorageConfig.getStorageType())) {
                            minioClient.removeObject(
                                    RemoveObjectArgs.builder()
                                            .bucket(fileStorageConfig.getBucketName())
                                            .object(tempFileName)
                                            .build()
                            );
                        } else if ("local".equals(fileStorageConfig.getStorageType())) {
                            Path storagePath = Paths.get(fileStorageConfig.getLocalPath(), tempFileName);
                            Files.deleteIfExists(storagePath);
                        }
                        deleted = true;
                        break;
                    } catch (Exception ex) {
                        log.debug("按候选扩展名删除未命中");
                    }
                }
                if (!deleted) {
                    throw new RuntimeException("文件不存在: " + fileId);
                }
            }

            try {
                fileMetadataService.deleteMetadata(fileId);
            } catch (Exception e) {
                log.warn("删除文件元数据记录失败");
            }
        } catch (Exception e) {
            log.error("文件删除处理失败");
            throw new RuntimeException("文件删除失败: " + e.getMessage(), e);
        }
    }

    @Override
    public void rename(String fileId, String newName) {
        try {
            assertMinioBucketAccess();
            FileMetadata fileMetadata = null;
            String storageFileName = null;

            try {
                fileMetadata = fileMetadataService.getMetadata(fileId);
                if (fileMetadata != null) {
                    storageFileName = fileMetadata.getObjectKey();
                }
            } catch (Exception e) {
                log.warn("重命名时查询文件元数据失败");
            }

            if (storageFileName == null) {
                int dotIndex = fileId.lastIndexOf('.');
                storageFileName = dotIndex > 0 ? fileId.substring(0, dotIndex) : fileId;
            }

            String oldFileName = storageFileName;
            String newStorageFileName = newName;

            if ("local".equals(fileStorageConfig.getStorageType())) {
                Path oldPath = Paths.get(fileStorageConfig.getLocalPath(), oldFileName);
                Path newPath = Paths.get(fileStorageConfig.getLocalPath(), newStorageFileName);
                Files.move(oldPath, newPath);
            } else if ("minio".equals(fileStorageConfig.getStorageType())) {
                try {
                    String[] extensions = {"", ".txt", ".docx", ".pdf", ".jpg", ".png", ".jpeg"};
                    String foundOldFileName = null;

                    for (String ext : extensions) {
                        try {
                            String tempOldFileName = oldFileName + ext;
                            minioClient.statObject(
                                    StatObjectArgs.builder()
                                            .bucket(fileStorageConfig.getBucketName())
                                            .object(tempOldFileName)
                                            .build()
                            );
                            foundOldFileName = tempOldFileName;
                            break;
                        } catch (Exception ignored) {
                            // Try next candidate extension
                        }
                    }

                    if (foundOldFileName != null) {
                        minioClient.copyObject(
                                CopyObjectArgs.builder()
                                        .bucket(fileStorageConfig.getBucketName())
                                        .object(newStorageFileName)
                                        .source(
                                                CopySource.builder()
                                                        .bucket(fileStorageConfig.getBucketName())
                                                        .object(foundOldFileName)
                                                        .build()
                                        )
                                        .build()
                        );
                        minioClient.removeObject(
                                RemoveObjectArgs.builder()
                                        .bucket(fileStorageConfig.getBucketName())
                                        .object(foundOldFileName)
                                        .build()
                        );
                        log.info("MinIO文件重命名完成");
                    } else {
                        log.warn("MinIO重命名未定位到源文件");
                    }
                } catch (Exception e) {
                    log.warn("MinIO重命名复制阶段异常");
                }
            }

            try {
                if (fileMetadata != null) {
                    fileMetadata.setFileName(newName);
                    fileMetadata.setOriginalFileName(newName);
                    fileMetadata.setObjectKey(newStorageFileName);
                    fileMetadataService.updateMetadata(fileMetadata);
                }
            } catch (Exception e) {
                log.warn("重命名后更新文件元数据失败");
            }
        } catch (Exception e) {
            log.error("文件重命名处理失败");
            throw new RuntimeException("文件重命名失败: " + e.getMessage(), e);
        }
    }

    @Override
    public void move(String fileId, String targetPath) {
        try {
            assertMinioBucketAccess();
            FileMetadata fileMetadata = null;
            String storageFileName = null;

            try {
                fileMetadata = fileMetadataService.getMetadata(fileId);
                if (fileMetadata != null) {
                    storageFileName = fileMetadata.getObjectKey();
                } else {
                    log.debug("移动文件时未找到元数据记录");
                }
            } catch (Exception e) {
                log.warn("移动文件时查询元数据异常");
                storageFileName = fileId;
            }

            if (storageFileName == null) {
                storageFileName = fileId;
            }

            if ("local".equals(fileStorageConfig.getStorageType())) {
                Path oldPath = Paths.get(fileStorageConfig.getLocalPath(), storageFileName);
                Path newPath = Paths.get(targetPath, storageFileName);
                Files.createDirectories(newPath.getParent());
                Files.move(oldPath, newPath);
            } else if ("minio".equals(fileStorageConfig.getStorageType())) {
                try {
                    String[] extensions = {"", ".txt", ".docx", ".pdf", ".jpg", ".png", ".jpeg"};
                    String foundStorageFileName = null;

                    for (String ext : extensions) {
                        try {
                            String tempFileName = storageFileName + ext;
                            minioClient.statObject(
                                    StatObjectArgs.builder()
                                            .bucket(fileStorageConfig.getBucketName())
                                            .object(tempFileName)
                                            .build()
                            );
                            foundStorageFileName = tempFileName;
                            break;
                        } catch (Exception ignored) {
                            // Try next candidate extension
                        }
                    }

                    if (foundStorageFileName != null) {
                        String newStoragePath = targetPath + "/" + foundStorageFileName;
                        if (newStoragePath.startsWith("/")) {
                            newStoragePath = newStoragePath.substring(1);
                        }

                        minioClient.copyObject(
                                CopyObjectArgs.builder()
                                        .bucket(fileStorageConfig.getBucketName())
                                        .object(newStoragePath)
                                        .source(
                                                CopySource.builder()
                                                        .bucket(fileStorageConfig.getBucketName())
                                                        .object(foundStorageFileName)
                                                        .build()
                                        )
                                        .build()
                        );
                        minioClient.removeObject(
                                RemoveObjectArgs.builder()
                                        .bucket(fileStorageConfig.getBucketName())
                                        .object(foundStorageFileName)
                                        .build()
                        );
                        log.info("MinIO文件移动完成");
                    } else {
                        throw new RuntimeException("文件不存在: " + storageFileName);
                    }
                } catch (Exception e) {
                    throw new RuntimeException("MinIO文件移动失败: " + e.getMessage(), e);
                }
            }

            try {
                if (fileMetadata != null) {
                    fileMetadata.setFilePath(targetPath);
                    fileMetadataService.updateMetadata(fileMetadata);
                }
            } catch (Exception e) {
                log.warn("移动文件后更新元数据失败");
            }
        } catch (Exception e) {
            log.error("文件移动处理失败");
            throw new RuntimeException("文件移动失败: " + e.getMessage(), e);
        }
    }

    @Override
    public String copy(String fileId, String targetPath) {
        try {
            assertMinioBucketAccess();
            FileMetadata fileMetadata = null;
            String storageFileName = null;
            String fileName = "copy_" + fileId + ".txt";

            try {
                fileMetadata = fileMetadataService.getMetadata(fileId);
                if (fileMetadata != null) {
                    storageFileName = fileMetadata.getObjectKey();
                    fileName = fileMetadata.getFileName();
                } else {
                    log.debug("复制文件时未找到源元数据记录");
                }
            } catch (Exception e) {
                log.warn("复制文件时查询源元数据异常");
                storageFileName = fileId;
            }

            if (storageFileName == null) {
                storageFileName = fileId;
            }

            String newFileId = UUID.randomUUID().toString();
            String newFileExtension = FileUtils.getFileExtension(fileName);
            String newStorageFileName = newFileId + (newFileExtension != null ? "." + newFileExtension : ".txt");
            String storageType = fileStorageConfig.getStorageType();
            String targetBucket = "minio".equals(storageType) ? fileStorageConfig.getBucketName() : null;
            String copiedLocator = newStorageFileName;
            Path copiedLocalPath = null;

            if ("local".equals(storageType)) {
                Path oldPath = Paths.get(fileStorageConfig.getLocalPath(), storageFileName);
                copiedLocalPath = Paths.get(targetPath, newStorageFileName);
                Files.createDirectories(copiedLocalPath.getParent());
                Files.copy(oldPath, copiedLocalPath);
            } else if ("minio".equals(storageType)) {
                try {
                    String[] extensions = {"", ".txt", ".docx", ".pdf", ".jpg", ".png", ".jpeg"};
                    String foundStorageFileName = null;

                    for (String ext : extensions) {
                        try {
                            String tempFileName = storageFileName + ext;
                            minioClient.statObject(
                                    StatObjectArgs.builder()
                                            .bucket(targetBucket)
                                            .object(tempFileName)
                                            .build()
                            );
                            foundStorageFileName = tempFileName;
                            break;
                        } catch (Exception ignored) {
                            // Try next candidate extension
                        }
                    }

                    if (foundStorageFileName != null) {
                        String newStoragePath = targetPath + "/" + newStorageFileName;
                        if (newStoragePath.startsWith("/")) {
                            newStoragePath = newStoragePath.substring(1);
                        }
                        copiedLocator = newStoragePath;

                        minioClient.copyObject(
                                CopyObjectArgs.builder()
                                        .bucket(targetBucket)
                                        .object(newStoragePath)
                                        .source(
                                                CopySource.builder()
                                                        .bucket(targetBucket)
                                                        .object(foundStorageFileName)
                                                        .build()
                                        )
                                        .build()
                        );
                        log.info("MinIO文件复制完成");
                    } else {
                        throw new RuntimeException("文件不存在: " + storageFileName);
                    }
                } catch (Exception e) {
                    throw new RuntimeException("MinIO文件复制失败: " + e.getMessage(), e);
                }
            }

            if (fileMetadata != null) {
                FileMetadata newFileMetadata = new FileMetadata();
                newFileMetadata.setFileId(newFileId);
                newFileMetadata.setFileName(fileName);
                newFileMetadata.setOriginalFileName(fileName);
                newFileMetadata.setFilePath(targetPath);
                newFileMetadata.setFileType(fileMetadata.getFileType());
                newFileMetadata.setFileSize(fileMetadata.getFileSize());
                newFileMetadata.setStorageType(fileMetadata.getStorageType());
                newFileMetadata.setBucketName(fileMetadata.getBucketName());
                newFileMetadata.setObjectKey(copiedLocator);
                newFileMetadata.setCreateBy("system");
                try {
                    fileMetadataService.saveMetadata(newFileMetadata);
                } catch (Exception dbEx) {
                    if ("local".equals(storageType) && copiedLocalPath != null) {
                        try {
                            Files.deleteIfExists(copiedLocalPath);
                        } catch (Exception ignored) {
                            log.warn("复制失败后清理本地副本异常");
                        }
                    } else if ("minio".equals(storageType)) {
                        compensateDeleteStoredObject(storageType, targetBucket, copiedLocator);
                    }
                    throw new IllegalStateException("复制文件元数据保存失败，已回滚副本对象", dbEx);
                }
            }

            return newFileId;
        } catch (Exception e) {
            log.error("文件复制处理失败");
            throw new RuntimeException("文件复制失败: " + e.getMessage(), e);
        }
    }

    private void mergeLocalChunksZeroCopy(String fileId, int totalChunks, long expectedTotalSize, String storageFileName)
            throws IOException {
        Path storagePath = resolveSafeLocalTarget(storageFileName);
        Files.createDirectories(storagePath.getParent());
        long mergedBytes = 0L;
        boolean completed = false;
        try (FileChannel outChannel = FileChannel.open(
                storagePath,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE)) {
            for (int i = 0; i < totalChunks; i++) {
                Path partPath = resolveLocalChunkPartPath(fileId, i);
                try (FileChannel inChannel = FileChannel.open(partPath, StandardOpenOption.READ)) {
                    long partSize = inChannel.size();
                    long position = 0L;
                    while (position < partSize) {
                        long transferred = inChannel.transferTo(position, partSize - position, outChannel);
                        if (transferred > 0) {
                            position += transferred;
                        } else {
                            ByteBuffer fallbackBuffer = ByteBuffer.allocate(STREAM_BUFFER_SIZE);
                            int read = inChannel.read(fallbackBuffer, position);
                            if (read < 0) {
                                break;
                            }
                            fallbackBuffer.flip();
                            while (fallbackBuffer.hasRemaining()) {
                                outChannel.write(fallbackBuffer);
                            }
                            position += read;
                        }
                    }
                    mergedBytes += position;
                }
            }
            if (mergedBytes != expectedTotalSize) {
                throw new IOException("本地分片合并后总字节数不一致");
            }
            completed = true;
        } finally {
            if (!completed) {
                try {
                    Files.deleteIfExists(storagePath);
                } catch (IOException ignored) {
                    log.warn("清理未完成的本地合并目标文件异常");
                }
            }
        }
    }

    private void mergeMinioChunksStreaming(
            String targetBucket,
            String fileId,
            int totalChunks,
            long[] partSizes,
            long totalSize,
            String storageFileName,
            String contentType
    ) throws Exception {
        ensureBucketExists(targetBucket);
        if (shouldUseServerSideCompose(partSizes, totalSize)) {
            List<ComposeSource> sources = new ArrayList<>(totalChunks);
            for (int i = 0; i < totalChunks; i++) {
                sources.add(ComposeSource.builder()
                        .bucket(targetBucket)
                        .object(minioChunkLocator(fileId, i))
                        .build());
            }
            minioClient.composeObject(
                    ComposeObjectArgs.builder()
                            .bucket(targetBucket)
                            .object(storageFileName)
                            .sources(sources)
                            .headers(Map.of("Content-Type", contentType))
                            .build()
            );
            log.info("MinIO服务端composeObject原地合并成功, totalChunks={}", totalChunks);
        } else {
            try (InputStream mergedStream = new BufferedInputStream(
                    new LazyMinioChunkInputStream(minioClient, targetBucket, fileId, partSizes),
                    STREAM_BUFFER_SIZE)) {
                minioClient.putObject(
                        PutObjectArgs.builder()
                                .bucket(targetBucket)
                                .object(storageFileName)
                                .stream(mergedStream, totalSize, -1)
                                .contentType(contentType)
                                .build()
                );
            }
            log.info("MinIO定长缓冲流式合并成功, totalChunks={}, totalBytes={}", totalChunks, totalSize);
        }
    }

    static boolean shouldUseServerSideCompose(long[] partSizes, long totalSize) {
        if (partSizes == null || partSizes.length == 0 || totalSize <= 0) {
            return false;
        }
        if (partSizes.length == 1) {
            return partSizes[0] >= MIN_COMPOSE_PART_SIZE;
        }
        for (int i = 0; i < partSizes.length - 1; i++) {
            if (partSizes[i] < MIN_COMPOSE_PART_SIZE) {
                return false;
            }
        }
        return true;
    }

    private void saveMetadataOrCompensate(
            FileMetadata metadata,
            String storageType,
            String targetBucket,
            String storageLocator
    ) {
        try {
            fileMetadataService.saveMetadata(metadata);
        } catch (Exception dbEx) {
            compensateDeleteStoredObject(storageType, targetBucket, storageLocator);
            log.error("文件元数据保存失败，已执行存储层对象补偿删除");
            throw new IllegalStateException("文件元数据保存失败，已回滚存储对象", dbEx);
        }
    }

    private void compensateDeleteStoredObject(String storageType, String targetBucket, String storageLocator) {
        try {
            if ("local".equals(storageType)) {
                Files.deleteIfExists(resolveSafeLocalTarget(storageLocator));
            } else if ("minio".equals(storageType)) {
                minioClient.removeObject(
                        RemoveObjectArgs.builder()
                                .bucket(targetBucket)
                                .object(storageLocator)
                                .build()
                );
            }
        } catch (Exception compEx) {
            log.error("元数据保存失败后执行存储对象补偿清理异常");
        }
    }

    private void cleanupChunkSessionArtifacts(String storageType, String targetBucket, String fileId, int totalChunks) {
        if ("local".equals(storageType)) {
            deleteLocalChunkDirectoryQuietly(fileId);
        } else if ("minio".equals(storageType)) {
            for (int i = 0; i < totalChunks; i++) {
                deleteSingleChunkQuietly(storageType, targetBucket, fileId, i);
            }
        }
        if (stringRedisTemplate != null) {
            try {
                stringRedisTemplate.delete(chunkSessionKey(fileId));
                stringRedisTemplate.opsForZSet().remove(
                        CHUNK_INDEX_KEY, chunkIndexMember(storageType, targetBucket, fileId));
            } catch (Exception e) {
                log.warn("清理Redis分片会话状态异常");
            }
        }
    }

    private boolean cleanupIndexedChunkMember(String member, long cutoffMillis) {
        if (member == null || member.isBlank()) {
            return false;
        }
        String[] segments = member.split("\\|", 3);
        if (segments.length != 3) {
            stringRedisTemplate.opsForZSet().remove(CHUNK_INDEX_KEY, member);
            return false;
        }
        String indexedStorageType = segments[0];
        String indexedBucket = segments[1];
        String fileId = segments[2];
        if (!isValidChunkFileId(fileId)) {
            stringRedisTemplate.opsForZSet().remove(CHUNK_INDEX_KEY, member);
            return false;
        }

        String sessionKey = chunkSessionKey(fileId);
        Map<Object, Object> session = stringRedisTemplate.opsForHash().entries(sessionKey);
        if (session != null && !session.isEmpty()) {
            Object createdAtObj = session.get("createdAt");
            if (createdAtObj != null && parseLongSafe(createdAtObj.toString(), 0L) > cutoffMillis) {
                return false;
            }
            int totalChunks = parseIntSafe(session.get("totalChunks"), 0);
            if ("local".equals(indexedStorageType)) {
                deleteLocalChunkDirectoryQuietly(fileId);
            } else if ("minio".equals(indexedStorageType)) {
                deleteMinioChunkPrefixOrIndexedParts(indexedBucket, fileId, totalChunks);
            }
        } else {
            if ("local".equals(indexedStorageType)) {
                deleteLocalChunkDirectoryQuietly(fileId);
            } else if ("minio".equals(indexedStorageType)) {
                deleteMinioChunkPrefixOrIndexedParts(indexedBucket, fileId, 0);
            }
        }

        stringRedisTemplate.delete(sessionKey);
        stringRedisTemplate.opsForZSet().remove(CHUNK_INDEX_KEY, member);
        return true;
    }

    private void deleteMinioChunkPrefixOrIndexedParts(String targetBucket, String fileId, int totalChunks) {
        if (targetBucket == null || targetBucket.isBlank() || minioClient == null) {
            return;
        }
        String prefix = MINIO_CHUNK_PREFIX + fileId + "/";
        boolean listedAny = false;
        try {
            Iterable<Result<Item>> results = minioClient.listObjects(
                    ListObjectsArgs.builder()
                            .bucket(targetBucket)
                            .prefix(prefix)
                            .recursive(true)
                            .build()
            );
            if (results != null) {
                for (Result<Item> result : results) {
                    Item item = result.get();
                    if (item != null && !item.isDir()) {
                        listedAny = true;
                        minioClient.removeObject(
                                RemoveObjectArgs.builder()
                                        .bucket(targetBucket)
                                        .object(item.objectName())
                                        .build()
                        );
                    }
                }
            }
        } catch (Exception e) {
            log.warn("按前缀扫描清理MinIO过期分片异常");
        }
        if (!listedAny && totalChunks > 0) {
            for (int i = 0; i < totalChunks; i++) {
                deleteSingleChunkQuietly("minio", targetBucket, fileId, i);
            }
        }
    }

    private int sweepLocalOrphanChunkDirectories(Instant cutoff, long cutoffMillis) {
        int cleaned = 0;
        try {
            Path chunksRoot = localChunksRoot();
            if (!Files.isDirectory(chunksRoot)) {
                return 0;
            }
            List<Path> sessionDirs;
            try (Stream<Path> dirs = Files.list(chunksRoot)) {
                sessionDirs = dirs.filter(Files::isDirectory).toList();
            }
            for (Path dir : sessionDirs) {
                String fileId = dir.getFileName().toString();
                if (!isValidChunkFileId(fileId) || hasActiveChunkSession(fileId, cutoffMillis)) {
                    continue;
                }
                if (isLocalChunkDirectoryExpired(dir, cutoff)) {
                    deleteLocalChunkDirectoryQuietly(fileId);
                    removeRedisSessionQuietly("local", "", fileId);
                    cleaned++;
                }
            }
        } catch (Exception e) {
            log.warn("扫描清理本地孤儿分片目录时发生异常");
        }
        return cleaned;
    }

    private boolean isLocalChunkDirectoryExpired(Path dir, Instant cutoff) throws IOException {
        FileTime dirTime = Files.getLastModifiedTime(dir);
        List<Path> files;
        try (Stream<Path> walk = Files.list(dir)) {
            files = walk.toList();
        }
        if (files.isEmpty()) {
            return !dirTime.toInstant().isAfter(cutoff);
        }
        for (Path file : files) {
            if (Files.getLastModifiedTime(file).toInstant().isAfter(cutoff)) {
                return false;
            }
        }
        return true;
    }

    private int sweepMinioOrphanChunkObjects(Instant cutoff, long cutoffMillis) {
        if (minioClient == null || fileStorageConfig == null) {
            return 0;
        }
        String configuredBucket = fileStorageConfig.getConfiguredBucketName();
        if (configuredBucket == null || configuredBucket.isBlank()) {
            return 0;
        }
        Set<String> cleanedFileIds = new HashSet<>();
        try {
            Iterable<Result<Item>> results = minioClient.listObjects(
                    ListObjectsArgs.builder()
                            .bucket(configuredBucket)
                            .prefix(MINIO_CHUNK_PREFIX)
                            .recursive(true)
                            .build()
            );
            if (results == null) {
                return 0;
            }
            for (Result<Item> result : results) {
                Item item = result.get();
                if (item == null || item.isDir()) {
                    continue;
                }
                String locator = item.objectName();
                String fileId = extractChunkFileIdFromMinioLocator(locator);
                if (fileId == null || hasActiveChunkSession(fileId, cutoffMillis)) {
                    continue;
                }
                ZonedDateTime lastModified = item.lastModified();
                if (lastModified != null && !lastModified.toInstant().isAfter(cutoff)) {
                    minioClient.removeObject(
                            RemoveObjectArgs.builder()
                                    .bucket(configuredBucket)
                                    .object(locator)
                                    .build()
                    );
                    cleanedFileIds.add(fileId);
                }
            }
            for (String fileId : cleanedFileIds) {
                removeRedisSessionQuietly("minio", configuredBucket, fileId);
            }
        } catch (Exception e) {
            log.warn("扫描清理MinIO孤儿分片对象时发生异常");
        }
        return cleanedFileIds.size();
    }

    private boolean hasActiveChunkSession(String fileId, long cutoffMillis) {
        if (stringRedisTemplate == null) {
            return false;
        }
        try {
            Object createdAt = stringRedisTemplate.opsForHash().get(chunkSessionKey(fileId), "createdAt");
            return createdAt != null && parseLongSafe(createdAt.toString(), 0L) > cutoffMillis;
        } catch (Exception e) {
            return false;
        }
    }

    private void removeRedisSessionQuietly(String storageType, String targetBucket, String fileId) {
        if (stringRedisTemplate == null) {
            return;
        }
        try {
            stringRedisTemplate.delete(chunkSessionKey(fileId));
            stringRedisTemplate.opsForZSet().remove(
                    CHUNK_INDEX_KEY, chunkIndexMember(storageType, targetBucket, fileId));
        } catch (Exception ignored) {
            // Best-effort cleanup
        }
    }

    private void deleteSingleChunkQuietly(String storageType, String targetBucket, String fileId, int chunkIndex) {
        try {
            if ("local".equals(storageType)) {
                Files.deleteIfExists(resolveLocalChunkPartPath(fileId, chunkIndex));
            } else if ("minio".equals(storageType)) {
                minioClient.removeObject(
                        RemoveObjectArgs.builder()
                                .bucket(targetBucket)
                                .object(minioChunkLocator(fileId, chunkIndex))
                                .build()
                );
            }
        } catch (Exception ignored) {
            log.warn("清理单个临时分片失败, chunkIndex={}", chunkIndex);
        }
    }

    private void deleteLocalChunkDirectoryQuietly(String fileId) {
        try {
            Path sessionDir = resolveLocalChunkSessionDir(fileId);
            if (!Files.exists(sessionDir)) {
                return;
            }
            List<Path> children;
            try (Stream<Path> stream = Files.walk(sessionDir)) {
                children = stream.sorted(java.util.Comparator.reverseOrder()).toList();
            }
            for (Path path : children) {
                Files.deleteIfExists(path);
            }
        } catch (Exception ignored) {
            log.warn("清理本地临时分片目录失败");
        }
    }

    private static long copyStream(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[STREAM_BUFFER_SIZE];
        long total = 0L;
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
            total += read;
        }
        out.flush();
        return total;
    }

    private Path localStorageRoot() {
        return Paths.get(fileStorageConfig.getLocalPath()).toAbsolutePath().normalize();
    }

    private Path localChunksRoot() {
        return localStorageRoot().resolve(LOCAL_CHUNK_DIR_NAME).normalize();
    }

    private Path resolveSafeLocalTarget(String relativeFileName) {
        if (relativeFileName == null || relativeFileName.isBlank()
                || relativeFileName.contains("..")
                || relativeFileName.contains("/")
                || relativeFileName.contains("\\")) {
            throw new IllegalArgumentException("非法的存储目标文件名");
        }
        Path root = localStorageRoot();
        Path target = root.resolve(relativeFileName).normalize();
        if (!target.startsWith(root)) {
            throw new IllegalArgumentException("存储路径越界");
        }
        return target;
    }

    private Path resolveLocalChunkSessionDir(String fileId) {
        validateChunkFileId(fileId);
        Path chunksRoot = localChunksRoot();
        Path sessionDir = chunksRoot.resolve(fileId).normalize();
        if (!sessionDir.startsWith(chunksRoot) || sessionDir.equals(chunksRoot)) {
            throw new IllegalArgumentException("分片目录路径越界");
        }
        return sessionDir;
    }

    private Path resolveLocalChunkPartPath(String fileId, int chunkIndex) {
        Path sessionDir = resolveLocalChunkSessionDir(fileId);
        Path partPath = sessionDir.resolve("part-" + chunkIndex).normalize();
        if (!partPath.startsWith(sessionDir)) {
            throw new IllegalArgumentException("分片文件路径越界");
        }
        return partPath;
    }

    static String minioChunkLocator(String fileId, int chunkIndex) {
        validateChunkFileId(fileId);
        return MINIO_CHUNK_PREFIX + fileId + "/part-" + chunkIndex;
    }

    private static String extractChunkFileIdFromMinioLocator(String locator) {
        if (locator == null || !locator.startsWith(MINIO_CHUNK_PREFIX)) {
            return null;
        }
        String remainder = locator.substring(MINIO_CHUNK_PREFIX.length());
        int slashIdx = remainder.indexOf('/');
        if (slashIdx <= 0) {
            return null;
        }
        String candidate = remainder.substring(0, slashIdx);
        return isValidChunkFileId(candidate) ? candidate : null;
    }

    static void validateChunkFileId(String fileId) {
        if (!isValidChunkFileId(fileId)) {
            throw new IllegalArgumentException("非法的分片fileId");
        }
    }

    private static boolean isValidChunkFileId(String fileId) {
        return fileId != null
                && !fileId.isBlank()
                && !fileId.contains("..")
                && !fileId.contains("/")
                && !fileId.contains("\\")
                && SAFE_CHUNK_FILE_ID.matcher(fileId).matches();
    }

    private static String chunkSessionKey(String fileId) {
        return CHUNK_SESSION_KEY_PREFIX + fileId;
    }

    private static String chunkIndexMember(String storageType, String targetBucket, String fileId) {
        return storageType + "|" + (targetBucket != null ? targetBucket : "") + "|" + fileId;
    }

    private StringRedisTemplate requireChunkRedis() {
        if (stringRedisTemplate == null) {
            throw new IllegalStateException("Redis分片会话服务不可用");
        }
        return stringRedisTemplate;
    }

    private long effectiveExpireHours() {
        return chunkExpireHours > 0 ? chunkExpireHours : 24L;
    }

    private static long parseLongSafe(String value, long fallback) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static int parseIntSafe(Object value, int fallback) {
        if (value == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.toString());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private void ensureBucketExists(String targetBucket) throws Exception {
        boolean exists = minioClient.bucketExists(BucketExistsArgs.builder().bucket(targetBucket).build());
        if (!exists) {
            minioClient.makeBucket(MakeBucketArgs.builder().bucket(targetBucket).build());
        }
    }

    private void assertMinioBucketAccess() {
        if ("minio".equals(fileStorageConfig.getStorageType())) {
            bucketPermissionService.assertCanAccess(fileStorageConfig.getBucketName());
        }
    }

    private static final class CountingInputStream extends FilterInputStream {
        private long count;

        private CountingInputStream(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b != -1) {
                count++;
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) {
                count += n;
            }
            return n;
        }

        long getCount() {
            return count;
        }
    }

    /**
     * 按需惰性打开每个 MinIO 分片对象的顺序输入流，任一时刻仅持有单个分片连接，堆内存占用恒定 O(1)。
     */
    private static final class LazyMinioChunkInputStream extends InputStream {
        private final MinioClient minioClient;
        private final String targetBucket;
        private final String fileId;
        private final long[] expectedPartSizes;

        private int nextPartIndex;
        private InputStream currentStream;
        private long currentPartBytesRead;
        private boolean closed;

        private LazyMinioChunkInputStream(
                MinioClient minioClient,
                String targetBucket,
                String fileId,
                long[] expectedPartSizes
        ) {
            this.minioClient = minioClient;
            this.targetBucket = targetBucket;
            this.fileId = fileId;
            this.expectedPartSizes = expectedPartSizes;
        }

        @Override
        public int read() throws IOException {
            byte[] single = new byte[1];
            int n = read(single, 0, 1);
            return n == -1 ? -1 : (single[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (closed) {
                throw new IOException("分片合并流已关闭");
            }
            if (b == null) {
                throw new NullPointerException("buffer is null");
            }
            if (off < 0 || len < 0 || len > b.length - off) {
                throw new IndexOutOfBoundsException();
            }
            if (len == 0) {
                return 0;
            }

            while (true) {
                if (currentStream == null) {
                    if (nextPartIndex >= expectedPartSizes.length) {
                        return -1;
                    }
                    openNextPartStream();
                }

                int read = currentStream.read(b, off, len);
                if (read > 0) {
                    currentPartBytesRead += read;
                    int activeIndex = nextPartIndex - 1;
                    if (currentPartBytesRead > expectedPartSizes[activeIndex]) {
                        closeCurrentStream();
                        throw new IOException("分片实际读取字节超出预期: index=" + activeIndex);
                    }
                    return read;
                }
                if (read == -1) {
                    int finishedIndex = nextPartIndex - 1;
                    long actualBytes = currentPartBytesRead;
                    closeCurrentStream();
                    if (actualBytes != expectedPartSizes[finishedIndex]) {
                        throw new IOException("分片实际读取字节少于预期: index=" + finishedIndex);
                    }
                }
            }
        }

        private void openNextPartStream() throws IOException {
            int partIndex = nextPartIndex;
            try {
                currentStream = minioClient.getObject(
                        GetObjectArgs.builder()
                                .bucket(targetBucket)
                                .object(minioChunkLocator(fileId, partIndex))
                                .build()
                );
                currentPartBytesRead = 0L;
                nextPartIndex++;
            } catch (Exception e) {
                throw new IOException("打开MinIO分片流失败: index=" + partIndex, e);
            }
        }

        private void closeCurrentStream() throws IOException {
            if (currentStream != null) {
                InputStream toClose = currentStream;
                currentStream = null;
                toClose.close();
            }
        }

        @Override
        public void close() throws IOException {
            if (!closed) {
                closed = true;
                closeCurrentStream();
            }
        }
    }
}
