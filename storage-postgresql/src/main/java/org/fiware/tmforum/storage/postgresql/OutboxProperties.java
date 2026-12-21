package org.fiware.tmforum.storage.postgresql;

import io.micronaut.context.annotation.ConfigurationProperties;
import io.micronaut.core.bind.annotation.Bindable;
import org.fiware.tmforum.common.notification.NotificationSender;
import org.fiware.tmforum.common.notification.TMForumEventHandler;

import java.time.Duration;

/**
 * Settings of {@link OutboxDispatcher} ({@code tmforum.outbox.*}).
 * <p>
 * Delivery is at least once: a row is deleted only after every hub acknowledged it, and a partly failed row is
 * redelivered to all of its hubs with the same {@code eventId}, so consumers deduplicate on it. There is no
 * per-entity order, each row backs off on its own; consumers order by {@code eventTime}, the row's creation time.
 * The rows of a batch, and an update's two change events, are delivered concurrently, the hubs of one event at most
 * {@value NotificationSender#DELIVERY_CONCURRENCY} at a time, so a batch can take
 * ceil(hubs / {@value NotificationSender#DELIVERY_CONCURRENCY}) x (connect + read timeout) of the
 * {@value NotificationSender#SERVICE_ID} client, for the most hubs any of its events reaches. {@code lease} must exceed
 * it, or another instance claims the rows again while they are still being delivered. At Micronaut's defaults
 * (30s + 10s), 100 hubs take 7 x 40s = 280s and the default {@code lease} of {@value #DEFAULT_LEASE} covers up to 224
 * hubs per event (14 x 40s = 560s). An event can reach up to {@value TMForumEventHandler#SUBSCRIPTION_PAGE_SIZE} x
 * {@value TMForumEventHandler#MAX_SUBSCRIPTION_PAGES} hubs (625 x 40s, about 7h), so a deployment with more hubs per
 * event raises {@code lease}. The timeouts come from
 * {@value NotificationSender#SERVICE_PREFIX}.*, else {@code micronaut.http.client.*}; raising them means raising
 * {@code lease} too. A scheduled poll or housekeeping run still going after {@code lease} is cancelled and logged as
 * failed.
 */
@ConfigurationProperties(OutboxProperties.PREFIX)
public record OutboxProperties(
        @Bindable(defaultValue = "true") boolean enabled,
        @Bindable(defaultValue = OutboxProperties.DEFAULT_POLL_INTERVAL) Duration pollInterval,
        @Bindable(defaultValue = OutboxProperties.DEFAULT_BATCH_SIZE) int batchSize,
        @Bindable(defaultValue = OutboxProperties.DEFAULT_LEASE) Duration lease,
        @Bindable(defaultValue = OutboxProperties.DEFAULT_MAX_BACKOFF) Duration maxBackoff,
        @Bindable(defaultValue = OutboxProperties.DEFAULT_RETENTION) Duration retention,
        @Bindable(defaultValue = OutboxProperties.DEFAULT_HOUSEKEEPING_INTERVAL) Duration housekeepingInterval) {

    public static final String PREFIX = "tmforum.outbox";
    public static final String ENABLED_PROPERTY = PREFIX + ".enabled";
    static final String DEFAULT_POLL_INTERVAL = "1s";
    static final String DEFAULT_BATCH_SIZE = "20";
    static final String DEFAULT_LEASE = "10m";
    static final String DEFAULT_MAX_BACKOFF = "1h";
    static final String DEFAULT_RETENTION = "7d";
    static final String DEFAULT_HOUSEKEEPING_INTERVAL = "1m";
}
