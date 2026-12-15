package org.fiware.tmforum.common.rest;

import io.github.wistefan.mapping.EntityVOMapper;
import io.micronaut.cache.annotation.CacheInvalidate;
import io.micronaut.core.annotation.NonNull;
import io.micronaut.core.annotation.Nullable;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.annotation.Body;
import io.micronaut.http.annotation.Consumes;
import io.micronaut.http.annotation.Post;
import io.micronaut.http.annotation.RouteCondition;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import org.fiware.ngsi.model.NotificationVO;
import org.fiware.tmforum.common.CommonConstants;
import org.fiware.tmforum.common.configuration.GeneralProperties;
import org.fiware.tmforum.common.configuration.NgsiLdBrokerProperties;
import org.fiware.tmforum.common.domain.subscription.TMForumSubscription;
import org.fiware.tmforum.common.exception.TmForumException;
import org.fiware.tmforum.common.exception.TmForumExceptionReason;
import org.fiware.tmforum.common.mapping.SubscriptionMapper;
import org.fiware.tmforum.common.notification.EventConstants;
import org.fiware.tmforum.common.notification.NgsiLdEventHandler;
import org.fiware.tmforum.common.notification.NgsiLdSubscriptionFactory;
import org.fiware.tmforum.common.notification.TMForumEventHandler;
import org.fiware.tmforum.common.querying.QueryParser;
import org.fiware.tmforum.common.querying.SubscriptionQuery;
import org.fiware.tmforum.common.querying.SubscriptionQueryParser;
import org.fiware.tmforum.common.repository.SubscriptionRepository;
import org.fiware.tmforum.common.validation.ReferenceValidationService;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.PagedResult;
import org.fiware.tmforum.storage.query.AttributePath;
import org.fiware.tmforum.storage.query.ComparisonOperator;
import org.fiware.tmforum.storage.query.EntityQuery;
import org.fiware.tmforum.storage.query.QueryFilter;
import org.fiware.tmforum.storage.query.ValueType;
import reactor.core.publisher.Mono;
import tools.jackson.core.JacksonException;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Slf4j
public abstract class AbstractSubscriptionApiController extends AbstractApiController<TMForumSubscription> {
	private static final String REGISTRATION_KEY_ATTRIBUTE = "registrationKey";
	static final int SAME_KEY_PAGE_SIZE = 100;
	// false on PostgreSQL, where the NGSI-LD path is not wired, so the router answers its normal 404
	private static final String BROKER_NOTIFICATIONS_CONDITION =
			"#{ !ctx[T(io.micronaut.context.env.Environment)].getActiveNames().contains('"
					+ CommonConstants.POSTGRESQL_ENVIRONMENT + "') }";

	private final Map<String, String> eventGroupToEntityNameMapping;
	private final GeneralProperties generalProperties;
	protected final EntityVOMapper entityVOMapper;
	@Nullable
	private final NgsiLdEventHandler ngsiLdEventHandler;
	private final SubscriptionMapper subscriptionMapper;
	@Nullable
	private SubscriptionRepository subscriptionRepository;
	private NgsiLdBrokerProperties ngsiLdBrokerProperties = new NgsiLdBrokerProperties();

	public AbstractSubscriptionApiController(
			QueryParser queryParser, ReferenceValidationService validationService, EntityRepository repository,
			Map<String, String> eventGroupToEntityNameMapping,
			TMForumEventHandler tmForumEventHandler, @Nullable NgsiLdEventHandler ngsiLdEventHandler,
			GeneralProperties generalProperties, EntityVOMapper entityVOMapper, SubscriptionMapper subscriptionMapper) {
		super(queryParser, validationService, repository, tmForumEventHandler);
		this.eventGroupToEntityNameMapping = eventGroupToEntityNameMapping;
		this.generalProperties = generalProperties;
		this.entityVOMapper = entityVOMapper;
		this.ngsiLdEventHandler = ngsiLdEventHandler;
		this.subscriptionMapper = subscriptionMapper;
	}

	/**
	 * Setter-injected so the module constructors stay port-only; the broker notification path stays out of the port.
	 * Null on PostgreSQL, where the NGSI-LD path is not wired.
	 */
	@Inject
	public void setSubscriptionRepository(@Nullable SubscriptionRepository subscriptionRepository) {
		this.subscriptionRepository = subscriptionRepository;
	}

	/**
	 * Setter-injected like {@link #setSubscriptionRepository}; the code defaults apply until it is called.
	 */
	@Inject
	public void setNgsiLdBrokerProperties(NgsiLdBrokerProperties ngsiLdBrokerProperties) {
		this.ngsiLdBrokerProperties = ngsiLdBrokerProperties;
	}

	private boolean brokerNotifications() {
		return subscriptionRepository != null && ngsiLdEventHandler != null;
	}

	@CacheInvalidate(value = CommonConstants.TMFORUM_SUBSCRIPTIONS_CACHE_NAME, all = true)
	protected Mono<TMForumSubscription> create(TMForumSubscription tmForumSubscription) {
		if (!brokerNotifications()) {
			return assureNotExistingTMForumSubscription(tmForumSubscription)
					.then(create(Mono.just(tmForumSubscription), TMForumSubscription.class));
		}
		return assureNotExistingTMForumSubscription(tmForumSubscription)
				.then(Mono.defer(() -> subscriptionRepository.createSubscription(
						subscriptionMapper
								.map(tmForumSubscription.getSubscription())
								.atContext(generalProperties.getContextUrl()),
						ngsiLdBrokerProperties.getTenant())))
				.then(create(Mono.just(tmForumSubscription), TMForumSubscription.class));
	}

	/**
	 * Fails with a CONFLICT when the callback is already registered with the same query.
	 * <p>
	 * The filter is on the hub's {@link org.fiware.tmforum.common.domain.subscription.RegistrationKey}, never on the
	 * callback itself: a callback is a client-supplied URL and may hold any of {@code & ( ) ; , ' + %}, which an
	 * NGSI-LD broker's {@code q} reads as syntax - Scorpio then answers an empty result (the stored hub is
	 * registered a second time), a 400 or a 500 (it cannot be registered at all). 5.0.3 and 6.0.2 are both
	 * affected, each for a different set of characters. The key is hex and survives every query language unchanged.
	 * </p>
	 * <p>
	 * The matches are still confirmed on callback and raw query, so that a hash collision cannot reject a
	 * registration that is not a duplicate. The pages are unsorted, since Orion-LD 1.9.0 rejects orderBy (501) and
	 * Scorpio 5.0.3 ignores it, so the check is exact only while the matches fit one page of
	 * {@link #SAME_KEY_PAGE_SIZE} - which holds unless a collision ever happens.
	 * </p>
	 * <p>
	 * A hub registered before the key was introduced carries none, so the filter does not find it and re-registering
	 * it creates a second hub, until the old one is deleted or re-registered.
	 * </p>
	 */
	private Mono<Void> assureNotExistingTMForumSubscription(TMForumSubscription subscription) {
		// built directly, since parsing would split a callback's query string on its separators
		EntityQuery sameKey = new EntityQuery(TMForumSubscription.class,
				new QueryFilter.Comparison(new AttributePath(List.of(REGISTRATION_KEY_ATTRIBUTE), true),
						ComparisonOperator.EQUALS, ValueType.STRING, List.of(subscription.getRegistrationKey())),
				List.of());

		return findSameKey(sameKey, CommonConstants.DEFAULT_OFFSET)
				.expand(page -> page.items().size() < SAME_KEY_PAGE_SIZE ? Mono.empty() :
						findSameKey(sameKey, page.offset() + SAME_KEY_PAGE_SIZE))
				.flatMapIterable(PagedResult::items)
				.any(existing -> isSameRegistration(existing, subscription))
				.flatMap(exists -> exists ?
						Mono.<Void>error(new TmForumException("Such subscription already exists.",
								TmForumExceptionReason.CONFLICT)) :
						Mono.<Void>empty());
	}

	private static boolean isSameRegistration(TMForumSubscription existing, TMForumSubscription registered) {
		return Objects.equals(existing.getCallback(), registered.getCallback())
				&& Objects.equals(existing.getRawQuery(), registered.getRawQuery());
	}

	private Mono<PagedResult<TMForumSubscription>> findSameKey(EntityQuery sameKey, int offset) {
		return repository.findEntities(offset, SAME_KEY_PAGE_SIZE, TMForumSubscription.TYPE_TM_FORUM_SUBSCRIPTION,
				TMForumSubscription.class, sameKey);
	}

	protected TMForumSubscription buildSubscription(String callback, String query, List<String> eventGroups) {
		log.debug(query);
		SubscriptionQuery subscriptionQuery = SubscriptionQueryParser.parse(query, eventGroups);
		List<String> entities = subscriptionQuery.getEventGroups().stream()
				.map(eventGroup -> {
					if (eventGroupToEntityNameMapping.containsKey(eventGroup)) {
						return eventGroupToEntityNameMapping.get(eventGroup);
					} else {
						throw new TmForumException("Such subscription already exists.",
								TmForumExceptionReason.INVALID_DATA);
					}
				}).toList();

		TMForumSubscription tmForumSubscription = new TMForumSubscription(UUID.randomUUID().toString());
		tmForumSubscription.setRawQuery(query != null ? query : "");
		tmForumSubscription.setEventTypes(subscriptionQuery.getEventTypes());
		tmForumSubscription.setEntities(entities);
		tmForumSubscription.setQuery(subscriptionQuery.getQuery());
		tmForumSubscription.setCallback(URI.create(callback));
		tmForumSubscription.setFields(subscriptionQuery.getFields());
		if (brokerNotifications()) {
			tmForumSubscription.setSubscription(NgsiLdSubscriptionFactory.build(
					NgsiLdSubscriptionFactory.notificationEndpoint(generalProperties.getServerHost(),
							generalProperties.getBasepath()),
					callback, subscriptionQuery.getQuery(), entities, subscriptionQuery.getFields()));
		}
		return tmForumSubscription;
	}

	/**
	 * Deletes the hub, and the NGSI-LD subscription behind it when the broker delivers the notifications.
	 */
	@CacheInvalidate(value = CommonConstants.TMFORUM_SUBSCRIPTIONS_CACHE_NAME, all = true)
	protected Mono<HttpResponse<Object>> delete(String id) {
		if (!brokerNotifications()) {
			return super.delete(id, TMForumSubscription.class, TMForumSubscription.TYPE_TM_FORUM_SUBSCRIPTION);
		}
		List<String> types = List.of(TMForumSubscription.TYPE_TM_FORUM_SUBSCRIPTION);
		URI subscriptionId = ownedEntityId(id, types);
		// read first, so a 404 leaves the NGSI-LD subscription in place
		return readForWrite(id, TMForumSubscription.class)
				.flatMap(subscription -> subscriptionRepository
						.deleteDomainSubscriptionByTmForumSubscription(subscriptionId)
						.then(Mono.defer(() -> eventPublisher.deleteWithEvent(subscriptionId, types))))
				.thenReturn(HttpResponse.noContent());
	}

	@Post(EventConstants.SUBSCRIPTION_CALLBACK_PATH)
	@RouteCondition(BROKER_NOTIFICATIONS_CONDITION)
	@Consumes({"application/json;charset=utf-8"})
	public Mono<HttpResponse<Void>> callback(@NonNull @Body String payload) {
		log.warn("Callback for NGSI-LD subscription: {}", payload);

		try {
			NotificationVO notificationVO = this.entityVOMapper.readNotificationFromJSON(payload);

			log.debug(String.format("Callback for subscription %s with notification %s", notificationVO.getSubscriptionId(), payload));

			assert !notificationVO.getData().isEmpty();

			return subscriptionRepository.retrieveSubscriptionById(notificationVO.getSubscriptionId())
					.flatMap(subscriptionVO -> ngsiLdEventHandler.handle(notificationVO, subscriptionVO))
					.then(Mono.just(HttpResponse.noContent()));
		} catch (JacksonException e) {
			throw new RuntimeException(e);
		}
	}

}
