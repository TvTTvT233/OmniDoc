package com.javaee.documentservice.collaborate;

import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.javaee.common.utils.JwtUtils;
import com.javaee.documentservice.client.FileServiceClient;
import com.javaee.documentservice.collaborate.DocumentCollaborationEvent.OnlineCollaborator;
import com.javaee.documentservice.config.SecurityConfig;
import com.javaee.documentservice.consistency.CanonicalDocumentText;
import com.javaee.documentservice.consistency.DocumentConsistencySchema;
import com.javaee.documentservice.consistency.DocumentIndexService;
import com.javaee.documentservice.consistency.DocumentStateException;
import com.javaee.documentservice.consistency.DocumentStateExceptionHandler;
import com.javaee.documentservice.controller.DocumentCollaborationController;
import com.javaee.documentservice.dto.DocumentCreateDTO;
import com.javaee.documentservice.dto.DocumentUpdateDTO;
import com.javaee.documentservice.entity.Document;
import com.javaee.documentservice.mapper.DocumentAccessMapper;
import com.javaee.documentservice.mapper.DocumentMapper;
import com.javaee.documentservice.mapper.DocumentVersionMapper;
import com.javaee.documentservice.security.RequestUserContext;
import com.javaee.documentservice.service.DocumentAccessService;
import com.javaee.documentservice.service.DocumentContentService;
import com.javaee.documentservice.service.DocumentService;
import com.javaee.documentservice.service.impl.DocumentServiceImpl;
import com.javaee.documentservice.vo.DocumentVO;
import jakarta.servlet.Filter;
import org.apache.ibatis.session.SqlSessionFactory;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.data.redis.connection.DefaultMessage;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DocumentEventBroadcasterTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private InMemoryRedisBus redisBus;
    private MutableClock clock;
    private List<DocumentEventBroadcaster> broadcasters;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(Instant.parse("2026-12-14T12:00:00Z"));
        redisBus = new InMemoryRedisBus();
        broadcasters = new ArrayList<>();
    }

    @AfterEach
    void tearDown() {
        for (DocumentEventBroadcaster b : broadcasters) {
            b.destroy();
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void crossInstancePubSubBroadcastsEventsAndMaintainsSharedZSetPresence() throws Exception {
        CapturingEmitter emitterDoc1A = new CapturingEmitter();
        CapturingEmitter emitterDoc1B = new CapturingEmitter();
        CapturingEmitter emitterDoc2B = new CapturingEmitter();

        List<CapturingEmitter> queueA = new ArrayList<>(List.of(emitterDoc1A));
        List<CapturingEmitter> queueB = new ArrayList<>(List.of(emitterDoc1B, emitterDoc2B));

        CollaborateSessionManager sessionA = new CollaborateSessionManager(redisBus.template(), 75_000L, clock);
        CollaborateSessionManager sessionB = new CollaborateSessionManager(redisBus.template(), 75_000L, clock);

        DocumentEventBroadcaster instanceA = new DocumentEventBroadcaster(
                sessionA, redisBus.template(), objectMapper, () -> queueA.remove(0), 0L, clock);
        DocumentEventBroadcaster instanceB = new DocumentEventBroadcaster(
                sessionB, redisBus.template(), objectMapper, () -> queueB.remove(0), 0L, clock);
        broadcasters.add(instanceA);
        broadcasters.add(instanceB);
        redisBus.registerSubscriber(instanceA);
        redisBus.registerSubscriber(instanceB);

        instanceA.subscribe("doc-1", 1, "1", "alice");
        instanceB.subscribe("doc-1", 1, "2", "bob");
        instanceB.subscribe("doc-2", 5, "3", "carol");

        // Shared Redis ZSet reflects online users across both instances
        List<OnlineCollaborator> doc1Online = sessionA.getOnlineCollaborators("doc-1");
        assertThat(doc1Online).extracting(OnlineCollaborator::getUserId).containsExactly("1", "2");
        assertThat(doc1Online).extracting(OnlineCollaborator::getUserName).containsExactly("alice", "bob");
        assertThat(sessionA.getOnlineCollaborators("doc-2"))
                .extracting(OnlineCollaborator::getUserId)
                .containsExactly("3");

        // Broadcast VERSION_UPDATED from instanceA; both instanceA and instanceB subscribers of doc-1 receive it
        instanceA.publish(DocumentCollaborationEvent.versionUpdated("doc-1", 2, 1L, clock.millis()));

        List<DocumentCollaborationEvent> eventsOnA = emitterDoc1A.decodedEvents(objectMapper);
        List<DocumentCollaborationEvent> eventsOnB = emitterDoc1B.decodedEvents(objectMapper);
        List<DocumentCollaborationEvent> eventsOnDoc2 = emitterDoc2B.decodedEvents(objectMapper);

        assertThat(eventsOnA).anySatisfy(e -> {
            assertThat(e.getEventType()).isEqualTo(DocumentCollaborationEvent.TYPE_VERSION_UPDATED);
            assertThat(e.getVersion()).isEqualTo(2);
            assertThat(e.getUpdatedBy()).isEqualTo("1");
        });
        assertThat(eventsOnB).anySatisfy(e -> {
            assertThat(e.getEventType()).isEqualTo(DocumentCollaborationEvent.TYPE_VERSION_UPDATED);
            assertThat(e.getVersion()).isEqualTo(2);
            assertThat(e.getUpdatedBy()).isEqualTo("1");
        });
        assertThat(eventsOnDoc2)
                .noneMatch(e -> "doc-1".equals(e.getDocumentId())
                        || DocumentCollaborationEvent.TYPE_VERSION_UPDATED.equals(e.getEventType()));

        // Bob leaves on instanceB -> removed from Redis ZSet and instanceA receives PRESENCE_UPDATED
        instanceB.leave("doc-1", "2");
        assertThat(sessionA.getOnlineCollaborators("doc-1"))
                .extracting(OnlineCollaborator::getUserId)
                .containsExactly("1");
        DocumentCollaborationEvent latestOnA = emitterDoc1A.decodedEvents(objectMapper)
                .get(emitterDoc1A.decodedEvents(objectMapper).size() - 1);
        assertThat(latestOnA.getEventType()).isEqualTo(DocumentCollaborationEvent.TYPE_PRESENCE_UPDATED);
        assertThat(latestOnA.getOnlineUsers()).extracting(OnlineCollaborator::getUserId).containsExactly("1");
    }

    @Test
    void heartbeatRefreshesActiveSubscriberScoreAndPrunesExpiredZSetCollaborators() throws Exception {
        CapturingEmitter aliceEmitter = new CapturingEmitter();
        CollaborateSessionManager sessionManager = new CollaborateSessionManager(redisBus.template(), 60_000L, clock);
        DocumentEventBroadcaster broadcaster = new DocumentEventBroadcaster(
                sessionManager, redisBus.template(), objectMapper, () -> aliceEmitter, 0L, clock);
        broadcasters.add(broadcaster);
        redisBus.registerSubscriber(broadcaster);

        // Alice subscribes locally; stale user "99:ghost" joined on a crashed remote instance without heartbeats
        broadcaster.subscribe("doc-hb", 3, "1", "alice");
        sessionManager.userJoinDocument("doc-hb", "99", "ghost");
        assertThat(sessionManager.getDocumentOnlineUsers("doc-hb")).containsExactly("1", "99");

        // Advance 40s: Alice sends 20s heartbeat, refreshing her ZSet expiration score
        clock.advanceMillis(40_000L);
        broadcaster.sendHeartbeat();

        // Advance another 25s (total 65s > 60s TTL for ghost, while Alice is only 25s since refresh)
        clock.advanceMillis(25_000L);
        broadcaster.sendHeartbeat();

        assertThat(sessionManager.getDocumentOnlineUsers("doc-hb")).containsExactly("1");
        List<DocumentCollaborationEvent> events = aliceEmitter.decodedEvents(objectMapper);
        DocumentCollaborationEvent lastHeartbeat = events.get(events.size() - 1);
        assertThat(lastHeartbeat.getEventType()).isEqualTo(DocumentCollaborationEvent.TYPE_HEARTBEAT);
        assertThat(lastHeartbeat.getOnlineUsers()).extracting(OnlineCollaborator::getUserId).containsExactly("1");
    }

    @Test
    void transactionCommitPublishesEventsWhileRollbackAndConflictNeverPublish() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext(TxTestConfig.class)) {
            DocumentService documentService = ctx.getBean(DocumentService.class);
            PlatformTransactionManager txManager = ctx.getBean(PlatformTransactionManager.class);
            InMemoryRedisBus txBus = ctx.getBean(InMemoryRedisBus.class);

            DocumentCreateDTO createDto = new DocumentCreateDTO();
            createDto.setTitle("Collab Tx Spec");
            DocumentVO created = documentService.create(createDto, 7L);
            txBus.publishedEvents.clear();

            // 1. Explicit rollback after update MUST NOT publish VERSION_UPDATED
            TransactionTemplate txTemplate = new TransactionTemplate(txManager);
            assertThatThrownBy(() -> txTemplate.execute(status -> {
                DocumentUpdateDTO dto = new DocumentUpdateDTO();
                dto.setExpectedVersion(1);
                dto.setContentFormat("HTML");
                dto.setContent("<p>rolled back draft</p>");
                documentService.update(created.getId(), dto, 7L);
                throw new IllegalStateException("simulated db failure after update");
            })).isInstanceOf(IllegalStateException.class);
            assertThat(txBus.publishedEvents).isEmpty();

            // 2. Committed update publishes VERSION_UPDATED with version 2
            DocumentUpdateDTO updateDto = new DocumentUpdateDTO();
            updateDto.setExpectedVersion(1);
            updateDto.setContentFormat("HTML");
            updateDto.setContent("<p>committed v2</p>");
            DocumentVO updated = documentService.update(created.getId(), updateDto, 7L);
            assertThat(updated.getVersion()).isEqualTo(2);
            assertThat(txBus.publishedEvents).hasSize(1);
            assertThat(txBus.publishedEvents.get(0).getEventType())
                    .isEqualTo(DocumentCollaborationEvent.TYPE_VERSION_UPDATED);
            assertThat(txBus.publishedEvents.get(0).getVersion()).isEqualTo(2);
            assertThat(txBus.publishedEvents.get(0).getUpdatedBy()).isEqualTo("7");

            // 3. Stale expectedVersion conflict (409) MUST NOT publish any event
            txBus.publishedEvents.clear();
            DocumentUpdateDTO staleDto = new DocumentUpdateDTO();
            staleDto.setExpectedVersion(1);
            staleDto.setContentFormat("HTML");
            staleDto.setContent("<p>stale conflict</p>");
            assertThatThrownBy(() -> documentService.update(created.getId(), staleDto, 7L))
                    .isInstanceOfSatisfying(DocumentStateException.class, e -> assertThat(e.getStatus()).isEqualTo(409));
            assertThat(txBus.publishedEvents).isEmpty();

            // 4. Restore version publishes VERSION_UPDATED with version 3 after commit
            DocumentVO restored = documentService.restoreVersion(created.getId(), 1, 2, 7L);
            assertThat(restored.getVersion()).isEqualTo(3);
            assertThat(txBus.publishedEvents).hasSize(1);
            assertThat(txBus.publishedEvents.get(0).getEventType())
                    .isEqualTo(DocumentCollaborationEvent.TYPE_VERSION_UPDATED);
            assertThat(txBus.publishedEvents.get(0).getVersion()).isEqualTo(3);

            // 5. Delete publishes DOCUMENT_DELETED after commit
            txBus.publishedEvents.clear();
            documentService.delete(created.getId(), 7L);
            assertThat(txBus.publishedEvents).hasSize(1);
            assertThat(txBus.publishedEvents.get(0).getEventType())
                    .isEqualTo(DocumentCollaborationEvent.TYPE_DOCUMENT_DELETED);
            assertThat(txBus.publishedEvents.get(0).getDocumentId()).isEqualTo(created.getId());
        }
    }

    @Test
    void sseControllerEnforcesJwtAndReadPermissionsReturning403ForUnauthorizedUsers() throws Exception {
        try (AnnotationConfigWebApplicationContext webCtx = new AnnotationConfigWebApplicationContext()) {
            webCtx.setServletContext(new MockServletContext());
            webCtx.register(WebSecurityMvcTestConfig.class);
            webCtx.refresh();

            DocumentMapper documentMapper = webCtx.getBean(DocumentMapper.class);
            DocumentAccessMapper accessMapper = webCtx.getBean(DocumentAccessMapper.class);
            DocumentEventBroadcaster broadcaster = webCtx.getBean(DocumentEventBroadcaster.class);

            Document activeDoc = new Document();
            activeDoc.setId("doc-sec");
            activeDoc.setUserId(1L);
            activeDoc.setVersion(4);
            activeDoc.setStatus("active");
            when(documentMapper.selectById("doc-sec")).thenReturn(activeDoc);
            when(accessMapper.selectCount(any())).thenReturn(0L);

            MockMvc mvc = MockMvcBuilders.webAppContextSetup(webCtx)
                    .addFilters(webCtx.getBean("springSecurityFilterChain", Filter.class))
                    .build();

            String ownerAuth = "Bearer " + JwtUtils.generateToken(1L, "ownerUser", "user");
            String outsiderAuth = "Bearer " + JwtUtils.generateToken(2L, "outsiderUser", "user");

            // 1. Unauthenticated or forged header -> 401
            mvc.perform(get("/api/documents/doc-sec/events").header("X-User-Id", "1"))
                    .andExpect(status().isUnauthorized());

            // 2. Authenticated user without read permission -> 403 Forbidden (even with Accept: text/event-stream)
            mvc.perform(get("/api/documents/doc-sec/events")
                            .header("Authorization", outsiderAuth)
                            .accept(MediaType.TEXT_EVENT_STREAM))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.errorCode").value("DOCUMENT_ACCESS_DENIED"));
            assertThat(broadcaster.getLocalSubscriberCount("doc-sec")).isZero();

            mvc.perform(post("/api/documents/doc-sec/events/heartbeat")
                            .header("Authorization", outsiderAuth))
                    .andExpect(status().isForbidden());
            mvc.perform(post("/api/documents/doc-sec/events/leave")
                            .header("Authorization", outsiderAuth))
                    .andExpect(status().isForbidden());

            // 3. Missing document -> 404 Not Found
            mvc.perform(get("/api/documents/missing-doc/events")
                            .header("Authorization", ownerAuth)
                            .accept(MediaType.TEXT_EVENT_STREAM))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.errorCode").value("DOCUMENT_NOT_FOUND"));

            // 4. Owner with read permission -> 200 OK text/event-stream with initial CONNECTED snapshot
            MvcResult ownerResult = mvc.perform(get("/api/documents/doc-sec/events")
                            .header("Authorization", ownerAuth)
                            .accept(MediaType.TEXT_EVENT_STREAM))
                    .andExpect(status().isOk())
                    .andReturn();
            String streamBody = ownerResult.getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertThat(streamBody).contains("event:CONNECTED");
            assertThat(streamBody).contains("\"documentId\":\"doc-sec\"");
            assertThat(streamBody).contains("\"version\":4");
            assertThat(streamBody).contains("\"userName\":\"ownerUser\"");

            // 5. Granted collaborator (viewer/editor in ACL) -> 200 OK
            when(accessMapper.selectCount(any())).thenReturn(1L);
            mvc.perform(post("/api/documents/doc-sec/events/heartbeat")
                            .header("Authorization", outsiderAuth))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.version").value(4));

            broadcaster.destroy();
        }
    }

    @Configuration
    @EnableTransactionManagement
    @org.mybatis.spring.annotation.MapperScan("com.javaee.documentservice.mapper")
    static class TxTestConfig {
        @Bean
        DataSource dataSource() throws Exception {
            JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:doccollabtx;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
            JdbcTemplate db = new JdbcTemplate(ds);
            db.execute("CREATE TABLE IF NOT EXISTS document(id VARCHAR(64) PRIMARY KEY,title VARCHAR(255),content TEXT,summary TEXT,keywords TEXT,file_id VARCHAR(64),user_id BIGINT,bucket_name VARCHAR(128),object_name VARCHAR(512),status VARCHAR(20),version INT,category VARCHAR(50),tags TEXT,created_by VARCHAR(64),create_time TIMESTAMP,update_time TIMESTAMP)");
            db.execute("CREATE TABLE IF NOT EXISTS document_version(id VARCHAR(64) PRIMARY KEY,document_id VARCHAR(64),version_number INT,title VARCHAR(255),content TEXT,summary TEXT,keywords TEXT,change_log VARCHAR(500),created_by VARCHAR(64),create_time TIMESTAMP)");
            db.execute("CREATE TABLE IF NOT EXISTS document_access(id VARCHAR(64) PRIMARY KEY,document_id VARCHAR(64),bucket_name VARCHAR(128),user_id BIGINT,role VARCHAR(20),create_time TIMESTAMP,update_time TIMESTAMP,UNIQUE(document_id,user_id))");
            try (var c = ds.getConnection()) {
                DocumentConsistencySchema.migrate(c);
            }
            return ds;
        }

        @Bean
        JdbcTemplate jdbcTemplate(DataSource ds) {
            return new JdbcTemplate(ds);
        }

        @Bean
        PlatformTransactionManager transactionManager(DataSource ds) {
            return new DataSourceTransactionManager(ds);
        }

        @Bean
        SqlSessionFactory sqlSessionFactory(DataSource ds) throws Exception {
            MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
            factory.setDataSource(ds);
            factory.setMapperLocations(new PathMatchingResourcePatternResolver().getResources("classpath:mapper/*.xml"));
            return factory.getObject();
        }

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }

        @Bean
        CanonicalDocumentText canonical() {
            return new CanonicalDocumentText(2097152);
        }

        @Bean
        DocumentAccessService access() {
            return new DocumentAccessService();
        }

        @Bean
        DocumentContentService content() {
            DocumentContentService mock = mock(DocumentContentService.class);
            when(mock.getBucketName(anyLong())).thenAnswer(i -> "user-" + i.getArgument(0));
            when(mock.getObjectName(anyString())).thenAnswer(i -> "document-content/" + i.getArgument(0) + ".txt");
            return mock;
        }

        @Bean
        FileServiceClient files() {
            return mock(FileServiceClient.class);
        }

        @Bean
        InMemoryRedisBus inMemoryRedisBus() {
            return new InMemoryRedisBus();
        }

        @Bean
        CollaborateSessionManager sessionManager(InMemoryRedisBus bus) {
            return new CollaborateSessionManager(bus.template(), 75_000L, Clock.systemUTC());
        }

        @Bean
        DocumentEventBroadcaster eventBroadcaster(
                CollaborateSessionManager sessionManager,
                InMemoryRedisBus bus,
                ObjectMapper objectMapper
        ) {
            DocumentEventBroadcaster broadcaster = new DocumentEventBroadcaster(
                    sessionManager, bus.template(), objectMapper, () -> new SseEmitter(60_000L), 0L, Clock.systemUTC());
            bus.registerSubscriber(broadcaster);
            return broadcaster;
        }

        @Bean
        DocumentIndexService indexes(
                DocumentMapper d,
                DocumentVersionMapper v,
                DocumentAccessService a,
                JdbcTemplate jdbc,
                ObjectMapper json,
                CanonicalDocumentText t
        ) {
            return new DocumentIndexService(d, v, a, jdbc, json, t, "text-embedding-v4", 1024, 120);
        }

        @Bean
        DocumentService documents() {
            return new DocumentServiceImpl();
        }
    }

    @Configuration
    @EnableWebMvc
    @Import({
            SecurityConfig.class,
            DocumentCollaborationController.class,
            DocumentAccessService.class,
            RequestUserContext.class,
            DocumentStateExceptionHandler.class
    })
    static class WebSecurityMvcTestConfig {
        @Bean
        DocumentMapper documentMapper() {
            return mock(DocumentMapper.class);
        }

        @Bean
        DocumentAccessMapper documentAccessMapper() {
            return mock(DocumentAccessMapper.class);
        }

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }

        @Bean
        InMemoryRedisBus redisBus() {
            return new InMemoryRedisBus();
        }

        @Bean
        CollaborateSessionManager sessionManager(InMemoryRedisBus bus) {
            return new CollaborateSessionManager(bus.template(), 75_000L, Clock.systemUTC());
        }

        @Bean
        DocumentEventBroadcaster broadcaster(
                CollaborateSessionManager sessionManager,
                InMemoryRedisBus bus,
                ObjectMapper objectMapper
        ) {
            DocumentEventBroadcaster broadcaster = new DocumentEventBroadcaster(
                    sessionManager, bus.template(), objectMapper, () -> new SseEmitter(60_000L), 0L, Clock.systemUTC());
            bus.registerSubscriber(broadcaster);
            return broadcaster;
        }
    }

    static final class CapturingEmitter extends SseEmitter {
        final List<String> payloads = new CopyOnWriteArrayList<>();

        CapturingEmitter() {
            super(60_000L);
        }

        @Override
        public void send(SseEventBuilder builder) throws IOException {
            for (DataWithMediaType item : builder.build()) {
                Object data = item.getData();
                if (data instanceof String str && str.trim().startsWith("{")) {
                    payloads.add(str.trim());
                }
            }
        }

        List<DocumentCollaborationEvent> decodedEvents(ObjectMapper mapper) throws Exception {
            List<DocumentCollaborationEvent> list = new ArrayList<>();
            for (String json : payloads) {
                list.add(mapper.readValue(json, DocumentCollaborationEvent.class));
            }
            return list;
        }
    }

    static final class MutableClock extends Clock {
        private final AtomicLong millis;

        MutableClock(Instant initial) {
            this.millis = new AtomicLong(initial.toEpochMilli());
        }

        void advanceMillis(long delta) {
            millis.addAndGet(delta);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis.get());
        }

        @Override
        public long millis() {
            return millis.get();
        }
    }

    static final class InMemoryRedisBus {
        private final ObjectMapper mapper = new ObjectMapper();
        private final Map<String, Map<String, Double>> zsets = new ConcurrentHashMap<>();
        private final List<DocumentEventBroadcaster> subscribers = new CopyOnWriteArrayList<>();
        final List<DocumentCollaborationEvent> publishedEvents = new CopyOnWriteArrayList<>();
        private final StringRedisTemplate template;

        @SuppressWarnings("unchecked")
        InMemoryRedisBus() {
            this.template = mock(StringRedisTemplate.class);
            ZSetOperations<String, String> zsetOps = mock(ZSetOperations.class);
            when(template.opsForZSet()).thenReturn(zsetOps);
            when(template.expire(anyString(), any(Duration.class))).thenReturn(true);
            when(template.delete(anyString())).thenAnswer(inv -> {
                String key = inv.getArgument(0);
                return zsets.remove(key) != null;
            });

            when(zsetOps.add(anyString(), anyString(), anyDouble())).thenAnswer(inv -> {
                String key = inv.getArgument(0);
                String member = inv.getArgument(1);
                Double score = inv.getArgument(2);
                zsets.computeIfAbsent(key, k -> new ConcurrentHashMap<>()).put(member, score);
                return true;
            });

            when(zsetOps.removeRangeByScore(anyString(), anyDouble(), anyDouble())).thenAnswer(inv -> {
                String key = inv.getArgument(0);
                double min = inv.getArgument(1);
                double max = inv.getArgument(2);
                Map<String, Double> map = zsets.get(key);
                if (map == null) {
                    return 0L;
                }
                long removed = 0;
                var it = map.entrySet().iterator();
                while (it.hasNext()) {
                    var entry = it.next();
                    if (entry.getValue() >= min && entry.getValue() <= max) {
                        it.remove();
                        removed++;
                    }
                }
                return removed;
            });

            when(zsetOps.remove(anyString(), any(Object[].class))).thenAnswer(inv -> {
                String key = inv.getArgument(0);
                Map<String, Double> map = zsets.get(key);
                if (map == null) {
                    return 0L;
                }
                long removed = 0;
                Object[] rawArgs = inv.getArguments();
                if (rawArgs.length == 2 && rawArgs[1] instanceof Object[] arr) {
                    for (Object member : arr) {
                        if (member != null && map.remove(member.toString()) != null) {
                            removed++;
                        }
                    }
                } else {
                    for (int i = 1; i < rawArgs.length; i++) {
                        if (rawArgs[i] != null && map.remove(rawArgs[i].toString()) != null) {
                            removed++;
                        }
                    }
                }
                return removed;
            });

            when(zsetOps.range(anyString(), anyLong(), anyLong())).thenAnswer(inv -> {
                String key = inv.getArgument(0);
                Map<String, Double> map = zsets.get(key);
                if (map == null || map.isEmpty()) {
                    return Set.of();
                }
                List<Map.Entry<String, Double>> entries = new ArrayList<>(map.entrySet());
                entries.sort(Comparator.<Map.Entry<String, Double>>comparingDouble(Map.Entry::getValue)
                        .thenComparing(Map.Entry::getKey));
                Set<String> ordered = new LinkedHashSet<>();
                for (var e : entries) {
                    ordered.add(e.getKey());
                }
                return ordered;
            });

            doAnswer(inv -> {
                String channel = inv.getArgument(0);
                String payload = inv.getArgument(1);
                publishedEvents.add(mapper.readValue(payload, DocumentCollaborationEvent.class));
                DefaultMessage msg = new DefaultMessage(
                        channel.getBytes(StandardCharsets.UTF_8),
                        payload.getBytes(StandardCharsets.UTF_8)
                );
                for (DocumentEventBroadcaster sub : subscribers) {
                    sub.onMessage(msg, null);
                }
                return null;
            }).when(template).convertAndSend(anyString(), anyString());
        }

        void registerSubscriber(DocumentEventBroadcaster broadcaster) {
            broadcaster.setRedisPubSubListenerActive(true);
            subscribers.add(broadcaster);
        }

        StringRedisTemplate template() {
            return template;
        }
    }
}
