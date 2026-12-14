package com.javaee.gatewayservice;

import com.javaee.gateway.GatewayApplication;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(classes = GatewayApplication.class)
@ActiveProfiles("local")
class GatewayServiceApplicationTests {

    @Test
    void contextLoads() {
    }

}
