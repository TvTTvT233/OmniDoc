package com.javaee.documentservice.service;

import com.javaee.common.exception.BusinessException;
import lombok.Getter;

@Getter
public class DocumentVersionConflict extends BusinessException {
    private final int baseVersion;
    private final int currentVersion;

    public DocumentVersionConflict(int baseVersion, int currentVersion) {
        super(409, "文档已更新，请核对最新版后合并草稿");
        this.baseVersion = baseVersion;
        this.currentVersion = currentVersion;
    }
}
