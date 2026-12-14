package com.javaee.aiservice.agent;

import com.javaee.aiservice.model.ModelType;

public interface AIService {
    
    String callChat(String prompt);
    
    default String callSummary(String prompt) {
        return callChat(prompt);
    }

    ModelType getModelType();
    
    boolean isAvailable();
}
