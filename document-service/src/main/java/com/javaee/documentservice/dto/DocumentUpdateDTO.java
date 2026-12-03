package com.javaee.documentservice.dto;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import lombok.Data;

import java.util.List;

/**
 * 文档更新DTO
 */
@Data
public class DocumentUpdateDTO {

    @JsonDeserialize(using = StrictVersionDeserializer.class)
    private Integer baseVersion;

    private String id;

    private String title;

    private String content;

    private String category;

    private List<String> tags;

    private String changeLog;
}
