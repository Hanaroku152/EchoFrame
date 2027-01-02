package com.tianmu.agent.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.tianmu.agent.access.IdentityPort;
import com.tianmu.agent.adapters.business.BusinessProperties;
import com.tianmu.agent.adapters.storage.MysqlCompanionChecks;
import com.tianmu.agent.adapters.storage.MysqlCompanionOrigins;
import com.tianmu.agent.adapters.storage.MysqlCompanionSchedule;
import com.tianmu.agent.core.AgentException;
import com.tianmu.agent.core.AgentTypes.AccessScope;
import com.tianmu.agent.feedback.CompanionClassifier;
import com.tianmu.agent.model.deepseek.DeepSeekClient;
import com.tianmu.agent.model.deepseek.DeepSeekProperties;
import com.tianmu.agent.runtime.RunService;
import com.tianmu.agent.runtime.control.CancellationToken;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CompanionReliabilityTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void createAllowsInheritedConsentAndEditObjectivePreservesSchedulePreference() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        UUID goalId = UUID.randomUUID();
        var observedConsent = new AtomicReference<Boolean>();
        var observedEditBody = new AtomicReference<String>();
        server.createContext("/api/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            byte[] body;
            if (path.equals("/api/creator/companion/" + goalId + "/create")) {
                var req = json.readTree(exchange.getRequestBody());
                observedConsent.set(req.path("consent").asBoolean());
                body = json.writeValueAsBytes(goalId);
            } else if (path.equals("/api/creator/companion")) {
                body = json.writeValueAsBytes(List.of(
                        Map.of("id", goalId, "version", 2, "video", "1001", "state", "PAUSED")));
            } else if (path.equals("/api/creator/companion/" + goalId + "/objective")) {
                observedEditBody.set(json.readTree(exchange.getRequestBody()).path("objective").asText());
                body = json.writeValueAsBytes(3L);
            } else {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        try {
            var owner = new AccessScope("tianmu", "881", Set.of(1001L));
            var identity = mock(IdentityPort.class);
            when(identity.authenticate("tok")).thenReturn(owner);
            var business = new BusinessProperties(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api"), 3000);
            var provider = mock(DeepSeekProperties.class);
            when(provider.baseUrl()).thenReturn(URI.create("https://api.deepseek.com"));
            when(provider.analysisModel()).thenReturn("deepseek-chat");
            var service = new CompanionCheckService(
                    identity, mock(HikariDataSource.class), business, provider,
                    mock(DeepSeekClient.class), json, "a".repeat(32), mock(RunService.class));

            var origins = mock(MysqlCompanionOrigins.class);
            var schedule = mock(MysqlCompanionSchedule.class);
            ReflectionTestUtils.setField(service, "origins", origins);
            ReflectionTestUtils.setField(service, "schedule", schedule);

            UUID requestId = UUID.randomUUID();
            when(origins.reserve(eq(owner), eq(requestId), eq(1001L), isNull())).thenReturn(goalId);

            // Inherited account consent allows consent=false when creating a subsequent watch.
            UUID created = service.create(requestId, new CompanionCheckService.Create(1001L, false, null, "声音"), "Bearer tok");
            assertEquals(goalId, created);
            assertEquals(Boolean.FALSE, observedConsent.get());

            // Video ID <= 0 is still rejected.
            assertThrows(AgentException.class, () ->
                    service.create(UUID.randomUUID(), new CompanionCheckService.Create(0L, false, null, ""), "Bearer tok"));

            // Editing objective works for PAUSED/ACTIVE goals and preserves schedule preference onto nextVersion.
            long nextVersion = service.editObjective(goalId, new CompanionCheckService.Edit(2L, "字幕遮挡"), "Bearer tok");
            assertEquals(3L, nextVersion);
            assertEquals("字幕遮挡", observedEditBody.get());
            verify(schedule).preservePreference(
                    eq(new MysqlCompanionSchedule.Goal(goalId, 2L, 1001L, "tianmu", "881")), eq(3L));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void runScheduledSeparatesFormatErrorFromServiceFailure() throws Exception {
        var provider = mock(DeepSeekProperties.class);
        when(provider.baseUrl()).thenReturn(URI.create("https://api.deepseek.com"));
        when(provider.analysisModel()).thenReturn("deepseek-chat");
        var business = new BusinessProperties(URI.create("http://127.0.0.1:1/api"), 500);
        var service = new CompanionCheckService(
                mock(IdentityPort.class), mock(HikariDataSource.class), business, provider,
                mock(DeepSeekClient.class), json, "b".repeat(32), mock(RunService.class));

        var schedule = mock(MysqlCompanionSchedule.class);
        ReflectionTestUtils.setField(service, "schedule", schedule);

        var goal = new MysqlCompanionSchedule.Goal(UUID.randomUUID(), 1L, 1001L, "tianmu", "881");
        var job = new MysqlCompanionSchedule.Lease(goal, UUID.randomUUID(), false);

        // Service failure during scheduled run passes busy=false so consecutive service failures pause auto-check.
        var serviceFailureCounted = new AtomicBoolean(false);
        doAnswer(inv -> {
            serviceFailureCounted.set(!(Boolean) inv.getArgument(1));
            return null;
        }).when(schedule).retry(eq(job), anyBoolean());

        assertThrows(RuntimeException.class, () -> service.runScheduled(job, new CancellationToken()));
        assertTrue(serviceFailureCounted.get(), "Service failures must count toward auto-check pause threshold");

        // Constant retry cap is bounded (> 0 and <= 5).
        assertEquals(3, MysqlCompanionChecks.MAX_ITEM_RETRIES);
    }
}
