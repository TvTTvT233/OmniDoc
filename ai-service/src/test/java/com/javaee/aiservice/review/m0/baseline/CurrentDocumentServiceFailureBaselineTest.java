package com.javaee.aiservice.review.m0.baseline;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CurrentDocumentServiceFailureBaselineTest {

    @Test
    void documentCreationRecordsExplicitParseFailureAndOnlySnapshotsReadyContent() {
        String implementation = RepositorySourceEvidence.read(
                "document-service/src/main/java/com/javaee/documentservice/service/impl/DocumentServiceImpl.java");

        assertThat(implementation)
                .contains("StructuredDocument.parse(fileContent, fileName)")
                .contains("content = structure.text()")
                .contains("document.setSnapshotState(\"PARSE_FAILED\")")
                .contains("document.setParseState(\"FAILED\")")
                .contains("if (\"READY\".equals(document.getParseState()))")
                .contains("indexService.snapshotAndSchedule(document")
                .contains("vo.setContent(content)");
        String parser = RepositorySourceEvidence.read(
                "document-service/src/main/java/com/javaee/documentservice/consistency/StructuredDocument.java");
        assertThat(parser).contains("DocumentParserUtil.parseDocumentStrict(bytes,name)")
                .contains("PDF_TEXT_UNAVAILABLE_REQUIRES_MANUAL_REVIEW");
    }

    @Test
    void documentServiceFileClientReturnsWholeBytesAndHasNoTypedParserResult() {
        String client = RepositorySourceEvidence.read(
                "document-service/src/main/java/com/javaee/documentservice/client/FileServiceClient.java");
        String parser = RepositorySourceEvidence.read(
                "document-service/src/main/java/com/javaee/documentservice/util/DocumentParserUtil.java");

        assertThat(client)
                .contains("ResponseEntity<byte[]> downloadFile")
                .contains("ResponseEntity<String> getFileName")
                .doesNotContain("InputStream", "FileArtifactSnapshot");
        assertThat(parser)
                .contains("public static String parseDocument(byte[] fileContent, String fileName)")
                .contains("return new String(fileContent, StandardCharsets.UTF_8)")
                .doesNotContain("ParseResult", "CannotConfirmReason", "sourceLocator");
    }
}
