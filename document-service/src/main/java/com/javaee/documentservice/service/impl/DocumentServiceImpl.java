package com.javaee.documentservice.service.impl;

import com.javaee.common.exception.BusinessException;
import com.javaee.documentservice.client.FileServiceClient;
import com.javaee.documentservice.dto.DocumentCreateDTO;
import com.javaee.documentservice.dto.DocumentQueryDTO;
import com.javaee.documentservice.dto.DocumentUpdateDTO;
import com.javaee.documentservice.entity.Document;
import com.javaee.documentservice.entity.DocumentVersion;
import com.javaee.documentservice.mapper.DocumentMapper;
import com.javaee.documentservice.mapper.DocumentVersionMapper;
import com.javaee.documentservice.service.DocumentAccessService;
import com.javaee.documentservice.service.DocumentContentService;
import com.javaee.documentservice.service.DocumentService;
import com.javaee.documentservice.service.DocumentVersionConflict;
import org.springframework.transaction.annotation.Isolation;
import java.nio.charset.StandardCharsets;
import com.javaee.documentservice.util.DocumentParserUtil;
import com.javaee.documentservice.vo.DocumentVO;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 文档服务实现类
 * 实现文档的CRUD操作和版本控制功能
 * MySQL 保存版本快照及当前版本号。
 */
@Service
public class DocumentServiceImpl implements DocumentService {

    private static final Logger log = LoggerFactory.getLogger(DocumentServiceImpl.class);

    @Autowired
    private DocumentMapper documentMapper;

    @Autowired
    private DocumentVersionMapper documentVersionMapper;

    @Autowired
    private DocumentContentService documentContentService;

    @Autowired
    private DocumentAccessService documentAccessService;

    @Autowired
    private FileServiceClient fileServiceClient;

    @Autowired
    private ObjectMapper objectMapper;

    private static final int MAX_CONTENT_BYTES = 1024 * 1024;

    @Override
    @Transactional
    public DocumentVO create(DocumentCreateDTO dto, Long userId) {
        validateTitle(dto.getTitle());
        validateText(dto.getCategory(), 50, "category");
        String content = "";
        String importStatus = "NONE";
        validateText(dto.getFileId(), 64, "fileId");
        if (dto.getFileId() != null && !dto.getFileId().isBlank()) {
            try {
                String name = fileServiceClient.getFileName(dto.getFileId()).getBody();
                byte[] bytes = fileServiceClient.downloadFile(dto.getFileId()).getBody();
                if (name == null || name.isBlank() || bytes == null) {
                    throw new IllegalStateException("文件服务未返回文件名或文件内容");
                }
                content = DocumentParserUtil.parseDocument(bytes, name);
                importStatus = "SUCCESS";
            } catch (Exception e) {
                log.warn("文件导入失败: fileId={}", dto.getFileId(), e);
                importStatus = "FAILED";
            }
        }
        validateContent(content);
        Document doc = new Document();
        doc.setTitle(dto.getTitle());
        doc.setFileId(dto.getFileId());
        doc.setCategory(dto.getCategory());
        doc.setTags(convertListToJson(dto.getTags()));
        doc.setUserId(userId);
        doc.setBucketName(documentContentService.getBucketName(userId));
        doc.setStatus("active");
        doc.setVersion(1);
        doc.setCreatedBy(userId.toString());
        doc.setCreateTime(LocalDateTime.now());
        doc.setUpdateTime(doc.getCreateTime());
        doc.setSummary(summary(content));
        doc.setKeywords("[]");
        documentMapper.insert(doc);
        documentAccessService.grantOwnerAccess(doc.getId(), doc.getBucketName(), userId);
        saveVersion(doc, "初始版本", content, userId, null);
        DocumentVO result = withContent(doc, content);
        result.setImportStatus(importStatus);
        return result;
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public DocumentVO update(String id, DocumentUpdateDTO dto, Long userId) {
        Document doc = editableBase(id, dto.getBaseVersion(), userId);
        if (dto.getTitle() == null && dto.getContent() == null
                && dto.getCategory() == null && dto.getTags() == null) {
            throw new BusinessException(400, "没有可保存的修改");
        }
        DocumentVersion base = currentSnapshot(doc);
        String content = base.getContent();
        if (dto.getContent() != null) {
            content = dto.getContent();
            validateContent(content);
            doc.setSummary(summary(content));
            if (!content.equals(base.getContent())) {
                doc.setKeywords("[]");
            }
        }
        if (dto.getTitle() != null) {
            validateTitle(dto.getTitle());
            doc.setTitle(dto.getTitle());
        }
        if (dto.getCategory() != null) {
            validateText(dto.getCategory(), 50, "category");
            doc.setCategory(dto.getCategory());
        }
        if (dto.getTags() != null) {
            doc.setTags(convertListToJson(dto.getTags()));
        }
        validateText(dto.getChangeLog(), 500, "changeLog");
        return commitRevision(doc, content, dto.getChangeLog(), userId, null);
    }

    @Override
    @Transactional
    public void delete(String id, Long userId) {
        Document doc = activeDocument(id);
        documentAccessService.assertCanWrite(doc, userId);
        if (documentMapper.markDeleted(id) != 1) {
            throw new BusinessException(404, "文档不存在");
        }
    }

    @Override
    @Transactional
    public void grantAccess(String id, Long collaboratorUserId, String role, Long operatorUserId) {
        Document doc = activeDocument(id);
        if (!documentAccessService.isOwner(doc, operatorUserId)) {
            throw new BusinessException(403, "只有文档创建者可以授权协作者");
        }
        documentAccessService.grantAccess(id, storageBucketName(doc), collaboratorUserId, role);
    }

    @Override
    public DocumentVO getById(String id, Long userId) {
        Document doc = activeDocument(id);
        documentAccessService.assertCanRead(doc, userId);
        // Published snapshots never change. Fetch exactly the revision observed above.
        return withContent(doc, currentSnapshot(doc).getContent());
    }

    @Override
    public DocumentVO getStorageLocation(String id, Long userId) {
        Document doc = activeDocument(id);
        documentAccessService.assertCanWrite(doc, userId);
        throw new BusinessException(410, "当前正文请使用文档详情接口读取");
    }

    /**
     * 获取用户的文档列表
     * @param userId 用户ID
     * @return 文档VO列表（不包含内容，如需内容需单独调用getById）
     */
    @Override
    public List<DocumentVO> getByUserId(Long userId) {
        List<Document> documents = documentMapper.selectAccessibleByUserId(userId);
        return documents.stream().map(this::convertToVO).collect(Collectors.toList());
    }

    /**
     * 搜索文档
     * 支持按关键词搜索（标题、分类）或按分类搜索
     * @param dto 查询参数
     * @return 文档VO列表（不包含内容，如需内容需单独调用getById）
     */
    @Override
    public List<DocumentVO> search(DocumentQueryDTO dto, Long userId) {
        List<Document> documents = documentMapper.searchAccessible(userId, dto.getKeyword(), dto.getCategory());
        return documents.stream().map(this::convertToVO).collect(Collectors.toList());
    }

    /**
     * 获取文档的所有版本
     * @param documentId 文档ID
     * @return 文档版本列表（按版本号降序）
     */
    @Override
    public List<DocumentVersion> getVersions(String documentId, Long userId) {
        Document doc = activeDocument(documentId);
        documentAccessService.assertCanRead(doc, userId);
        return documentVersionMapper.selectByDocumentId(documentId);
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public DocumentVO restoreVersion(String id, Integer targetVersion, Integer baseVersion, Long userId) {
        Document doc = editableBase(id, baseVersion, userId);
        requirePositiveVersion(targetVersion);
        DocumentVersion source = documentVersionMapper.selectByDocumentIdAndVersion(id, targetVersion);
        if (source == null) {
            throw new BusinessException(404, "历史版本不存在");
        }
        if (source.getContent() == null) {
            throw new IllegalStateException("历史版本缺少正文");
        }
        doc.setTitle(source.getTitle());
        doc.setSummary(source.getSummary());
        doc.setKeywords(source.getKeywords());
        return commitRevision(doc, source.getContent(), "恢复自 V" + targetVersion, userId, targetVersion);
    }

    private Document activeDocument(String id) {
        Document doc = documentMapper.selectById(id);
        if (doc == null || !"active".equals(doc.getStatus())) {
            throw new BusinessException(404, "文档不存在");
        }
        return doc;
    }

    private Document editableBase(String id, Integer baseVersion, Long userId) {
        Document doc = activeDocument(id);
        documentAccessService.assertCanWrite(doc, userId);
        requirePositiveVersion(baseVersion);
        if (!baseVersion.equals(doc.getVersion())) {
            throw new DocumentVersionConflict(baseVersion, doc.getVersion());
        }
        return doc;
    }

    private void requirePositiveVersion(Integer version) {
        if (version == null || version <= 0) {
            throw new BusinessException(400, "版本号必须为正整数");
        }
    }

    private DocumentVersion currentSnapshot(Document doc) {
        DocumentVersion snapshot = documentVersionMapper.selectByDocumentIdAndVersion(doc.getId(), doc.getVersion());
        if (snapshot == null || snapshot.getContent() == null) {
            throw new IllegalStateException("当前版本快照不完整");
        }
        return snapshot;
    }

    private DocumentVO commitRevision(Document doc, String content, String changeLog, Long userId, Integer source) {
        int base = doc.getVersion();
        doc.setUpdateTime(LocalDateTime.now());
        if (documentMapper.advanceVersion(doc, base) != 1) {
            // DML flushes the MyBatis session cache. READ_COMMITTED sees the winning transaction.
            Document latest = activeDocument(doc.getId());
            documentAccessService.assertCanWrite(latest, userId);
            throw new DocumentVersionConflict(base, latest.getVersion());
        }
        doc.setVersion(Math.incrementExact(base));
        saveVersion(doc, changeLog, content, userId, source);
        return withContent(doc, content);
    }

    private void saveVersion(Document doc, String changeLog, String content, Long userId, Integer source) {
        DocumentVersion snapshot = new DocumentVersion();
        snapshot.setDocumentId(doc.getId());
        snapshot.setVersionNumber(doc.getVersion());
        snapshot.setTitle(doc.getTitle());
        snapshot.setContent(content);
        snapshot.setSummary(doc.getSummary());
        snapshot.setKeywords(doc.getKeywords());
        snapshot.setChangeLog(changeLog);
        snapshot.setCreatedBy(userId.toString());
        snapshot.setCreateTime(doc.getUpdateTime());
        snapshot.setRestoredFromVersion(source);
        documentVersionMapper.insert(snapshot);
    }

    private DocumentVO withContent(Document doc, String content) {
        DocumentVO result = convertToVO(doc);
        result.setContent(content);
        return result;
    }

    private String summary(String content) {
        int end = content.offsetByCodePoints(0, Math.min(200, content.codePointCount(0, content.length())));
        return end == content.length() ? content : content.substring(0, end) + "...";
    }

    private void validateContent(String content) {
        if (content.getBytes(StandardCharsets.UTF_8).length > MAX_CONTENT_BYTES) {
            throw new BusinessException(413, "正文超过 1 MiB");
        }
    }

    private void validateTitle(String title) {
        if (title == null || title.isBlank()) {
            throw new BusinessException(400, "标题不能为空");
        }
        validateText(title, 255, "title");
    }

    private void validateText(String value, int maxLength, String field) {
        if (value != null && value.codePointCount(0, value.length()) > maxLength) {
            throw new BusinessException(400, field + " 过长");
        }
    }

    /**
     * 将Document实体转换为DocumentVO（包含内容）
     * @param document 文档实体
     * @return 文档VO
     */
    private DocumentVO convertToVO(Document document) {
        DocumentVO vo = new DocumentVO();
        vo.setId(document.getId());
        vo.setTitle(document.getTitle());
        vo.setSummary(document.getSummary());
        vo.setKeywords(convertJsonToList(document.getKeywords()));
        vo.setFileId(document.getFileId());
        vo.setUserId(document.getUserId());
        vo.setBucketName(storageBucketName(document));
        vo.setCategory(document.getCategory());
        vo.setTags(convertJsonToList(document.getTags()));
        vo.setVersion(document.getVersion());
        vo.setStatus(document.getStatus());
        vo.setCreatedBy(document.getCreatedBy());
        vo.setCreateTime(document.getCreateTime());
        vo.setUpdateTime(document.getUpdateTime());
        return vo;
    }

    private String storageBucketName(Document document) {
        if (document.getBucketName() != null && !document.getBucketName().isBlank()) {
            return document.getBucketName();
        }
        return documentContentService.getBucketName(document.getUserId());
    }

    /**
     * 将List转换为JSON字符串
     * @param list 字符串列表
     * @return JSON字符串
     */
    private String convertListToJson(List<String> list) {
        if (list == null || list.isEmpty()) {
            return "[]";
        }
        try {
            return objectMapper.writeValueAsString(list);
        } catch (JsonProcessingException e) {
            return "[]";
        }
    }

    /**
     * 将JSON字符串转换为List
     * @param json JSON字符串
     * @return 字符串列表
     */
    private List<String> convertJsonToList(String json) {
        if (json == null || json.isEmpty()) {
            return Collections.emptyList();
        }
        try {
            return Arrays.asList(objectMapper.readValue(json, String[].class));
        } catch (JsonProcessingException e) {
            return Collections.emptyList();
        }
    }
}
