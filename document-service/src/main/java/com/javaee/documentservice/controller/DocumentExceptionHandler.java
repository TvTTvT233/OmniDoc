package com.javaee.documentservice.controller;

import com.javaee.common.exception.BusinessException;
import com.javaee.common.model.Result;
import com.javaee.documentservice.service.DocumentVersionConflict;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import java.util.Map;

@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(assignableTypes = DocumentController.class)
public class DocumentExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(DocumentExceptionHandler.class);

    @ExceptionHandler(DocumentVersionConflict.class)
    ResponseEntity<Result<?>> conflict(DocumentVersionConflict error) {
        return ResponseEntity.status(409).body(new Result<>(409, error.getMessage(), Map.of(
                "errorCode", "DOCUMENT_VERSION_CONFLICT",
                "baseVersion", error.getBaseVersion(), "currentVersion", error.getCurrentVersion())));
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class, IllegalStateException.class})
    ResponseEntity<Result<?>> persistenceFailure(RuntimeException error) {
        log.error("文档操作失败", error);
        return ResponseEntity.internalServerError().body(Result.fail(500, "文档操作失败"));
    }

    @ExceptionHandler(BusinessException.class)
    ResponseEntity<Result<?>> business(BusinessException error) {
        int code = error.getCode();
        int status = code >= 400 && code <= 599 ? code : 400;
        return ResponseEntity.status(status).body(Result.fail(status, error.getMessage()));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<Result<?>> malformedRequest(Exception error) {
        return ResponseEntity.badRequest().body(Result.fail(400, "请求参数格式错误"));
    }
}
