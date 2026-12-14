package com.javaee.documentservice;

import com.javaee.documentservice.collaborate.CollaborateSessionManager;
import com.javaee.documentservice.collaborate.DocumentEventBroadcaster;
import com.javaee.documentservice.controller.DocumentCollaborationController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:doc_app_context;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.data.redis.host=localhost",
        "spring.data.redis.password=",
        "spring.rabbitmq.host=localhost",
        "spring.rabbitmq.username=test",
        "spring.rabbitmq.password=test",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.nacos.discovery.register-enabled=false",
        "spring.autoconfigure.exclude=com.alibaba.cloud.nacos.discovery.NacosDiscoveryAutoConfiguration,com.alibaba.cloud.nacos.registry.NacosServiceRegistryAutoConfiguration",
        "minio.endpoint=http://localhost:9000",
        "minio.access-key=local-test-access",
        "minio.secret-key=local-test-secret",
        "document.schema.auto-migration.enabled=false",
        "omnidoc.collab.redis-listener.enabled=false"
})
class DocumentServiceApplicationTests {

    @Autowired
    private DocumentCollaborationController collaborationController;

    @Autowired
    private DocumentEventBroadcaster eventBroadcaster;

    @Autowired
    private CollaborateSessionManager sessionManager;

    @Test
    void contextLoads() {
        assertThat(collaborationController).isNotNull();
        assertThat(eventBroadcaster).isNotNull();
        assertThat(sessionManager).isNotNull();
    }
}
