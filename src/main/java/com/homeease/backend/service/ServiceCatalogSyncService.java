package com.homeease.backend.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.model.entity.ServiceEntity;
import com.homeease.backend.model.entity.ServiceOutboxEvent;
import com.homeease.backend.model.enums.OutboxStatus;
import com.homeease.backend.repository.ServiceOutboxEventRepository;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Coordinates durable service catalog & pricing synchronization:
 *  1. Writes a transactional outbox row inside the same DB transaction as service/pricing changes.
 *  2. Strictly AFTER commit (never holding DB connections during Redis I/O), invalidates Redis caches
 *     and publishes STOMP real-time refresh events to customer, worker, and admin subscribers.
 *  3. Scheduled poller retries failed/pending deliveries with exponential backoff.
 */
@Service
public class ServiceCatalogSyncService {

    private static final Logger log = LoggerFactory.getLogger(ServiceCatalogSyncService.class);

    public static final String CACHE_ALL_SERVICES = "catalog:services:all";
    public static final String CACHE_FEATURED_SERVICES = "catalog:services:featured";
    public static final String CACHE_DETAIL_PREFIX = "catalog:service:detail:";
    public static final String CACHE_SLUG_PREFIX = "catalog:service:slug:";
    public static final String CACHE_PINCODE_PREFIX = "catalog:services:pincode:";
    public static final String CACHE_CALENDAR_PREFIX = "calendar:";
    public static final String CACHE_INDEX_SET = "catalog:index:keys";
    public static final String CALENDAR_INDEX_SET = "calendar:index:keys";
    public static final Duration DEFAULT_CACHE_TTL = Duration.ofMinutes(5);

    private final ServiceOutboxEventRepository outboxRepository;
    private final RedisTemplate<String, String> redisTemplate;
    private final ObjectMapper objectMapper;
    private final SimpMessagingTemplate messagingTemplate;
    private final PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    private DataSource dataSource;

    private volatile boolean shuttingDown = false;

    @PreDestroy
    void onShutdown() {
        this.shuttingDown = true;
    }

    @Value("${homeease.service-sync.max-attempts:5}")
    private int maxAttempts = 5;

    @Value("${homeease.service-sync.initial-backoff-seconds:2}")
    private long initialBackoffSeconds = 2;

    @Value("${homeease.service-sync.max-backoff-seconds:120}")
    private long maxBackoffSeconds = 120;

    @Autowired
    public ServiceCatalogSyncService(
            ServiceOutboxEventRepository outboxRepository,
            @Autowired(required = false) RedisTemplate<String, String> redisTemplate,
            ObjectMapper objectMapper,
            @Autowired(required = false) SimpMessagingTemplate messagingTemplate,
            @Autowired(required = false) PlatformTransactionManager transactionManager) {
        this.outboxRepository = outboxRepository;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.messagingTemplate = messagingTemplate;
        this.transactionManager = transactionManager;
    }

    public String detailCacheKey(UUID serviceId) {
        return CACHE_DETAIL_PREFIX + serviceId;
    }

    public String slugCacheKey(String slug) {
        return CACHE_SLUG_PREFIX + (slug == null ? "" : slug.toLowerCase(Locale.ROOT));
    }

    public String pincodeCacheKey(String pincode) {
        return CACHE_PINCODE_PREFIX + (pincode == null ? "" : pincode.trim());
    }

    public <T> T readCache(String key, TypeReference<T> typeRef) {
        if (redisTemplate == null || key == null) return null;
        try {
            String raw = redisTemplate.opsForValue().get(key);
            if (raw == null || raw.isBlank()) return null;
            return objectMapper.readValue(raw, typeRef);
        } catch (Exception e) {
            log.debug("Catalog Redis GET skipped for {}: {}", key, e.getMessage());
            return null;
        }
    }

    public void writeCache(String key, Object value) {
        if (redisTemplate == null || key == null || value == null) return;
        try {
            String json = objectMapper.writeValueAsString(value);
            redisTemplate.opsForValue().set(key, json, DEFAULT_CACHE_TTL);
            String indexSet = key.startsWith(CACHE_CALENDAR_PREFIX) ? CALENDAR_INDEX_SET : CACHE_INDEX_SET;
            redisTemplate.opsForSet().add(indexSet, key);
            redisTemplate.expire(indexSet, Duration.ofMinutes(30));
        } catch (Exception e) {
            log.debug("Catalog Redis SET skipped for {}: {}", key, e.getMessage());
        }
    }

    /**
     * Records an outbox event INSIDE the caller's active PostgreSQL transaction and schedules
     * post-commit cache invalidation + real-time WebSocket broadcast.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public ServiceOutboxEvent recordServiceEvent(ServiceEntity service, String eventType) {
        return recordServiceEvent(service, eventType, Collections.emptyMap());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public ServiceOutboxEvent recordServiceEvent(ServiceEntity service, String eventType, Map<String, Object> extra) {
        if (service == null || service.getServiceId() == null) {
            throw new IllegalArgumentException("Service must be persisted before recording sync event");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("eventType", eventType);
        payload.put("serviceId", service.getServiceId().toString());
        payload.put("serviceCode", service.getServiceCode());
        payload.put("slug", service.getSlug());
        payload.put("name", service.getName());
        payload.put("status", service.getStatus() != null ? service.getStatus().name() : "PUBLISHED");
        payload.put("pricingType", service.getPricingType() != null ? service.getPricingType().name() : "FIXED");
        payload.put("basePrice", service.getBasePrice());
        payload.put("mrp", service.getMrp());
        payload.put("minDurationMinutes", service.getMinDurationMinutes());
        payload.put("maxDurationMinutes", service.getMaxDurationMinutes());
        payload.put("additionalIntervalMinutes", service.getAdditionalIntervalMinutes());
        payload.put("additionalIntervalPrice", service.getAdditionalIntervalPrice());
        payload.put("gstPercentage", service.getGstPercentage());
        payload.put("workerPayout", service.getWorkerPayout());
        payload.put("platformCommission", service.getPlatformCommission());
        payload.put("pricingVersion", service.getPricingVersion() != null ? service.getPricingVersion() : 1);
        payload.put("isActive", service.getIsActive());
        payload.put("isFeatured", service.getIsFeatured());
        payload.put("instantBookingEnabled", service.getInstantBookingEnabled());
        payload.put("scheduledBookingEnabled", service.getScheduledBookingEnabled());
        payload.put("allPincodesEnabled", service.getAllPincodesEnabled());
        payload.put("occurredAt", Instant.now().toString());
        if (extra != null && !extra.isEmpty()) {
            payload.putAll(extra);
        }

        String json;
        try {
            json = objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize service sync event", e);
        }

        ServiceOutboxEvent outbox = ServiceOutboxEvent.builder()
                .serviceId(service.getServiceId())
                .eventType(eventType)
                .pricingVersion(service.getPricingVersion() != null ? service.getPricingVersion() : 1)
                .payload(json)
                .status(OutboxStatus.PENDING)
                .attemptCount(0)
                .nextAttemptAt(Instant.now())
                .build();

        ServiceOutboxEvent saved = outboxRepository.save(outbox);
        final UUID eventId = saved.getEventId();
        final String slug = service.getSlug();

        // Trigger immediate Redis invalidation + STOMP fanout strictly AFTER commit.
        AfterCommit.run("service outbox dispatch " + eventId, () -> dispatchOutboxById(eventId, slug));
        return saved;
    }

    /**
     * Scheduled poller that retries any pending outbox events (e.g., transient Redis/broker downtime).
     */
    @Scheduled(fixedDelayString = "${homeease.service-sync.poll-interval-ms:2000}")
    public void pollAndRetryPendingEvents() {
        if (shuttingDown || isDataSourceClosed()) {
            return;
        }
        List<ServiceOutboxEvent> due;
        try {
            due = outboxRepository.findDueEvents(
                    OutboxStatus.PENDING, Instant.now(), PageRequest.of(0, 50));
        } catch (CannotCreateTransactionException | IllegalStateException ex) {
            if (shuttingDown || isDataSourceClosed()) {
                log.debug("[SERVICE_SYNC] Outbox retry poll skipped because datasource is shutting down");
                return;
            }
            throw ex;
        }
        if (due == null || due.isEmpty()) return;
        for (ServiceOutboxEvent event : due) {
            if (shuttingDown || isDataSourceClosed()) {
                return;
            }
            deliverEventOutsideTx(event);
        }
    }

    private boolean isDataSourceClosed() {
        return dataSource instanceof HikariDataSource hikari && hikari.isClosed();
    }

    public boolean dispatchOutboxById(UUID eventId, String fallbackSlug) {
        if (eventId == null) return false;
        ServiceOutboxEvent event = outboxRepository.findById(eventId).orElse(null);
        if (event == null || event.getStatus() == OutboxStatus.PUBLISHED) {
            return true;
        }
        return deliverEventOutsideTx(event, fallbackSlug);
    }

    public boolean deliverEventOutsideTx(ServiceOutboxEvent event) {
        return deliverEventOutsideTx(event, null);
    }

    private boolean deliverEventOutsideTx(ServiceOutboxEvent event, String fallbackSlug) {
        try {
            String slug = fallbackSlug;
            if ((slug == null || slug.isBlank()) && event.getPayload() != null) {
                try {
                    Map<String, Object> parsed = objectMapper.readValue(
                            event.getPayload(), new TypeReference<Map<String, Object>>() {});
                    Object slugObj = parsed.get("slug");
                    if (slugObj != null) slug = slugObj.toString();
                } catch (Exception ignored) {
                }
            }

            invalidateServiceCachesStrict(event.getServiceId(), slug);
            broadcastServiceEvent(event);

            markOutboxPublished(event.getEventId());
            return true;
        } catch (Exception ex) {
            markOutboxRetryOrFailed(event.getEventId(), ex);
            return false;
        }
    }

    /**
     * Deletes all affected Redis cache keys cleanly. Throws if Redis fails so outbox keeps retrying.
     */
    public void invalidateServiceCachesStrict(UUID serviceId, String slug) {
        if (redisTemplate == null) return;
        Set<String> keysToDelete = new LinkedHashSet<>();
        keysToDelete.add(CACHE_ALL_SERVICES);
        keysToDelete.add(CACHE_FEATURED_SERVICES);
        if (serviceId != null) {
            keysToDelete.add(detailCacheKey(serviceId));
        }
        if (slug != null && !slug.isBlank()) {
            keysToDelete.add(slugCacheKey(slug));
        }
        Set<String> indexedCatalogKeys = redisTemplate.opsForSet().members(CACHE_INDEX_SET);
        if (indexedCatalogKeys != null && !indexedCatalogKeys.isEmpty()) {
            keysToDelete.addAll(indexedCatalogKeys);
        }
        Set<String> indexedCalendarKeys = redisTemplate.opsForSet().members(CALENDAR_INDEX_SET);
        if (indexedCalendarKeys != null && !indexedCalendarKeys.isEmpty()) {
            keysToDelete.addAll(indexedCalendarKeys);
        }
        keysToDelete.add(CACHE_INDEX_SET);
        keysToDelete.add(CALENDAR_INDEX_SET);
        redisTemplate.delete(keysToDelete);

        scanAndDeleteByPrefix(CACHE_PINCODE_PREFIX);
        scanAndDeleteByPrefix(CACHE_CALENDAR_PREFIX);
        log.debug("[SERVICE_SYNC] Invalidated Redis catalog caches for serviceId={}", serviceId);
    }

    private void scanAndDeleteByPrefix(String prefix) {
        ScanOptions options = ScanOptions.scanOptions()
                .match(prefix + "*")
                .count(200)
                .build();
        Set<String> batch = new LinkedHashSet<>();
        try (Cursor<String> cursor = redisTemplate.scan(options)) {
            if (cursor == null) {
                return;
            }
            while (cursor.hasNext()) {
                batch.add(cursor.next());
                if (batch.size() >= 200) {
                    redisTemplate.delete(batch);
                    batch.clear();
                }
            }
        }
        if (!batch.isEmpty()) {
            redisTemplate.delete(batch);
        }
    }

    private void broadcastServiceEvent(ServiceOutboxEvent event) {
        if (messagingTemplate == null) return;
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("eventId", event.getEventId().toString());
            body.put("eventType", event.getEventType());
            body.put("serviceId", event.getServiceId().toString());
            body.put("pricingVersion", event.getPricingVersion());
            body.put("occurredAt", Instant.now().toString());
            if (event.getPayload() != null) {
                try {
                    Map<String, Object> parsed = objectMapper.readValue(
                            event.getPayload(), new TypeReference<Map<String, Object>>() {});
                    body.put("service", parsed);
                } catch (Exception ignored) {
                }
            }
            messagingTemplate.convertAndSend("/topic/services/updates", body);
            messagingTemplate.convertAndSend("/topic/catalog/updates", body);
            messagingTemplate.convertAndSend("/topic/services/" + event.getServiceId(), body);
        } catch (Exception e) {
            log.warn("[SERVICE_SYNC] STOMP broadcast warning for service {}: {}", event.getServiceId(), e.getMessage());
        }
    }

    private void markOutboxPublished(UUID eventId) {
        runInNewTx(() -> outboxRepository.findById(eventId).ifPresent(e -> {
            e.setStatus(OutboxStatus.PUBLISHED);
            e.setPublishedAt(Instant.now());
            e.setLastError(null);
            outboxRepository.save(e);
        }));
    }

    private void markOutboxRetryOrFailed(UUID eventId, Exception ex) {
        String errMsg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
        if (errMsg.length() > 500) errMsg = errMsg.substring(0, 500);
        final String finalErr = errMsg;
        runInNewTx(() -> outboxRepository.findById(eventId).ifPresent(e -> {
            int attempts = (e.getAttemptCount() != null ? e.getAttemptCount() : 0) + 1;
            e.setAttemptCount(attempts);
            e.setLastError(finalErr);
            if (attempts >= maxAttempts) {
                e.setStatus(OutboxStatus.FAILED);
                log.error("[SERVICE_SYNC] Outbox event {} FAILED after {} attempts: {}", eventId, attempts, finalErr);
            } else {
                long delay = Math.min(maxBackoffSeconds, (long) (initialBackoffSeconds * Math.pow(2, attempts - 1)));
                e.setNextAttemptAt(Instant.now().plusSeconds(delay));
                log.warn("[SERVICE_SYNC] Outbox event {} retry scheduled in {}s (attempt {}/{}): {}",
                        eventId, delay, attempts, maxAttempts, finalErr);
            }
            outboxRepository.save(e);
        }));
    }

    private void runInNewTx(Runnable action) {
        if (transactionManager == null) {
            action.run();
            return;
        }
        TransactionTemplate tt = new TransactionTemplate(transactionManager);
        tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tt.executeWithoutResult(status -> action.run());
    }
}
