package com.javaee.documentservice.dto;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

public record DocumentRestoreDTO(
        @JsonDeserialize(using = StrictVersionDeserializer.class) Integer baseVersion) {}
