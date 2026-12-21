package org.fiware.tmforum.common.notification;

import io.github.resilience4j.core.IntervalFunction;
import io.github.resilience4j.reactor.retry.RetryOperator;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import io.micronaut.context.annotation.Bean;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.annotation.Client;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

@Bean
@Slf4j
public class NotificationSender {
    public static final String SERVICE_ID = "notifications";
    public static final String SERVICE_PREFIX = "micronaut.http.services." + SERVICE_ID;

    private final HttpClient httpClient;

    public static final int DELIVERY_CONCURRENCY = 16;
    private static final int DELIVERY_PREFETCH = 1;
    private static final int STATUS_CLASS_DIVISOR = 100;
    private static final int SUCCESS_STATUS_CLASS = 2;

    private static final RetryRegistry RETRY_REGISTRY = RetryRegistry.of(RetryConfig.custom()
            .maxAttempts(10)
            .intervalFunction(IntervalFunction.ofExponentialBackoff())
            .failAfterMaxAttempts(true)
            .build());

    /**
     * Named, so {@value #SERVICE_PREFIX}.* configures hub delivery apart from the other outgoing calls.
     */
    public NotificationSender(@Client(id = SERVICE_ID) HttpClient httpClient) {
        this.httpClient = httpClient;
    }

    private Mono<HttpResponse<Object>> sendToClient(TMForumNotification notification) {
        HttpRequest<?> req = HttpRequest.POST(notification.callback(), notification.event())
                .header(HttpHeaders.CONTENT_TYPE, "application/json");
        return Mono.fromDirect(this.httpClient.exchange(req, Object.class));
    }

    public Mono<Void> sendNotifications(List<TMForumNotification> notifications) {
        notifications
                .forEach(notification -> {
                    Retry retry = RETRY_REGISTRY
                            .retry(String.valueOf(notification.hashCode()));
                    sendToClient(notification)
                            .transformDeferred(RetryOperator.of(retry))
                            .doOnError(e -> log.warn("Was not able to deliver notification {}.", notification, e))
                            .subscribe();
                });
        return Mono.empty();
    }

    /**
     * One attempt per callback, all of them made even if one fails. Completes when every callback answered 2xx and
     * errors otherwise; retrying is the caller's job (the outbox backoff).
     */
    public Mono<Void> deliverNotifications(List<TMForumNotification> notifications) {
        return Flux.fromIterable(notifications)
                .flatMapDelayError(this::deliver, DELIVERY_CONCURRENCY, DELIVERY_PREFETCH)
                .then();
    }

    private Mono<Void> deliver(TMForumNotification notification) {
        return sendToClient(notification)
                .flatMap(response -> response.getStatus().getCode() / STATUS_CLASS_DIVISOR == SUCCESS_STATUS_CLASS
                        ? Mono.<Void>empty()
                        : Mono.<Void>error(new NotificationDeliveryException(String.format(
                                "Callback %s answered %s.", notification.callback(), response.getStatus()))))
                // the caller retries and reports the failure, so a dead callback must not log a WARN per attempt
                .doOnError(e -> log.debug("Was not able to deliver event {} ({}) to {}.",
                        notification.event().getEventId(), notification.event().getEventType(),
                        notification.callback(), e));
    }

    /**
     * A callback did not acknowledge a notification.
     */
    public static class NotificationDeliveryException extends RuntimeException {
        public NotificationDeliveryException(String message) {
            super(message);
        }
    }
}
