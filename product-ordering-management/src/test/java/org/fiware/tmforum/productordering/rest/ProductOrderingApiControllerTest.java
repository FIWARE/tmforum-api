package org.fiware.tmforum.productordering.rest;

import org.fiware.productordering.model.ProductOrderCreateVO;
import org.fiware.productordering.model.ProductOrderUpdateVO;
import org.fiware.productordering.model.ProductOrderVO;
import org.fiware.tmforum.accesspolicy.ContractPolicyCheck;
import org.fiware.tmforum.common.configuration.GeneralProperties;
import org.fiware.tmforum.common.configuration.ReferenceProperties;
import org.fiware.tmforum.common.domain.RelatedParty;
import org.fiware.tmforum.common.notification.EntityEventPublisher;
import org.fiware.tmforum.common.validation.ReferenceClassifier;
import org.fiware.tmforum.common.validation.ReferenceValidationService;
import org.fiware.tmforum.product.ProductOfferingRef;
import org.fiware.tmforum.product.ProductOfferingRefValue;
import org.fiware.tmforum.product.ProductRefOrValue;
import org.fiware.tmforum.productordering.TMForumMapper;
import org.fiware.tmforum.productordering.domain.ProductOrder;
import org.fiware.tmforum.productordering.domain.ProductOrderItem;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.ReferenceReadRepository;
import org.fiware.tmforum.storage.StoredReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Clock;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Tests that, with access policies, every offering the contract check decides is reference-validated first, so a
 * hidden one answers 400 like an unknown id instead of skipping the contract check (AP-9).
 */
class ProductOrderingApiControllerTest {

	private static final String ORDER_ID = "urn:ngsi-ld:product-order:1";
	private static final String OFFERING_PREFIX = "urn:ngsi-ld:product-offering:";
	private static final String DIRECT = OFFERING_PREFIX + "direct";
	private static final String INLINE = OFFERING_PREFIX + "inline";
	private static final String CUSTOMER = "urn:ngsi-ld:organization:customer";
	private static final String OTHER_CUSTOMER = "urn:ngsi-ld:organization:other";
	private static final int TYPE_SEGMENT = 2;

	/** The writes whose offerings the items' own reference check does not fully cover. */
	enum Write {
		CREATE_WITH_AN_INLINE_OFFERING, PATCH_REPOINTING_THE_CUSTOMER
	}

	private final ReferenceReadRepository references = mock(ReferenceReadRepository.class);
	private final EntityRepository repository = mock(EntityRepository.class);
	private final TMForumMapper mapper = mock(TMForumMapper.class);
	private final EntityEventPublisher publisher = mock(EntityEventPublisher.class);
	private final ContractPolicyCheck contractCheck = mock(ContractPolicyCheck.class);
	private final Set<String> lookedUp = new HashSet<>();

	@BeforeEach
	void stubLookups() {
		when(references.findReferences(any())).thenAnswer(invocation -> {
			Collection<String> ids = invocation.getArgument(0);
			lookedUp.addAll(ids);
			return Flux.fromIterable(ids).map(id -> new StoredReference(id, id.split(":")[TYPE_SEGMENT], null));
		});
		when(publisher.createWithEvent(any())).thenReturn(Mono.empty());
		when(publisher.updateWithEvent(eq(ORDER_ID), any(), eq(ProductOrder.class)))
				.thenAnswer(invocation -> Mono.just(invocation.getArgument(1)));
		when(mapper.map(any(ProductOrder.class))).thenReturn(new ProductOrderVO());
		when(contractCheck.contractCheckFor(any(), any(), any(), any())).thenReturn(ids -> Mono.empty());
	}

	static Stream<Arguments> writes() {
		return Stream.of(
				Arguments.of(Write.CREATE_WITH_AN_INLINE_OFFERING, true, Set.of(DIRECT, INLINE)),
				Arguments.of(Write.CREATE_WITH_AN_INLINE_OFFERING, false, Set.of(DIRECT)),
				Arguments.of(Write.PATCH_REPOINTING_THE_CUSTOMER, true, Set.of(DIRECT, INLINE)),
				Arguments.of(Write.PATCH_REPOINTING_THE_CUSTOMER, false, Set.of()));
	}

	@ParameterizedTest(name = "{0}, access policies {1}")
	@MethodSource("writes")
	void validatesTheOfferingsTheContractCheckDecides(Write write, boolean accessPolicies, Set<String> expected) {
		ProductOrderingApiController controller = new ProductOrderingApiController(null,
				new ReferenceValidationService(references,
						new ReferenceClassifier(new ReferenceProperties(), new GeneralProperties()), null),
				repository, mapper, Clock.systemUTC(), null,
				accessPolicies ? Optional.of(contractCheck) : Optional.empty());
		controller.setEventPublisher(publisher);
		Supplier<Mono<?>> handler = switch (write) {
			case CREATE_WITH_AN_INLINE_OFFERING -> {
				ProductOrderCreateVO createVO = new ProductOrderCreateVO();
				ProductOrderVO mapped = new ProductOrderVO();
				when(mapper.map(eq(createVO), any(URI.class))).thenReturn(mapped);
				when(mapper.map(mapped)).thenReturn(order(item(DIRECT, INLINE), CUSTOMER));
				yield () -> controller.createProductOrder(createVO);
			}
			case PATCH_REPOINTING_THE_CUSTOMER -> {
				ProductOrderUpdateVO updateVO = new ProductOrderUpdateVO();
				ProductOrder patch = new ProductOrder(ORDER_ID);
				patch.setRelatedParty(List.of(new RelatedParty(OTHER_CUSTOMER)));
				when(mapper.map(updateVO, ORDER_ID)).thenReturn(patch);
				when(repository.get(URI.create(ORDER_ID), ProductOrder.class))
						.thenReturn(Mono.just(order(item(DIRECT, INLINE), CUSTOMER)));
				yield () -> controller.patchProductOrder(ORDER_ID, updateVO);
			}
		};

		handler.get().block();

		assertEquals(expected, offeringsLookedUp());
	}

	private Set<String> offeringsLookedUp() {
		Set<String> offerings = new HashSet<>(lookedUp);
		offerings.removeIf(id -> !id.startsWith(OFFERING_PREFIX));
		return offerings;
	}

	private static ProductOrder order(ProductOrderItem item, String customer) {
		ProductOrder order = new ProductOrder(ORDER_ID);
		order.setProductOrderItem(List.of(item));
		order.setRelatedParty(List.of(new RelatedParty(customer)));
		return order;
	}

	private static ProductOrderItem item(String direct, String inline) {
		ProductOfferingRefValue directRef = new ProductOfferingRefValue();
		directRef.setId(URI.create(direct));
		ProductRefOrValue product = new ProductRefOrValue();
		product.setProductOffering(new ProductOfferingRef(inline));
		ProductOrderItem item = new ProductOrderItem();
		item.setProductOffering(directRef);
		item.setProduct(product);
		return item;
	}
}
