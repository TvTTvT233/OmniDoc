package com.javaee.documentservice.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.javaee.common.exception.BusinessException;
import com.javaee.documentservice.client.FileServiceClient;
import org.springframework.http.ResponseEntity;
import com.javaee.documentservice.dto.DocumentCreateDTO;
import com.javaee.documentservice.dto.DocumentUpdateDTO;
import com.javaee.documentservice.entity.Document;
import com.javaee.documentservice.entity.DocumentVersion;
import com.javaee.documentservice.mapper.DocumentMapper;
import com.javaee.documentservice.mapper.DocumentVersionMapper;
import com.javaee.documentservice.service.impl.DocumentServiceImpl;
import com.javaee.documentservice.vo.DocumentVO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DocumentServiceImplTest {

    private DocumentMapper documentMapper;
    private DocumentVersionMapper documentVersionMapper;
    private DocumentContentService documentContentService;
    private DocumentAccessService documentAccessService;
    private DocumentServiceImpl documentService;

    @BeforeEach
    void setUp() {
        documentMapper = mock(DocumentMapper.class);
        documentVersionMapper = mock(DocumentVersionMapper.class);
        documentContentService = mock(DocumentContentService.class);
        documentAccessService = mock(DocumentAccessService.class);
        documentService = new DocumentServiceImpl();
        ReflectionTestUtils.setField(documentService, "documentMapper", documentMapper);
        ReflectionTestUtils.setField(documentService, "documentVersionMapper", documentVersionMapper);
        ReflectionTestUtils.setField(documentService, "documentContentService", documentContentService);
        ReflectionTestUtils.setField(documentService, "documentAccessService", documentAccessService);
        ReflectionTestUtils.setField(documentService, "objectMapper", new ObjectMapper());
    }

    @Test
    void createStoresDocumentInUserBucketAndGrantsOwnerAccess() {
        when(documentContentService.getBucketName(7L)).thenReturn("user-7");
        doAnswer(invocation -> {
            Document document = invocation.getArgument(0);
            document.setId("doc-1");
            return 1;
        }).when(documentMapper).insert(any(Document.class));

        DocumentCreateDTO dto = new DocumentCreateDTO();
        dto.setTitle("计划");
        dto.setCategory("work");
        dto.setTags(List.of("q2"));

        DocumentVO vo = documentService.create(dto, 7L);

        ArgumentCaptor<Document> inserted = ArgumentCaptor.forClass(Document.class);
        verify(documentMapper).insert(inserted.capture());
        assertThat(inserted.getValue().getBucketName()).isEqualTo("user-7");
        verify(documentVersionMapper).insert(any(DocumentVersion.class));
        verify(documentAccessService).grantOwnerAccess("doc-1", "user-7", 7L);
        assertThat(vo.getBucketName()).isEqualTo("user-7");
        assertThat(vo.getObjectName()).isNull();
        assertThat(vo.getImportStatus()).isEqualTo("NONE");
    }

    @Test
    void collaboratorReadsContentFromPublishedRevision() {
        Document document = document("doc-2", 1L, "team-bucket", "document-content/doc-2.txt");
        when(documentMapper.selectById("doc-2")).thenReturn(document);
        doNothing().when(documentAccessService).assertCanRead(document, 2L);
        stubSnapshot("doc-2", "shared text");

        DocumentVO vo = documentService.getById("doc-2", 2L);

        verify(documentAccessService).assertCanRead(document, 2L);
        assertThat(vo.getContent()).isEqualTo("shared text");
        assertThat(vo.getBucketName()).isEqualTo("team-bucket");
    }

    @Test
    void grantAccessUsesDocumentBucketAndRequiresOwner() {
        Document document = document("doc-3", 1L, "user-1", "document-content/doc-3.txt");
        when(documentMapper.selectById("doc-3")).thenReturn(document);
        when(documentAccessService.isOwner(document, 1L)).thenReturn(true);

        documentService.grantAccess("doc-3", 2L, "editor", 1L);

        verify(documentAccessService).grantAccess("doc-3", "user-1", 2L, "editor");
    }

    @Test
    void collaboratorCanSaveEmptyContentWithoutOverwritingMetadata() {
        Document document = document("doc-4", 1L, "owner-bucket", "document-content/doc-4.txt");
        when(documentMapper.selectById("doc-4")).thenReturn(document);
        doNothing().when(documentAccessService).assertCanWrite(document, 2L);
        stubSnapshot("doc-4", "before");
        when(documentMapper.advanceVersion(document, 1)).thenReturn(1);

        DocumentUpdateDTO dto = new DocumentUpdateDTO();
        dto.setBaseVersion(1);
        dto.setContent("");

        DocumentVO vo = documentService.update("doc-4", dto, 2L);

        verify(documentAccessService).assertCanWrite(document, 2L);
        ArgumentCaptor<DocumentVersion> snapshot = ArgumentCaptor.forClass(DocumentVersion.class);
        verify(documentVersionMapper).insert(snapshot.capture());
        assertThat(snapshot.getValue().getVersionNumber()).isEqualTo(2);
        assertThat(snapshot.getValue().getCreatedBy()).isEqualTo("2");
        assertThat(document.getTitle()).isEqualTo("doc");
        assertThat(vo.getContent()).isEqualTo("");
    }

    @Test
    void restoreCreatesNewSnapshotWithHistoricalFieldsAndCurrentCategory() {
        Document doc = document("doc-restore", 1L, "team", null);
        doc.setVersion(5);
        doc.setCategory("work");
        when(documentMapper.selectById(doc.getId())).thenReturn(doc);
        DocumentVersion old = new DocumentVersion();
        old.setTitle("早期草稿");
        old.setContent("旧正文");
        when(documentVersionMapper.selectByDocumentIdAndVersion(doc.getId(), 2)).thenReturn(old);
        when(documentMapper.advanceVersion(doc, 5)).thenReturn(1);

        DocumentVO response = documentService.restoreVersion(doc.getId(), 2, 5, 2L);

        ArgumentCaptor<DocumentVersion> written = ArgumentCaptor.forClass(DocumentVersion.class);
        verify(documentVersionMapper).insert(written.capture());
        assertThat(written.getValue().getRestoredFromVersion()).isEqualTo(2);
        assertThat(written.getValue().getCreatedBy()).isEqualTo("2");
        assertThat(response.getVersion()).isEqualTo(6);
        assertThat(response.getTitle()).isEqualTo("早期草稿");
        assertThat(response.getContent()).isEqualTo("旧正文");
        assertThat(response.getCategory()).isEqualTo("work");
    }

    @Test
    void validatesBodySizeInUtf8Bytes() {
        Document doc = document("doc-large", 1L, "team", null);
        when(documentMapper.selectById(doc.getId())).thenReturn(doc);
        stubSnapshot(doc.getId(), "old");
        DocumentUpdateDTO update = new DocumentUpdateDTO();
        update.setBaseVersion(1);
        update.setContent("汉".repeat(349526));
        assertThatThrownBy(() -> documentService.update(doc.getId(), update, 1L))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getCode()).isEqualTo(413));
        verify(documentVersionMapper, never()).insert(any(DocumentVersion.class));
    }

    @Test
    void corruptPdfImportIsReportedAndTheSnapshotContainsNoErrorText() {
        FileServiceClient files = mock(FileServiceClient.class);
        ReflectionTestUtils.setField(documentService, "fileServiceClient", files);
        when(files.getFileName("upload")).thenReturn(ResponseEntity.ok("corrupt.pdf"));
        when(files.downloadFile("upload")).thenReturn(ResponseEntity.ok(new byte[]{1, 2, 3}));
        DocumentCreateDTO create = new DocumentCreateDTO();
        create.setTitle("导入");
        create.setFileId("upload");

        DocumentVO result = documentService.create(create, 7L);

        assertThat(result.getImportStatus()).isEqualTo("FAILED");
        ArgumentCaptor<DocumentVersion> snapshot = ArgumentCaptor.forClass(DocumentVersion.class);
        verify(documentVersionMapper).insert(snapshot.capture());
        assertThat(snapshot.getValue().getContent()).isEmpty();
    }

    private void stubSnapshot(String id, String content) {
        DocumentVersion snapshot = new DocumentVersion();
        snapshot.setContent(content);
        when(documentVersionMapper.selectByDocumentIdAndVersion(id, 1)).thenReturn(snapshot);
    }

    @Test
    void staleWriterCannotAppendHistory() {
        Document current = document("doc-5", 1L, "team", null);
        current.setVersion(2);
        when(documentMapper.selectById("doc-5")).thenReturn(current);
        DocumentUpdateDTO update = new DocumentUpdateDTO();
        update.setBaseVersion(1);
        update.setContent("stale");
        assertThatThrownBy(() -> documentService.update("doc-5", update, 1L))
                .isInstanceOfSatisfying(DocumentVersionConflict.class, error ->
                        assertThat(error.getCurrentVersion()).isEqualTo(2));
        verifyNoInteractions(documentVersionMapper);
    }

    private Document document(String id, Long userId, String bucketName, String objectName) {
        Document document = new Document();
        document.setId(id);
        document.setTitle("doc");
        document.setUserId(userId);
        document.setBucketName(bucketName);
        document.setObjectName(objectName);
        document.setStatus("active");
        document.setVersion(1);
        document.setTags("[]");
        document.setKeywords("[]");
        return document;
    }
}
