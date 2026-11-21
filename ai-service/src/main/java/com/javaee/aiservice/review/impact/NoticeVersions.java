package com.javaee.aiservice.review.impact;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.*;
import org.springframework.web.server.ResponseStatusException;

@Component
class NoticeVersions {
    private final String base;
    private final RestTemplate rest;
    NoticeVersions(@Value("${document.service.url:http://document:8084}") String base) {
        this.base = base;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2000);
        factory.setReadTimeout(5000);
        rest = new RestTemplate(factory);
    }
    String read(String id, int version, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.AUTHORIZATION, token);
        try {
            var body = rest.exchange(base + "/api/documents/{id}/versions/{version}/text", HttpMethod.GET,
                    new HttpEntity<>(headers), JsonNode.class, id, version).getBody();
            if (body != null && body.path("code").asInt() == 200 && body.path("data").isTextual())
                return body.get("data").textValue();
        } catch (HttpStatusCodeException ex) {
            if (ex.getStatusCode().is4xxClientError())
                throw new ResponseStatusException(ex.getStatusCode(), "请核对文档权限及快照版本");
        } catch (RestClientException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "文档服务不可用");
        }
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "无法读取已验证的通知版本");
    }
}
