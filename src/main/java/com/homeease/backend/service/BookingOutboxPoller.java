package com.homeease.backend.service;

import com.homeease.backend.model.entity.BookingEventOutbox;
import com.homeease.backend.model.enums.OutboxStatus;
import com.homeease.backend.repository.BookingEventOutboxRepository;
import com.homeease.backend.tracking.RetryBackoffPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

@Service
@ConditionalOnProperty(name = "homeease.kafka.outbox.enabled", havingValue = "true", matchIfMissing = false)
public class BookingOutboxPoller {

    private static final Logger logger = LoggerFactory.getLogger(BookingOutboxPoller.class);

    private final BookingEventOutboxRepository outboxRepository;
    private final KafkaTemplate<String, String> kafkaTemplate;

    @Value("${homeease.kafka.topics.booking-events:firstdoor.booking.events.v1}")
    private String bookingEventsTopic;

    @Value("${homeease.kafka.outbox.batch-size:50}")
    private int batchSize;

    @Value("${homeease.kafka.outbox.max-attempts:5}")
    private int maxAttempts;

    @Value("${homeease.kafka.outbox.initial-backoff-seconds:2}")
    private long initialBackoffSeconds = 2L;

    @Value("${homeease.kafka.outbox.max-backoff-seconds:30}")
    private long maxBackoffSeconds = 30L;

    @Value("${homeease.kafka.outbox.jitter-ratio:0.20}")
    private double jitterRatio = 0.20;

    @Value("${homeease.kafka.outbox.publish-timeout-seconds:5}")
    private long publishTimeoutSeconds = 5L;

    /**
     * Injected by Spring only; stays null in hand-built instances (unit tests), which are treated as "configured".
     * A BLANK value means no broker has been provisioned.
     */
    @Value("${spring.kafka.bootstrap-servers:}")
    private String bootstrapServers;

    private volatile boolean warnedNoBroker;

    public BookingOutboxPoller(BookingEventOutboxRepository outboxRepository,
                               KafkaTemplate<String, String> kafkaTemplate) {
        this.outboxRepository = outboxRepository;
        this.kafkaTemplate = kafkaTemplate;
    }

    /**
     * Periodic poller query using SKIP LOCKED to safely consume pending events.
     */
    @Scheduled(fixedDelayString = "${homeease.kafka.outbox.poll-interval-ms:500}")
    public void pollAndPublishPendingEvents() {
        if (bootstrapServers != null && bootstrapServers.isBlank()) {
            // Outbox enabled but no broker provisioned: leave every row PENDING. Trying anyway would burn each event's
            // attempts against a producer that cannot even be created and mark them FAILED for good.
            if (!warnedNoBroker) {
                warnedNoBroker = true;
                logger.warn("homeease.kafka.outbox.enabled=true but spring.kafka.bootstrap-servers (KAFKA_BOOTSTRAP_SERVERS) "
                        + "is blank: not publishing; outbox rows stay PENDING until a broker is configured");
            }
            return;
        }
        List<BookingEventOutbox> pendingEvents;
        try {
            pendingEvents = outboxRepository.findPendingEventsForProcessing(Instant.now(), batchSize);
        } catch (Exception e) {
            // Fallback if dialect or in-memory DB doesn't support native SKIP LOCKED
            logger.debug("Falling back to standard poll query: {}", e.getMessage());
            pendingEvents = outboxRepository.findTopPending(
                    OutboxStatus.PENDING,
                    Instant.now(),
                    org.springframework.data.domain.PageRequest.of(0, batchSize)
            );
        }

        if (pendingEvents == null || pendingEvents.isEmpty()) {
            return;
        }

        logger.debug("Discovered {} pending outbox events for publishing", pendingEvents.size());

        for (BookingEventOutbox outbox : pendingEvents) {
            publishSingleEvent(outbox);
        }
    }

    @Transactional
    public void publishSingleEvent(BookingEventOutbox outbox) {
        String key = outbox.getAggregateId().toString();
        String payload = outbox.getPayload();

        try {
            CompletableFuture<SendResult<String, String>> future = kafkaTemplate.send(bookingEventsTopic, key, payload);
            SendResult<String, String> result = future.get(publishTimeoutSeconds, TimeUnit.SECONDS);

            outbox.setStatus(OutboxStatus.PUBLISHED);
            outbox.setPublishedAt(Instant.now());
            outbox.setLastError(null);
            outboxRepository.save(outbox);

            logger.info("Successfully published outbox event {} (type={}) to partition {} at offset {}",
                    outbox.getEventId(),
                    outbox.getEventType(),
                    result.getRecordMetadata().partition(),
                    result.getRecordMetadata().offset());

        } catch (Exception e) {
            int newAttemptCount = outbox.getAttemptCount() + 1;
            outbox.setAttemptCount(newAttemptCount);

            String errorMsg = e.getMessage() != null
                    ? e.getMessage().substring(0, Math.min(e.getMessage().length(), 500))
                    : e.getClass().getSimpleName();
            outbox.setLastError(errorMsg);

            if (newAttemptCount >= maxAttempts) {
                outbox.setStatus(OutboxStatus.FAILED);
                logger.error("Outbox event {} (type={}, aggregateId={}) exceeded max attempts ({}/{}). Marked as FAILED to prevent head-of-line blocking. Error: {}",
                        outbox.getEventId(), outbox.getEventType(), outbox.getAggregateId(), newAttemptCount, maxAttempts, errorMsg);
            } else {
                long delayMillis = RetryBackoffPolicy.computeJitteredExponentialMillis(
                        newAttemptCount, initialBackoffSeconds, maxBackoffSeconds, jitterRatio);
                outbox.setNextAttemptAt(Instant.now().plusMillis(delayMillis));
                logger.warn("Transient failure publishing outbox event {} (attempt {}/{}). Retrying in {}ms. Error: {}",
                        outbox.getEventId(), newAttemptCount, maxAttempts, delayMillis, errorMsg);
            }

            outboxRepository.save(outbox);
        }
    }
}
